package io.github.notebook.android.sync

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.TreeMap
import java.util.TreeSet
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Experimental WebDAV v5 rollout mode (`docs/JIANGUOYUN_SYNC_V5.md` §11–§12). */
enum class WebdavV5RolloutMode(val wireName: String) {
    OFF("off"),
    READ_ONLY("read-only"),
    DUAL_WRITE("dual-write");

    val readsV5: Boolean
        get() = this == READ_ONLY || this == DUAL_WRITE

    val supportsV5Write: Boolean
        get() = this == DUAL_WRITE

    companion object {
        fun fromWire(raw: String?): WebdavV5RolloutMode = when (raw?.trim()) {
            "read-only", "readonly", "v5-read" -> READ_ONLY
            "dual-write", "dual", "v5-dual" -> DUAL_WRITE
            else -> OFF
        }
    }
}

data class WebdavV5DeviceSummary(
    val deviceId: String,
    val generation: Long,
    val lastSeq: Long,
    val segmentCount: Int,
    val hasSnapshot: Boolean,
)

data class WebdavV5RepositoryStatus(
    val mode: WebdavV5RolloutMode,
    val manifestReadProtocol: Long?,
    val manifestWriteProtocol: Long?,
    val migrationId: String?,
    val v4DeviceCount: Int,
    val v5DeviceCount: Int,
    val v5Devices: List<WebdavV5DeviceSummary>,
    val canWriteV4: Boolean,
)

internal interface WebdavV5RemoteStore {
    val rootPath: String
    fun listNames(path: String): List<String>
    fun getText(path: String, maxBytes: Int): String?
    fun getBytes(path: String, maxBytes: Int): ByteArray?
    fun putBytesWithParent(path: String, bytes: ByteArray)
}

/**
 * WebDAV v5 segmented causal sync protocol core & Phase C transport (`docs/JIANGUOYUN_SYNC_V5.md`).
 *
 * Byte-for-byte compatible with `@notebook/sync-contract` (TypeScript) and
 * `crates/notebook-sync/src/v5.rs` (Rust), verified against shared vectors in
 * `SyncContractFixtures/webdav-v5/`.
 */
internal object WebdavV5Protocol {
    const val SCHEMA_VERSION = 5L
    const val MAX_HEAD_BYTES = 128 * 1024
    const val MAX_SEGMENT_BYTES = 16 * 1024 * 1024
    const val MAX_SNAPSHOT_COMPRESSED_BYTES = 32 * 1024 * 1024
    const val MAX_SNAPSHOT_UNCOMPRESSED_BYTES = 64 * 1024 * 1024
    const val SNAPSHOT_SEGMENT_COUNT_THRESHOLD = 64
    const val SNAPSHOT_SEGMENT_BYTES_THRESHOLD = 8L * 1024 * 1024
    const val SAFE_DEVICE_COUNT_LIMIT = 64
    private const val MAX_V5_REVISION_ENTRIES = 256
    private const val MAX_V5_REVISION_BYTES = 2 * 1024 * 1024
    private const val V4_VER_MARKER = "${'$'}v4Ver"

    private val UUID_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", RegexOption.IGNORE_CASE)
    private val HEX64_LOWER = Regex("^[0-9a-f]{64}$")
    private val INTEGER_TEXT = Regex("^\\d+$")
    private val rawGson = GsonBuilder().disableHtmlEscaping().serializeNulls().create()
    private val compactGson = GsonBuilder().disableHtmlEscaping().create()

    data class SnapshotRefV5(
        val lastSeq: Long,
        val path: String,
        val sha256: String,
        val byteSize: Long,
    )

    data class SegmentRefV5(
        val firstSeq: Long,
        val lastSeq: Long,
        val path: String,
        val sha256: String,
        val byteSize: Long,
    )

    data class DeviceHeadV5(
        val schemaVersion: Long,
        val deviceId: String,
        val generation: Long,
        val lastSeq: Long,
        val updatedAt: String,
        val snapshot: SnapshotRefV5?,
        val segments: List<SegmentRefV5>,
    )

    data class ParentRefV5(
        val deviceId: String,
        val seq: Long,
        val segment: String?,
        val entryHash: String,
    )

    data class SegmentEntryV5(
        val seq: Long,
        val operationId: String,
        val deviceId: String,
        val ts: String,
        val type: String,
        val id: String,
        val op: String,
        val parent: ParentRefV5?,
        val entryHash: String,
        val payload: JsonObject,
        val objectHash: String?,
    )

    data class ProtocolManifestV5(
        val readProtocol: Long,
        val writeProtocol: Long,
        val migrationId: String? = null,
        val v4Fingerprint: String? = null,
        val v5BaselineSha256: String? = null,
        val updatedAt: String,
    )

    data class PullPlanV5(
        val skipHeadFetch: Boolean,
        val effectiveKnownSeq: Long,
        val resetCursor: Boolean,
        val downloadSnapshot: SnapshotRefV5?,
        val downloadSegments: List<SegmentRefV5>,
    )

    data class BuiltSegmentV5(
        val entries: List<SegmentEntryV5>,
        val jsonlText: String,
        val ref: SegmentRefV5,
    )

    data class MigrationAuditReportV5(
        val ok: Boolean,
        val stateEntityCount: Int,
        val tombstoneCount: Int,
        val revisionCount: Int,
        val objectCount: Int,
        val v4Fingerprint: String,
        val v5BaselineSha256: String,
        val deviceLastSeqs: Map<String, Long>,
        val mismatches: List<String>,
    )

    data class PulledV5Peer(
        val deviceId: String,
        val resetCursor: Boolean,
        val entries: List<WebdavJournalEntry>,
    )

    data class PullV5PeersResult(
        val peers: List<PulledV5Peer>,
        val v5DeviceIds: List<String>,
        val warnings: List<String>,
    )

    enum class CausalRelationV5(val wireName: String) {
        IDEMPOTENT("idempotent"),
        FAST_FORWARD("fast-forward"),
        ANCESTOR_OR_KNOWN("ancestor-or-known"),
        CONCURRENT_CONFLICT("concurrent-conflict"),
    }

    fun protocolManifestPath(root: String): String = "${safeRemotePath(root)}/protocol.json"

    fun deviceHeadPath(root: String, deviceId: String): String =
        "${safeRemotePath(root)}/devices/$deviceId/head.json"

    fun segmentPath(
        root: String,
        deviceId: String,
        generation: Long,
        firstSeq: Long,
        lastSeq: Long,
        sha256: String,
    ): String = "${safeRemotePath(root)}/devices/$deviceId/segments/$generation-$firstSeq-$lastSeq-$sha256.jsonl"

    fun snapshotPath(
        root: String,
        deviceId: String,
        generation: Long,
        lastSeq: Long,
        sha256: String,
    ): String = "${safeRemotePath(root)}/devices/$deviceId/snapshots/$generation-$lastSeq-$sha256.jsonl.gz"

    fun objectPath(root: String, sha256: String): String {
        require(HEX64_LOWER.matches(sha256)) { "v5 对象哈希格式不正确：$sha256" }
        return "${safeRemotePath(root)}/objects/${sha256.take(2)}/$sha256"
    }

    fun quarantinePath(root: String, fileName: String): String =
        "${safeRemotePath(root)}/quarantine/$fileName"

    private fun relativeSegmentPath(
        deviceId: String,
        generation: Long,
        firstSeq: Long,
        lastSeq: Long,
        sha256: String,
    ): String = "devices/$deviceId/segments/$generation-$firstSeq-$lastSeq-$sha256.jsonl"

    private fun relativeSnapshotPath(
        deviceId: String,
        generation: Long,
        lastSeq: Long,
        sha256: String,
    ): String = "devices/$deviceId/snapshots/$generation-$lastSeq-$sha256.jsonl.gz"

    internal fun resolveRefPath(root: String, refPath: String): String {
        val cleanRoot = safeRemotePath(root)
        val cleanRel = safeRemotePath(refPath)
        return if (cleanRel.startsWith("$cleanRoot/")) cleanRel else "$cleanRoot/$cleanRel"
    }

    private fun jsonString(value: String) = value.split('\u2028', '\u2029').let { parts ->
        if (parts.size == 1) rawGson.toJson(value)
        else buildString {
            append('"')
            var offset = 0
            for (part in parts) {
                append(rawGson.toJson(part).drop(1).dropLast(1))
                offset += part.length
                if (offset < value.length) append(value[offset++])
            }
            append('"')
        }
    }

    /** Deterministic key-sorted JSON serialization matching Rust `canonical_json_v5` and TS `canonicalJsonV5`. */
    fun canonicalJson(element: JsonElement?, legacy: Boolean = false): String {
        if (element == null || element.isJsonNull) return "null"
        if (element.isJsonPrimitive) {
            if (legacy) return rawGson.toJson(element)
            if (element.asJsonPrimitive.isNumber) {
                val text = element.asString
                if (INTEGER_TEXT.matches(text)) return text
                val number = element.asDouble
                require(number.isFinite()) { "v5 数值超出范围" }
                return java.math.BigDecimal.valueOf(number).stripTrailingZeros().toPlainString()
            }
            return if (element.asJsonPrimitive.isString) jsonString(element.asString) else rawGson.toJson(element)
        }
        if (element.isJsonArray) {
            return element.asJsonArray.joinToString(",", prefix = "[", postfix = "]") { canonicalJson(it, legacy) }
        }
        val obj = element.asJsonObject
        val sortedKeys = obj.keySet().sorted()
        return sortedKeys.joinToString(",", prefix = "{", postfix = "}") { key ->
            "${if (legacy) rawGson.toJson(key) else jsonString(key)}:${canonicalJson(obj.get(key), legacy)}"
        }
    }

    fun computeEntryHash(
        operationId: String,
        deviceId: String,
        type: String,
        id: String,
        op: String,
        parent: ParentRefV5?,
        payload: JsonObject,
        objectHash: String?,
        legacy: Boolean = false,
    ): String {
        val parentElement: JsonElement = if (parent != null) {
            JsonObject().apply {
                addProperty("deviceId", parent.deviceId)
                addProperty("entryHash", parent.entryHash)
                if (parent.segment != null) addProperty("segment", parent.segment) else add("segment", JsonNull.INSTANCE)
                addProperty("seq", parent.seq)
            }
        } else {
            JsonNull.INSTANCE
        }
        val normalized = JsonObject().apply {
            addProperty("deviceId", deviceId)
            addProperty("id", id)
            if (objectHash != null) addProperty("objectHash", objectHash) else add("objectHash", JsonNull.INSTANCE)
            addProperty("op", op)
            addProperty("operationId", operationId)
            add("parent", parentElement)
            add("payload", payload)
            addProperty("type", type)
        }
        return WebdavJournalProtocol.sha256(canonicalJson(normalized, legacy).toByteArray(StandardCharsets.UTF_8))
    }

    private fun JsonElement?.nonNegativeLong(): Long? =
        this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber && INTEGER_TEXT.matches(it.asString) }
            ?.let { runCatching { it.asLong }.getOrNull() }
            ?.takeIf { it >= 0L }

    private fun JsonElement?.nonBlankString(): String? =
        this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.takeIf { it.isNotBlank() }

    /** Serializes [SegmentEntryV5] with exact Rust/TypeScript wire field presence (`parent: null`, optional `objectHash`). */
    fun serializeSegmentEntry(entry: SegmentEntryV5): String {
        val obj = JsonObject().apply {
            addProperty("seq", entry.seq)
            addProperty("operationId", entry.operationId)
            addProperty("deviceId", entry.deviceId)
            addProperty("ts", entry.ts)
            addProperty("type", entry.type)
            addProperty("id", entry.id)
            addProperty("op", entry.op)
            if (entry.parent != null) {
                add(
                    "parent",
                    JsonObject().apply {
                        addProperty("deviceId", entry.parent.deviceId)
                        addProperty("seq", entry.parent.seq)
                        if (entry.parent.segment != null) addProperty("segment", entry.parent.segment)
                        addProperty("entryHash", entry.parent.entryHash)
                    },
                )
            } else {
                add("parent", JsonNull.INSTANCE)
            }
            addProperty("entryHash", entry.entryHash)
            add("payload", entry.payload)
            if (entry.objectHash != null) {
                addProperty("objectHash", entry.objectHash)
            }
        }
        return rawGson.toJson(obj)
    }

    /** Serializes [DeviceHeadV5] omitting `snapshot` when null (matching Rust `skip_serializing_if` & TS `zod.optional()`). */
    fun serializeDeviceHead(head: DeviceHeadV5): String {
        val obj = JsonObject().apply {
            addProperty("schemaVersion", head.schemaVersion)
            addProperty("deviceId", head.deviceId)
            addProperty("generation", head.generation)
            addProperty("lastSeq", head.lastSeq)
            addProperty("updatedAt", head.updatedAt)
            if (head.snapshot != null) {
                add(
                    "snapshot",
                    JsonObject().apply {
                        addProperty("lastSeq", head.snapshot.lastSeq)
                        addProperty("path", head.snapshot.path)
                        addProperty("sha256", head.snapshot.sha256)
                        addProperty("byteSize", head.snapshot.byteSize)
                    },
                )
            }
            val segArr = JsonArray()
            for (seg in head.segments) {
                segArr.add(
                    JsonObject().apply {
                        addProperty("firstSeq", seg.firstSeq)
                        addProperty("lastSeq", seg.lastSeq)
                        addProperty("path", seg.path)
                        addProperty("sha256", seg.sha256)
                        addProperty("byteSize", seg.byteSize)
                    },
                )
            }
            add("segments", segArr)
        }
        return compactGson.toJson(obj)
    }

    fun serializeProtocolManifest(manifest: ProtocolManifestV5): String {
        val obj = JsonObject().apply {
            addProperty("readProtocol", manifest.readProtocol)
            addProperty("writeProtocol", manifest.writeProtocol)
            if (manifest.migrationId != null) addProperty("migrationId", manifest.migrationId)
            if (manifest.v4Fingerprint != null) addProperty("v4Fingerprint", manifest.v4Fingerprint)
            if (manifest.v5BaselineSha256 != null) addProperty("v5BaselineSha256", manifest.v5BaselineSha256)
            addProperty("updatedAt", manifest.updatedAt)
        }
        return compactGson.toJson(obj)
    }

    fun parseDeviceHead(text: String, expectedDeviceId: String): DeviceHeadV5 {
        val utf8Bytes = text.toByteArray(StandardCharsets.UTF_8)
        require(utf8Bytes.size <= MAX_HEAD_BYTES) {
            "v5 设备头超过 128 KiB 上限（${utf8Bytes.size} 字节）"
        }
        val root = runCatching { JsonParser.parseString(text).asJsonObject }
            .getOrElse { throw IllegalArgumentException("v5 设备头 JSON 格式不正确", it) }
        val schemaVersion = root["schemaVersion"].nonNegativeLong() ?: error("v5 设备头缺少 schemaVersion")
        require(schemaVersion == SCHEMA_VERSION) { "v5 设备头 schemaVersion 必须为 5" }
        val deviceId = root["deviceId"].nonBlankString() ?: error("v5 设备头缺少 deviceId")
        require(UUID_RE.matches(deviceId) && deviceId.equals(expectedDeviceId, ignoreCase = true)) {
            "v5 设备头 deviceId 不匹配"
        }
        val generation = root["generation"].nonNegativeLong() ?: error("v5 设备头缺少 generation")
        val lastSeq = root["lastSeq"].nonNegativeLong() ?: error("v5 设备头缺少 lastSeq")
        val updatedAt = root["updatedAt"].nonBlankString() ?: error("v5 设备头 updatedAt 非法")
        require(generation > 0L) { "v5 设备头 generation 必须大于 0" }

        val snapshot = root["snapshot"]?.takeUnless { it.isJsonNull }?.let { snapEl ->
            require(snapEl.isJsonObject) { "v5 设备头 snapshot 格式非法" }
            val snapObj = snapEl.asJsonObject
            val snapLastSeq = snapObj["lastSeq"].nonNegativeLong() ?: error("snapshot.lastSeq 非法")
            val snapPath = snapObj["path"].nonBlankString() ?: error("snapshot.path 非法")
            val snapSha = snapObj["sha256"].nonBlankString() ?: error("snapshot.sha256 非法")
            val snapSize = snapObj["byteSize"].nonNegativeLong() ?: error("snapshot.byteSize 非法")
            require(snapLastSeq > 0L && snapSize > 0L && HEX64_LOWER.matches(snapSha) && snapLastSeq <= lastSeq) {
                "v5 设备头 snapshot 引用非法"
            }
            SnapshotRefV5(snapLastSeq, snapPath, snapSha, snapSize)
        }

        val segmentsArray = root["segments"]?.takeIf { it.isJsonArray }?.asJsonArray
            ?: error("v5 设备头缺少 segments 数组")
        var prevLastSeq = 0L
        val segments = segmentsArray.map { item ->
            require(item.isJsonObject) { "v5 设备头 segment 项格式非法" }
            val segObj = item.asJsonObject
            val firstSeq = segObj["firstSeq"].nonNegativeLong() ?: error("segment.firstSeq 非法")
            val segLastSeq = segObj["lastSeq"].nonNegativeLong() ?: error("segment.lastSeq 非法")
            val path = segObj["path"].nonBlankString() ?: error("segment.path 非法")
            val sha = segObj["sha256"].nonBlankString() ?: error("segment.sha256 非法")
            val byteSize = segObj["byteSize"].nonNegativeLong() ?: error("segment.byteSize 非法")
            require(
                firstSeq > 0L &&
                    byteSize > 0L &&
                    HEX64_LOWER.matches(sha) &&
                    firstSeq <= segLastSeq &&
                    firstSeq > prevLastSeq,
            ) { "v5 设备头 segments 范围或校验哈希非法" }
            prevLastSeq = segLastSeq
            SegmentRefV5(firstSeq, segLastSeq, path, sha, byteSize)
        }

        val highestCommitted = maxOf(snapshot?.lastSeq ?: 0L, prevLastSeq)
        if (lastSeq == 0L) {
            require(snapshot == null && segments.isEmpty()) { "空 v5 设备头不应包含快照或分段" }
        } else {
            require(highestCommitted == lastSeq) { "v5 设备头 lastSeq 与快照/分段末尾不一致" }
        }
        return DeviceHeadV5(schemaVersion, deviceId, generation, lastSeq, updatedAt, snapshot, segments)
    }

    internal fun parseParentRef(element: JsonElement?): ParentRefV5? {
        if (element == null || element.isJsonNull) return null
        require(element.isJsonObject) { "v5 parent 必须为对象或 null" }
        val obj = element.asJsonObject
        val deviceId = obj["deviceId"].nonBlankString() ?: error("parent.deviceId 非法")
        require(UUID_RE.matches(deviceId)) { "parent.deviceId 格式非法" }
        val seq = obj["seq"].nonNegativeLong() ?: error("parent.seq 非法")
        val segment = obj["segment"]?.takeUnless { it.isJsonNull }?.let {
            it.nonBlankString() ?: error("parent.segment 非法")
        }
        val entryHash = obj["entryHash"].nonBlankString() ?: error("parent.entryHash 非法")
        require(HEX64_LOWER.matches(entryHash)) { "parent.entryHash 格式非法" }
        return ParentRefV5(deviceId, seq, segment, entryHash)
    }

    fun parseSegment(
        text: String,
        expectedDeviceId: String,
        expectedFirstSeq: Long,
        expectedLastSeq: Long,
    ): List<SegmentEntryV5> {
        val entries = mutableListOf<SegmentEntryV5>()
        for (line in text.split('\n')) {
            val trimmed = line.trim()
            if (trimmed.isEmpty()) continue
            val obj = runCatching { JsonParser.parseString(trimmed).asJsonObject }
                .getOrElse { throw IllegalArgumentException("v5 分段 JSONL 解析失败", it) }
            val seq = obj["seq"].nonNegativeLong() ?: error("v5 分段记录缺少 seq")
            val operationId = obj["operationId"].nonBlankString() ?: error("v5 分段记录缺少 operationId")
            val deviceId = obj["deviceId"].nonBlankString() ?: error("v5 分段记录缺少 deviceId")
            require(UUID_RE.matches(deviceId) && deviceId.equals(expectedDeviceId, ignoreCase = true)) {
                "v5 分段记录 deviceId 不匹配"
            }
            val ts = obj["ts"].nonBlankString() ?: error("v5 分段记录缺少 ts")
            val type = obj["type"].nonBlankString() ?: error("v5 分段记录缺少 type")
            val id = obj["id"].nonBlankString() ?: error("v5 分段记录缺少 id")
            val op = obj["op"].nonBlankString() ?: error("v5 分段记录缺少 op")
            require(op == "upsert" || op == "delete") { "v5 分段记录 op 非法" }
            require(seq in expectedFirstSeq..expectedLastSeq) { "v5 分段记录 seq 超出声明范围" }
            val parent = parseParentRef(obj["parent"])
            val entryHash = obj["entryHash"].nonBlankString() ?: error("v5 分段记录缺少 entryHash")
            val payload = obj["payload"]?.takeIf { it.isJsonObject }?.asJsonObject
                ?: error("v5 分段记录缺少 payload 对象")
            val objectHash = obj["objectHash"]?.takeUnless { it.isJsonNull }?.let {
                val hash = it.nonBlankString() ?: error("v5 分段记录 objectHash 非法")
                require(HEX64_LOWER.matches(hash)) { "v5 分段记录 objectHash 非法" }
                hash
            }
            val computed = computeEntryHash(operationId, deviceId, type, id, op, parent, payload, objectHash)
            require(entryHash == computed || entryHash == computeEntryHash(operationId, deviceId, type, id, op, parent, payload, objectHash, legacy = true)) { "v5 分段记录 entryHash 校验不匹配" }
            entries.add(
                SegmentEntryV5(
                    seq = seq,
                    operationId = operationId,
                    deviceId = deviceId,
                    ts = ts,
                    type = type,
                    id = id,
                    op = op,
                    parent = parent,
                    entryHash = entryHash,
                    payload = payload,
                    objectHash = objectHash,
                ),
            )
        }
        require(entries.isNotEmpty()) { "v5 分段文件不能为空" }
        return entries
    }



    private fun normalizeStrongEtag(etag: String?): String? {
        val trimmed = etag?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.startsWith("W/", ignoreCase = true)) return null
        return trimmed.replace("\"", "")
    }

    fun planDevicePull(
        head: DeviceHeadV5?,
        knownSeq: Long,
        cachedEtag: String?,
        listedEtag: String?,
    ): PullPlanV5 {
        val cached = normalizeStrongEtag(cachedEtag)
        val listed = normalizeStrongEtag(listedEtag)
        if (cached != null && cached == listed) {
            return PullPlanV5(
                skipHeadFetch = true,
                effectiveKnownSeq = knownSeq,
                resetCursor = false,
                downloadSnapshot = null,
                downloadSegments = emptyList(),
            )
        }
        if (head == null) {
            return PullPlanV5(
                skipHeadFetch = false,
                effectiveKnownSeq = knownSeq,
                resetCursor = false,
                downloadSnapshot = null,
                downloadSegments = emptyList(),
            )
        }
        val resetCursor = head.lastSeq < knownSeq
        val effectiveKnownSeq = if (resetCursor) 0L else knownSeq
        if (head.lastSeq <= effectiveKnownSeq) {
            return PullPlanV5(
                skipHeadFetch = false,
                effectiveKnownSeq = effectiveKnownSeq,
                resetCursor = resetCursor,
                downloadSnapshot = null,
                downloadSegments = emptyList(),
            )
        }
        val snapshot = head.snapshot
        if (snapshot != null && effectiveKnownSeq < snapshot.lastSeq) {
            return PullPlanV5(
                skipHeadFetch = false,
                effectiveKnownSeq = effectiveKnownSeq,
                resetCursor = resetCursor,
                downloadSnapshot = snapshot,
                downloadSegments = head.segments.filter { it.lastSeq > snapshot.lastSeq },
            )
        }
        return PullPlanV5(
            skipHeadFetch = false,
            effectiveKnownSeq = effectiveKnownSeq,
            resetCursor = resetCursor,
            downloadSnapshot = null,
            downloadSegments = head.segments.filter { it.lastSeq > effectiveKnownSeq },
        )
    }

    fun shouldCreateSnapshot(head: DeviceHeadV5, serializedHeadBytes: Int? = null): Boolean {
        if (head.segments.size >= SNAPSHOT_SEGMENT_COUNT_THRESHOLD) return true
        val totalSegmentBytes = head.segments.sumOf { it.byteSize }
        if (totalSegmentBytes >= SNAPSHOT_SEGMENT_BYTES_THRESHOLD) return true
        val headBytes = serializedHeadBytes ?: serializeDeviceHead(head).toByteArray(StandardCharsets.UTF_8).size
        return headBytes >= MAX_HEAD_BYTES
    }

    fun classifyCausalRelation(
        localHeadEntryHash: String?,
        incomingEntryHash: String,
        incomingParentHash: String?,
        knownAncestors: Set<String>,
    ): CausalRelationV5 {
        if (localHeadEntryHash == incomingEntryHash) return CausalRelationV5.IDEMPOTENT
        if (incomingEntryHash in knownAncestors) return CausalRelationV5.ANCESTOR_OR_KNOWN
        if (localHeadEntryHash == null) return CausalRelationV5.FAST_FORWARD
        if (incomingParentHash == localHeadEntryHash) return CausalRelationV5.FAST_FORWARD
        return CausalRelationV5.CONCURRENT_CONFLICT
    }

    fun canClientWriteRepository(manifest: ProtocolManifestV5, clientSupportsV5Write: Boolean): Boolean =
        !(manifest.writeProtocol == SCHEMA_VERSION && !clientSupportsV5Write)

    fun parseProtocolManifest(text: String): ProtocolManifestV5 {
        val utf8Bytes = text.toByteArray(StandardCharsets.UTF_8)
        require(utf8Bytes.size <= MAX_HEAD_BYTES) { "protocol.json 超过 128 KiB 上限" }
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }
            .getOrElse { throw IllegalArgumentException("protocol.json 格式不正确", it) }
        val readProtocol = obj["readProtocol"].nonNegativeLong() ?: error("protocol.json 缺少 readProtocol")
        val writeProtocol = obj["writeProtocol"].nonNegativeLong() ?: error("protocol.json 缺少 writeProtocol")
        val updatedAt = obj["updatedAt"].nonBlankString() ?: error("protocol.json 缺少 updatedAt")
        require(readProtocol in 4L..5L && writeProtocol in 4L..5L) { "protocol.json 协议版本超出支持范围" }
        val baselineSha = obj["v5BaselineSha256"]?.takeUnless { it.isJsonNull }?.nonBlankString()
        if (baselineSha != null) {
            require(HEX64_LOWER.matches(baselineSha)) { "protocol.json 的 v5BaselineSha256 非法" }
        }
        return ProtocolManifestV5(
            readProtocol = readProtocol,
            writeProtocol = writeProtocol,
            migrationId = obj["migrationId"]?.takeUnless { it.isJsonNull }?.nonBlankString(),
            v4Fingerprint = obj["v4Fingerprint"]?.takeUnless { it.isJsonNull }?.nonBlankString(),
            v5BaselineSha256 = baselineSha,
            updatedAt = updatedAt,
        )
    }

    /** Compresses sorted JSONL snapshot text into deterministic UTF-8 gzip bytes. */
    fun encodeSnapshotGzip(jsonlText: String): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gzip ->
            gzip.write(jsonlText.toByteArray(StandardCharsets.UTF_8))
        }
        return out.toByteArray()
    }

    /** Decompresses a `.jsonl.gz` snapshot with bounded output protection against zip bombs. */
    fun decodeSnapshotGzip(compressed: ByteArray, maxBytes: Int = MAX_SNAPSHOT_UNCOMPRESSED_BYTES): String {
        GZIPInputStream(ByteArrayInputStream(compressed)).use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                require(total <= maxBytes) { "v5 快照解压后超过安全大小上限" }
                out.write(buffer, 0, read)
            }
            return out.toByteArray().toString(StandardCharsets.UTF_8)
        }
    }

    // -----------------------------------------------------------------------
    // Phase C Segment Builder, Snapshot Compactor, Migration Audit & Transport

    /**
     * Converts sequenced v4 journal `JsonObject` rows into an immutable v5 segment
     * (`.jsonl` body + [SegmentRefV5]), threading per-entity causal [ParentRefV5] pointers
     * identically to Rust `build_segment_from_v4_entries_v5` and TS `buildSegmentEntriesV5`.
     */
    fun buildSegmentFromV4Entries(
        deviceId: String,
        generation: Long,
        entriesWithSeq: List<JsonObject>,
        entityHeads: MutableMap<String, ParentRefV5> = mutableMapOf(),
    ): BuiltSegmentV5? {
        if (entriesWithSeq.isEmpty()) return null
        val built = ArrayList<SegmentEntryV5>(entriesWithSeq.size)
        for (row in entriesWithSeq) {
            val seq = row["seq"].nonNegativeLong()?.takeIf { it > 0L }
                ?: error("v5 分段构建需要正整数 seq")
            val entityType = row["type"].nonBlankString() ?: error("v5 分段构建缺少 type")
            val id = row["id"].nonBlankString() ?: error("v5 分段构建缺少 id")
            val op = row["op"].nonBlankString()?.takeIf { it == "upsert" || it == "delete" }
                ?: error("v5 分段构建 op 非法")
            val ts = row["ts"].nonBlankString() ?: Instant.now().toString()
            val operationId = row["operationId"].nonBlankString()
                ?: "$deviceId:$generation:$seq:$entityType:$id"
            val objectHash = row["hash"]?.takeUnless { it.isJsonNull }?.nonBlankString()
                ?.lowercase()
                ?.takeIf { HEX64_LOWER.matches(it) }
            val payload = row["payload"]?.takeIf { it.isJsonObject }?.asJsonObject?.deepCopy() ?: JsonObject()
            val ver = row["ver"].nonNegativeLong()
            if (ver != null && !payload.has(V4_VER_MARKER)) {
                payload.addProperty(V4_VER_MARKER, ver)
            }

            val entityKey = "$entityType:$id"
            val parent = entityHeads[entityKey]
            val entryHash = computeEntryHash(operationId, deviceId, entityType, id, op, parent, payload, objectHash)
            val entry = SegmentEntryV5(
                seq = seq,
                operationId = operationId,
                deviceId = deviceId,
                ts = ts,
                type = entityType,
                id = id,
                op = op,
                parent = parent,
                entryHash = entryHash,
                payload = payload,
                objectHash = objectHash,
            )
            entityHeads[entityKey] = ParentRefV5(deviceId = deviceId, seq = seq, segment = null, entryHash = entryHash)
            built.add(entry)
        }
        val firstSeq = built.first().seq
        val lastSeq = built.last().seq
        val jsonlText = built.joinToString("\n", postfix = "\n") { serializeSegmentEntry(it) }
        val utf8Bytes = jsonlText.toByteArray(StandardCharsets.UTF_8)
        require(utf8Bytes.size <= MAX_SEGMENT_BYTES) { "v5 分段超过上限" }
        val sha256 = WebdavJournalProtocol.sha256(utf8Bytes)
        val segRef = SegmentRefV5(
            firstSeq = firstSeq,
            lastSeq = lastSeq,
            path = relativeSegmentPath(deviceId, generation, firstSeq, lastSeq, sha256),
            sha256 = sha256,
            byteSize = utf8Bytes.size.toLong(),
        )
        return BuiltSegmentV5(built, jsonlText, segRef)
    }

    /** Converts a [SegmentEntryV5] back into Android's [WebdavJournalEntry], restoring `$v4Ver`. */
    fun segmentEntryToV4JournalEntry(entry: SegmentEntryV5): WebdavJournalEntry {
        val cleanPayload = entry.payload.deepCopy()
        val ver = cleanPayload.remove(V4_VER_MARKER).nonNegativeLong()
            ?: (entry.seq - 1L).coerceAtLeast(0L)
        return WebdavJournalEntry(
            seq = entry.seq,
            ts = entry.ts,
            op = entry.op,
            type = entry.type,
            id = entry.id,
            ver = ver,
            hash = entry.objectHash,
            payload = cleanPayload,
        )
    }

    /**
     * Compacts accumulated [SegmentEntryV5] rows into a sorted `.jsonl.gz` snapshot
     * preserving latest state per `(type, id)` (including tombstones) and bounded revisions.
     */
    fun compactEntriesToSnapshot(
        deviceId: String,
        generation: Long,
        entries: List<SegmentEntryV5>,
    ): Pair<SnapshotRefV5, ByteArray>? {
        if (entries.isEmpty()) return null
        val lastSeq = entries.maxOf { it.seq }
        val state = LinkedHashMap<String, SegmentEntryV5>()
        val revisions = LinkedHashMap<String, SegmentEntryV5>()
        for (entry in entries) {
            val key = "${entry.type}:${entry.id}"
            val target = if (entry.type == "revision") revisions else state
            val prev = target[key]
            if (prev == null || entry.seq >= prev.seq) {
                target[key] = entry
            }
        }

        val newestRevs = revisions.values.sortedByDescending { it.seq }
        val keptRevs = mutableListOf<SegmentEntryV5>()
        var revBytes = 0
        for (rev in newestRevs) {
            if (keptRevs.size >= MAX_V5_REVISION_ENTRIES) break
            val lineBytes = serializeSegmentEntry(rev).toByteArray(StandardCharsets.UTF_8).size + 1
            if (keptRevs.isNotEmpty() && revBytes + lineBytes > MAX_V5_REVISION_BYTES) break
            revBytes += lineBytes
            keptRevs.add(rev)
        }

        val merged = (state.values + keptRevs).sortedWith(
            compareBy<SegmentEntryV5> { it.seq }
                .thenBy { it.type }
                .thenBy { it.id },
        )
        val jsonl = merged.joinToString("\n", postfix = "\n") { serializeSegmentEntry(it) }
        require(jsonl.toByteArray(StandardCharsets.UTF_8).size <= MAX_SNAPSHOT_UNCOMPRESSED_BYTES) { "v5 快照解压后超过上限" }
        val compressed = encodeSnapshotGzip(jsonl)
        require(compressed.size <= MAX_SNAPSHOT_COMPRESSED_BYTES) { "v5 快照压缩后超过上限" }
        val sha256 = WebdavJournalProtocol.sha256(compressed)
        val snapRef = SnapshotRefV5(
            lastSeq = lastSeq,
            path = relativeSnapshotPath(deviceId, generation, lastSeq, sha256),
            sha256 = sha256,
            byteSize = compressed.size.toLong(),
        )
        return snapRef to compressed
    }

    private fun collectObjectHashesFromPayload(
        payload: JsonObject,
        directHash: String?,
        out: MutableSet<String>,
    ) {
        if (directHash != null && HEX64_LOWER.matches(directHash.lowercase())) {
            out.add(directHash.lowercase())
        }
        for (key in listOf("${'$'}payloadObject", "${'$'}assetObject", "objectHash")) {
            val h = payload[key]?.takeUnless { it.isJsonNull }?.nonBlankString()?.lowercase()
            if (h != null && HEX64_LOWER.matches(h)) out.add(h)
        }
        val tiptapObjHash = payload["tiptapJson"]?.takeIf { it.isJsonObject }?.asJsonObject
            ?.get("${'$'}object")?.takeUnless { it.isJsonNull }?.nonBlankString()?.lowercase()
        if (tiptapObjHash != null && HEX64_LOWER.matches(tiptapObjHash)) {
            out.add(tiptapObjHash)
        }
    }

    /** Pure §11 migration acceptance verifier matching Rust `verify_v4_to_v5_migration_baseline`. */
    fun verifyV4ToV5MigrationBaseline(
        v4Journals: Map<String, List<WebdavJournalEntry>>,
        v5EntriesByDevice: Map<String, List<SegmentEntryV5>>,
    ): MigrationAuditReportV5 {
        val v4State = TreeMap<String, String>()
        val v4Revs = TreeSet<String>()
        val v4Objects = TreeSet<String>()
        val v4LastSeqs = TreeMap<String, Long>()

        for (device in v4Journals.keys.sorted()) {
            val rows = v4Journals[device].orEmpty()
            v4LastSeqs[device] = rows.maxOfOrNull { it.seq } ?: 0L
            for (row in rows) {
                val key = "$device:${row.type}:${row.id}"
                if (row.type == "revision") v4Revs.add(key) else v4State[key] = row.op
                collectObjectHashesFromPayload(row.payload, row.hash, v4Objects)
            }
        }

        val v5State = TreeMap<String, String>()
        val v5Revs = TreeSet<String>()
        val v5Objects = TreeSet<String>()
        val v5LastSeqs = TreeMap<String, Long>()

        for (device in v5EntriesByDevice.keys.sorted()) {
            val rows = v5EntriesByDevice[device].orEmpty()
            v5LastSeqs[device] = rows.maxOfOrNull { it.seq } ?: 0L
            for (row in rows) {
                val key = "$device:${row.type}:${row.id}"
                if (row.type == "revision") v5Revs.add(key) else v5State[key] = row.op
                collectObjectHashesFromPayload(row.payload, row.objectHash, v5Objects)
            }
        }

        val mismatches = mutableListOf<String>()
        if (v4LastSeqs != v5LastSeqs) {
            mismatches.add("设备末尾序号不一致：v4=$v4LastSeqs, v5=$v5LastSeqs")
        }
        if (v4State != v5State) {
            mismatches.add("状态实体或墓碑集合不一致：v4=${v4State.size} 项, v5=${v5State.size} 项")
        }
        if (v4Revs != v5Revs) {
            mismatches.add("版本历史数不一致：v4=${v4Revs.size} 项, v5=${v5Revs.size} 项")
        }
        if (v4Objects != v5Objects) {
            mismatches.add("关联对象哈希集合不一致：v4=${v4Objects.size} 项, v5=${v5Objects.size} 项")
        }

        val tombstoneCount = v5State.values.count { it == "delete" }
        val stateEntityCount = (v5State.size - tombstoneCount).coerceAtLeast(0)
        fun fingerprintJson(
            lastSeqs: Map<String, Long>,
            objects: Set<String>,
            revCount: Int,
            state: Map<String, String>,
        ): JsonObject = JsonObject().apply {
            add("lastSeqs", JsonObject().apply { lastSeqs.forEach { (k, v) -> addProperty(k, v) } })
            add("objects", JsonArray().apply { objects.forEach { add(it) } })
            addProperty("revs", revCount)
            add("state", JsonObject().apply { state.forEach { (k, v) -> addProperty(k, v) } })
        }

        val v4Fp = WebdavJournalProtocol.sha256(
            canonicalJson(fingerprintJson(v4LastSeqs, v4Objects, v4Revs.size, v4State)).toByteArray(StandardCharsets.UTF_8),
        )
        val v5Fp = WebdavJournalProtocol.sha256(
            canonicalJson(fingerprintJson(v5LastSeqs, v5Objects, v5Revs.size, v5State)).toByteArray(StandardCharsets.UTF_8),
        )

        return MigrationAuditReportV5(
            ok = mismatches.isEmpty(),
            stateEntityCount = stateEntityCount,
            tombstoneCount = tombstoneCount,
            revisionCount = v5Revs.size,
            objectCount = v5Objects.size,
            v4Fingerprint = v4Fp,
            v5BaselineSha256 = v5Fp,
            deviceLastSeqs = v5LastSeqs,
            mismatches = mismatches,
        )
    }

    internal fun readProtocolManifestIfPresent(store: WebdavV5RemoteStore): ProtocolManifestV5? {
        val text = store.getText(protocolManifestPath(store.rootPath), MAX_HEAD_BYTES) ?: return null
        return parseProtocolManifest(text)
    }

    internal fun enforceWriteGate(store: WebdavV5RemoteStore, mode: WebdavV5RolloutMode) {
        val manifest = readProtocolManifestIfPresent(store) ?: return
        if (!canClientWriteRepository(manifest, mode.supportsV5Write)) {
            throw IOException(
                "远端仓库已切换至 WebDAV v5 写入协议（writeProtocol=5），当前客户端处于只读模式，请切换至 v5 分段双写或升级客户端以防数据分叉",
            )
        }
    }

    internal fun inspectRepository(
        store: WebdavV5RemoteStore,
        mode: WebdavV5RolloutMode,
    ): WebdavV5RepositoryStatus {
        val root = store.rootPath
        val manifest = readProtocolManifestIfPresent(store)
        val v4DeviceCount = store.listNames("$root/journal")
            .filter { it.endsWith(".jsonl") }
            .map { it.removeSuffix(".jsonl") }
            .filter { UUID_RE.matches(it) }
            .distinct()
            .size

        val v5DeviceIds = store.listNames("$root/devices")
            .filter { UUID_RE.matches(it) }
            .distinct()
            .sorted()
        if (v5DeviceIds.size > SAFE_DEVICE_COUNT_LIMIT) {
            throw IOException("远端 v5 设备目录数量（${v5DeviceIds.size}）超过安全上限 $SAFE_DEVICE_COUNT_LIMIT，请先执行仓库维护")
        }

        val summaries = mutableListOf<WebdavV5DeviceSummary>()
        for (deviceId in v5DeviceIds) {
            val headText = store.getText(deviceHeadPath(root, deviceId), MAX_HEAD_BYTES) ?: continue
            val head = runCatching { parseDeviceHead(headText, deviceId) }.getOrNull() ?: continue
            summaries.add(
                WebdavV5DeviceSummary(
                    deviceId = deviceId,
                    generation = head.generation,
                    lastSeq = head.lastSeq,
                    segmentCount = head.segments.size,
                    hasSnapshot = head.snapshot != null,
                ),
            )
        }

        val canWriteV4 = manifest?.let { canClientWriteRepository(it, clientSupportsV5Write = false) } ?: true
        return WebdavV5RepositoryStatus(
            mode = mode,
            manifestReadProtocol = manifest?.readProtocol,
            manifestWriteProtocol = manifest?.writeProtocol,
            migrationId = manifest?.migrationId,
            v4DeviceCount = v4DeviceCount,
            v5DeviceCount = summaries.size,
            v5Devices = summaries,
            canWriteV4 = canWriteV4,
        )
    }

    private fun loadAllEntriesForCompaction(store: WebdavV5RemoteStore, head: DeviceHeadV5): List<SegmentEntryV5> {
        val all = mutableListOf<SegmentEntryV5>()
        val root = store.rootPath
        head.snapshot?.let { snap ->
            val path = resolveRefPath(root, snap.path)
            val bytes = store.getBytes(path, MAX_SNAPSHOT_COMPRESSED_BYTES)
                ?: throw IOException("v5 快照文件缺失：$path")
            if (bytes.size.toLong() != snap.byteSize || WebdavJournalProtocol.sha256(bytes) != snap.sha256) {
                throw IOException("v5 快照大小或 SHA-256 校验失败")
            }
            val jsonl = decodeSnapshotGzip(bytes)
            all.addAll(parseSegment(jsonl, head.deviceId, 1L, snap.lastSeq))
        }
        for (seg in head.segments) {
            val path = resolveRefPath(root, seg.path)
            val bytes = store.getBytes(path, MAX_SEGMENT_BYTES)
                ?: throw IOException("v5 分段文件缺失：$path")
            if (bytes.size.toLong() != seg.byteSize || WebdavJournalProtocol.sha256(bytes) != seg.sha256) {
                throw IOException("v5 分段大小或 SHA-256 校验失败")
            }
            val text = bytes.toString(StandardCharsets.UTF_8)
            all.addAll(parseSegment(text, head.deviceId, seg.firstSeq, seg.lastSeq))
        }
        return all
    }

    /**
     * Publishes an immutable v5 segment (and optional compacted `.jsonl.gz` snapshot)
     * followed by `devices/<device>/head.json` as the single atomic commit point (§5).
     */
    private data class ParentIndex(val head: DeviceHeadV5, val parents: Map<String, ParentRefV5>)
    @Volatile private var recentIndex: ParentIndex? = null

    internal fun publishDualWriteSegment(
        store: WebdavV5RemoteStore,
        deviceId: String,
        appendedEntriesWithSeq: List<JsonObject>,
    ): DeviceHeadV5 {
        val root = store.rootPath
        val headPath = deviceHeadPath(root, deviceId)
        val existingHead = store.getText(headPath, MAX_HEAD_BYTES)?.let { parseDeviceHead(it, deviceId) }
        val generation = existingHead?.generation ?: 1L

        val entityHeads = LinkedHashMap<String, ParentRefV5>()
        var verified: List<SegmentEntryV5>? = null
        if (existingHead != null) {
            val cached = recentIndex?.takeIf { it.head == existingHead }
            if (cached != null) {
                entityHeads.putAll(cached.parents)
            } else {
                verified = loadAllEntriesForCompaction(store, existingHead)
                for (entry in verified) {
                    entityHeads["${entry.type}:${entry.id}"] = ParentRefV5(
                        deviceId = entry.deviceId, seq = entry.seq, segment = null, entryHash = entry.entryHash,
                    )
                }
            }
        }

        val built = buildSegmentFromV4Entries(deviceId, generation, appendedEntriesWithSeq, entityHeads)
            ?: return existingHead ?: error("没有可发布的 v5 分段记录")

        var nextSnapshot = existingHead?.snapshot
        val nextSegments = existingHead?.segments?.toMutableList() ?: mutableListOf()
        val overlapsPrior = (nextSegments.lastOrNull()?.let { built.ref.firstSeq <= it.lastSeq } == true) ||
            (nextSnapshot?.let { built.ref.firstSeq <= it.lastSeq } == true)

        val (effectiveEntries, nextGeneration) = if (overlapsPrior) {
            nextSnapshot = null
            nextSegments.clear()
            val bumpedGen = generation + 1L
            val bumpedBuilt = buildSegmentFromV4Entries(deviceId, bumpedGen, appendedEntriesWithSeq, mutableMapOf())!!
            store.putBytesWithParent(
                resolveRefPath(root, bumpedBuilt.ref.path),
                bumpedBuilt.jsonlText.toByteArray(StandardCharsets.UTF_8),
            )
            nextSegments.add(bumpedBuilt.ref)
            bumpedBuilt.entries to bumpedGen
        } else {
            store.putBytesWithParent(
                resolveRefPath(root, built.ref.path),
                built.jsonlText.toByteArray(StandardCharsets.UTF_8),
            )
            nextSegments.add(built.ref)
            built.entries to generation
        }

        val updatedAt = Instant.now().toString()
        var candidateHead = DeviceHeadV5(
            schemaVersion = SCHEMA_VERSION,
            deviceId = deviceId,
            generation = nextGeneration,
            lastSeq = nextSegments.last().lastSeq,
            updatedAt = updatedAt,
            snapshot = nextSnapshot,
            segments = nextSegments,
        )

        if (shouldCreateSnapshot(candidateHead)) {
            val allEntries = buildList {
                if (existingHead != null && !overlapsPrior) {
                    addAll(verified ?: loadAllEntriesForCompaction(store, existingHead))
                }
                addAll(effectiveEntries)
            }
            compactEntriesToSnapshot(deviceId, candidateHead.generation, allEntries)?.let { (snapRef, gzBytes) ->
                store.putBytesWithParent(resolveRefPath(root, snapRef.path), gzBytes)
                candidateHead = candidateHead.copy(snapshot = snapRef, segments = emptyList())
            }
        }

        val headBytes = serializeDeviceHead(candidateHead).toByteArray(StandardCharsets.UTF_8)
        require(headBytes.size <= MAX_HEAD_BYTES) { "v5 设备头超过上限" }
        store.putBytesWithParent(headPath, headBytes)

        // Never substitute cached rows for verified snapshot input.
        recentIndex = if (!overlapsPrior && candidateHead.segments.isNotEmpty() && entityHeads.size <= 50_000)
            ParentIndex(candidateHead, entityHeads.toMap()) else null

        if (readProtocolManifestIfPresent(store) == null) {
            val manifest = ProtocolManifestV5(
                readProtocol = 5L,
                writeProtocol = 4L,
                updatedAt = updatedAt,
            )
            store.putBytesWithParent(
                protocolManifestPath(root),
                serializeProtocolManifest(manifest).toByteArray(StandardCharsets.UTF_8),
            )
        }
        return candidateHead
    }

    /**
     * Reads unread records from v5 `devices/<id>/head.json` peers during Phase C
     * `read-only` or `dual-write` pulls, skipping peers whose v4 journal already
     * supplied equal or newer sequences in the same pull round.
     */
    internal fun pullV5Peers(
        store: WebdavV5RemoteStore,
        knownSeqs: Map<String, Long>,
        v4MaxSeqs: Map<String, Long>,
    ): PullV5PeersResult {
        val root = store.rootPath
        val v5Devices = store.listNames("$root/devices")
            .filter { UUID_RE.matches(it) }
            .distinct()
            .sorted()
        if (v5Devices.size > SAFE_DEVICE_COUNT_LIMIT) {
            throw IOException("远端 v5 设备数（${v5Devices.size}）超过安全阈值 $SAFE_DEVICE_COUNT_LIMIT")
        }

        val peers = mutableListOf<PulledV5Peer>()
        val warnings = mutableListOf<String>()

        for (deviceId in v5Devices) {
            val headText = store.getText(deviceHeadPath(root, deviceId), MAX_HEAD_BYTES) ?: continue
            val head = try {
                parseDeviceHead(headText, deviceId)
            } catch (error: Exception) {
                warnings.add("v5 设备 $deviceId 头校验失败：${error.message}")
                continue
            }
            if ((v4MaxSeqs[deviceId] ?: 0L) >= head.lastSeq) continue

            val known = maxOf(knownSeqs[deviceId] ?: 0L, v4MaxSeqs[deviceId] ?: 0L)
            val plan = planDevicePull(head, known, cachedEtag = null, listedEtag = null)
            if (plan.resetCursor) {
                warnings.add("v5 设备 $deviceId 序号从 $known 回退到 ${head.lastSeq}，已从快照重新读取")
            }

            val deviceRows = mutableListOf<SegmentEntryV5>()
            var peerFailed = false
            plan.downloadSnapshot?.let { snapshot ->
                val path = runCatching { resolveRefPath(root, snapshot.path) }.getOrElse {
                    warnings.add(it.message ?: "v5 快照路径非法")
                    peerFailed = true
                    ""
                }
                if (!peerFailed) {
                    val bytes = store.getBytes(path, MAX_SNAPSHOT_COMPRESSED_BYTES)
                    if (bytes == null) {
                        warnings.add("v5 设备 $deviceId 快照文件缺失")
                        peerFailed = true
                    } else if (bytes.size.toLong() != snapshot.byteSize || WebdavJournalProtocol.sha256(bytes) != snapshot.sha256) {
                        warnings.add("v5 设备 $deviceId 快照字节数或哈希不匹配")
                        peerFailed = true
                    } else {
                        runCatching {
                            val jsonl = decodeSnapshotGzip(bytes)
                            parseSegment(jsonl, deviceId, 1L, snapshot.lastSeq)
                        }.onSuccess { rows ->
                            deviceRows.addAll(rows)
                        }.onFailure { err ->
                            warnings.add("v5 设备 $deviceId 快照内容非法：${err.message}")
                            peerFailed = true
                        }
                    }
                }
            }
            if (peerFailed) continue

            for (segment in plan.downloadSegments) {
                val path = try { resolveRefPath(root, segment.path) } catch (e: Exception) {
                    peerFailed = true
                    break
                }
                val bytes = store.getBytes(path, MAX_SEGMENT_BYTES)
                if (bytes == null) {
                    warnings.add("v5 设备 $deviceId 分段缺失：${segment.path}")
                    peerFailed = true
                    break
                }
                if (bytes.size.toLong() != segment.byteSize || WebdavJournalProtocol.sha256(bytes) != segment.sha256) {
                    warnings.add("v5 设备 $deviceId 分段字节数或哈希不匹配")
                    peerFailed = true
                    break
                }
                val parsed = runCatching {
                    parseSegment(bytes.toString(StandardCharsets.UTF_8), deviceId, segment.firstSeq, segment.lastSeq)
                }.getOrElse { err ->
                    warnings.add("v5 设备 $deviceId 分段校验失败：${err.message}")
                    peerFailed = true
                    emptyList()
                }
                if (peerFailed) break
                deviceRows.addAll(parsed)
            }
            if (peerFailed) continue

            val unread = deviceRows
                .filter { it.seq > plan.effectiveKnownSeq }
                .map(::segmentEntryToV4JournalEntry)
            if (unread.isNotEmpty() || plan.resetCursor) {
                peers.add(PulledV5Peer(deviceId = deviceId, resetCursor = plan.resetCursor, entries = unread))
            }
        }

        return PullV5PeersResult(peers = peers, v5DeviceIds = v5Devices, warnings = warnings)
    }
}
