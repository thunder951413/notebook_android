package io.github.notebook.android.sync

import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * WebDAV v5 segmented causal sync protocol core (`docs/JIANGUOYUN_SYNC_V5.md`).
 *
 * Byte-for-byte compatible with `@notebook/sync-contract` (TypeScript) and
 * `crates/notebook-sync/src/v5.rs` (Rust), verified against shared vectors in
 * `SyncContractFixtures/webdav-v5/`.
 */
internal object WebdavV5Protocol {
    const val SCHEMA_VERSION = 5L
    const val MAX_HEAD_BYTES = 128 * 1024
    const val MAX_SNAPSHOT_UNCOMPRESSED_BYTES = 64 * 1024 * 1024
    const val SNAPSHOT_SEGMENT_COUNT_THRESHOLD = 64
    const val SNAPSHOT_SEGMENT_BYTES_THRESHOLD = 8L * 1024 * 1024
    const val SAFE_DEVICE_COUNT_LIMIT = 64

    private val UUID_RE = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$", RegexOption.IGNORE_CASE)
    private val HEX64_LOWER = Regex("^[0-9a-f]{64}$")
    private val INTEGER_TEXT = Regex("^\\d+$")
    private val rawGson = GsonBuilder().disableHtmlEscaping().serializeNulls().create()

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

    /** Deterministic key-sorted JSON serialization matching Rust `canonical_json_v5` and TS `canonicalJsonV5`. */
    fun canonicalJson(element: JsonElement?): String {
        if (element == null || element.isJsonNull) return "null"
        if (element.isJsonPrimitive) return rawGson.toJson(element)
        if (element.isJsonArray) {
            return element.asJsonArray.joinToString(",", prefix = "[", postfix = "]") { canonicalJson(it) }
        }
        val obj = element.asJsonObject
        val sortedKeys = obj.keySet().sorted()
        return sortedKeys.joinToString(",", prefix = "{", postfix = "}") { key ->
            "${rawGson.toJson(key)}:${canonicalJson(obj.get(key))}"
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
        return WebdavJournalProtocol.sha256(canonicalJson(normalized).toByteArray(StandardCharsets.UTF_8))
    }

    private fun JsonElement?.nonNegativeLong(): Long? =
        this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber && INTEGER_TEXT.matches(it.asString) }
            ?.let { runCatching { it.asLong }.getOrNull() }
            ?.takeIf { it >= 0L }

    private fun JsonElement?.nonBlankString(): String? =
        this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString?.takeIf { it.isNotBlank() }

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
            require(entryHash == computed) { "v5 分段记录 entryHash 校验不匹配" }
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
        val headBytes = serializedHeadBytes ?: rawGson.toJson(head).toByteArray(StandardCharsets.UTF_8).size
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
        val obj = runCatching { JsonParser.parseString(text).asJsonObject }
            .getOrElse { throw IllegalArgumentException("protocol.json 格式不正确", it) }
        val readProtocol = obj["readProtocol"].nonNegativeLong() ?: error("protocol.json 缺少 readProtocol")
        val writeProtocol = obj["writeProtocol"].nonNegativeLong() ?: error("protocol.json 缺少 writeProtocol")
        val updatedAt = obj["updatedAt"].nonBlankString() ?: error("protocol.json 缺少 updatedAt")
        require(readProtocol in 4L..5L && writeProtocol in 4L..5L) { "protocol.json 协议版本超出支持范围" }
        return ProtocolManifestV5(
            readProtocol = readProtocol,
            writeProtocol = writeProtocol,
            migrationId = obj["migrationId"]?.takeUnless { it.isJsonNull }?.nonBlankString(),
            v4Fingerprint = obj["v4Fingerprint"]?.takeUnless { it.isJsonNull }?.nonBlankString(),
            v5BaselineSha256 = obj["v5BaselineSha256"]?.takeUnless { it.isJsonNull }?.nonBlankString(),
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
}
