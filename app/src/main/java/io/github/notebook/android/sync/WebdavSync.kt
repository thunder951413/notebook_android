package io.github.notebook.android.sync

import android.content.Context
import android.content.SharedPreferences
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.notebook.android.BuildConfig
import io.github.notebook.android.data.ApiSyncVersionEntity
import io.github.notebook.android.data.AssetEntity
import io.github.notebook.android.data.FolderEntity
import io.github.notebook.android.data.NotebookDao
import io.github.notebook.android.data.TagEntity
import io.github.notebook.android.data.TodoStepEntity
import io.github.notebook.android.diagnostics.DiagnosticEvent
import io.github.notebook.android.diagnostics.DiagnosticLevel
import io.github.notebook.android.diagnostics.DiagnosticLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.max

data class WebdavSettings(
    val baseUrl: String = "https://dav.jianguoyun.com/dav/",
    val username: String = "",
    val appPassword: String = "",
    val remotePath: String = "notebook_backup",
    /** Optional secret used only for private-note encryption (not WebDAV auth). */
    val syncPassword: String = "",
    /** Experimental WebDAV v5 rollout mode (`off` | `read-only` | `dual-write`). */
    val v5Mode: WebdavV5RolloutMode = WebdavV5RolloutMode.OFF,
)

data class WebdavTestResult(val ok: Boolean, val remotePathExists: Boolean, val latencyMs: Long, val message: String)

internal class MissingAttachmentException(filename: String) : java.io.IOException(
    "附件 $filename 在本机和云端均无法恢复。待同步内容已保留，请在原设备恢复附件后重试。",
)

internal data class WebdavJournalEntry(
    val seq: Long,
    val ts: String,
    val op: String,
    val type: String,
    val id: String,
    val ver: Long,
    val hash: String?,
    val payload: JsonObject,
    @Transient val encrypted:Boolean=false,
)

/** Small commit marker written after a journal PUT. Old v4 clients ignore it. */
internal data class WebdavJournalHead(
    val version: Int,
    val deviceId: String,
    val lastSeq: Long,
    val journalBytes: Int,
    val journalSha256: String,
    val updatedAt: String,
    val stateEntries: Int,
    val historyEntries: Int,
)

/** Wire format shared with Notebook Next Electron/desktop (v4 append-only journal). */
internal object WebdavJournalProtocol {
    const val DEFAULT_WORKSPACE_ID = "00000000-0000-4000-8000-000000000001"
    const val EXTERNALIZE_BYTES = 2048
    const val MAX_LOG_BYTES = 100 * 1024 * 1024
    const val MAX_ENTRIES = 100_000
    const val MAX_OBJECT_BYTES = 100 * 1024 * 1024
    const val MAX_HEAD_BYTES = 64 * 1024
    const val MAX_REVISION_ENTRIES = 256
    const val MAX_REVISION_BYTES = 2 * 1024 * 1024
    const val OBJECT_MARKER = "${'$'}object"
    const val PAYLOAD_OBJECT_MARKER = "${'$'}payloadObject"
    private val DEVICE_ID_PATTERN = Regex("^[0-9a-f-]{36}$", RegexOption.IGNORE_CASE)
    private val HASH_PATTERN = Regex("^[0-9a-f]{64}$", RegexOption.IGNORE_CASE)

    fun validDeviceId(deviceId: String) = DEVICE_ID_PATTERN.matches(deviceId)
    fun requireDeviceId(deviceId: String): String {
        require(validDeviceId(deviceId)) { "设备 ID 不正确：$deviceId" }
        return deviceId
    }

    fun requireHash(hash: String): String {
        require(HASH_PATTERN.matches(hash)) { "对象哈希格式不正确：$hash" }
        return hash
    }

    fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    fun sha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(1024 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) break
            if (count > 0) digest.update(buffer, 0, count)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Parse `<device>.head.json` for [deviceId] (fixture: journal-head.json in
     * SyncContractFixtures/webdav-v4, shared with the desktop clients).
     */
    fun parseHead(text: String, deviceId: String): WebdavJournalHead {
        require(text.toByteArray(Charsets.UTF_8).size <= MAX_HEAD_BYTES) { "远端日志索引超过 64 KiB 上限" }
        val head = parseHead(text)
        require(head.deviceId == deviceId) { "远端日志索引设备 ID 不匹配" }
        return head
    }

    fun parseHead(text: String): WebdavJournalHead {
        val root = runCatching { JsonParser.parseString(text).asJsonObject }.getOrElse { error("远端日志索引格式不正确") }
        val version = root["version"]?.asInt ?: error("远端日志索引缺少版本")
        require(version == 1) { "远端日志索引版本不支持" }
        val deviceId = requireDeviceId(root["deviceId"]?.asString ?: error("远端日志索引缺少设备 ID"))
        val lastSeq = root["lastSeq"]?.asLong ?: error("远端日志索引缺少序号")
        val journalBytes = root["journalBytes"]?.asInt ?: error("远端日志索引缺少大小")
        require(lastSeq >= 0 && journalBytes in 0..MAX_LOG_BYTES) { "远端日志索引不合法" }
        val hash = requireHash(root["journalSha256"]?.asString ?: error("远端日志索引缺少校验值"))
        val updatedAt = root["updatedAt"]?.takeIf { it.isJsonPrimitive }?.asString
            ?: error("远端日志索引缺少更新时间")
        val stateEntries = root["stateEntries"]?.asInt ?: error("远端日志索引缺少状态计数")
        val historyEntries = root["historyEntries"]?.asInt ?: error("远端日志索引缺少历史计数")
        require(stateEntries >= 0 && historyEntries >= 0) { "远端日志索引不合法" }
        return WebdavJournalHead(
            version, deviceId, lastSeq, journalBytes, hash, updatedAt, stateEntries, historyEntries,
        )
    }

    /** Parse a journal file body into entries, tolerating a trailing newline. */
    fun parseJournal(text: String): List<WebdavJournalEntry> {
        val gson = Gson()
        return text.split('\n').mapNotNull { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@mapNotNull null
            val root = runCatching { JsonParser.parseString(trimmed).asJsonObject }.getOrElse { error("远端日志包含无法解析的条目") }
            val op = root["op"]?.takeIf { it.isJsonPrimitive }?.asString
            require(op == "upsert" || op == "delete") { "远端日志包含非法操作" }
            val type = root["type"]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                .also { require(it.isNotBlank()) { "远端日志缺少实体类型" } }
            val id = root["id"]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty()
                .also { require(it.isNotBlank()) { "远端日志缺少实体 ID" } }
            val payload = root["payload"]?.takeIf { it.isJsonObject }?.asJsonObject ?: error("远端日志缺少内容")
            // Entity identity (type, id, references) is checked per record when it
            // is read for applying, so one bad record can be set aside instead
            // of rejecting the whole journal.
            val seq = root["seq"]?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asLong ?: error("远端日志缺少序号")
            require(seq >= 0) { "远端日志序号不合法" }
            val ver = root["ver"]?.takeUnless { it.isJsonNull }?.let { value ->
                require(value.isJsonPrimitive && value.asJsonPrimitive.isNumber && value.asLong >= 0) { "远端日志版本不合法" }
                value.asLong
            } ?: 0L
            WebdavJournalEntry(
                seq = seq,
                ts = root["ts"]?.takeIf { it.isJsonPrimitive }?.asString.orEmpty(),
                op = op,
                type = type,
                id = id,
                ver = ver,
                hash = root["hash"]?.takeIf { it.isJsonPrimitive }?.asString,
                payload = payload,
            )
        }
    }
}

/** Compacted journal: latest record per entity plus a bounded revision ring, ordered by seq. */
internal data class CompactedJournal(val entries: List<WebdavJournalEntry>, val stateEntries: Int, val historyEntries: Int)

/** Records a reader exposes from one downloaded peer journal (fixture: committed-view.json). */
internal data class CommittedView(val known: Long, val reset: Boolean, val mismatch: Boolean, val seqs: List<Long>, val truncated: Boolean = false, val journalLastSeq: Long = 0L)

/** What one fetched peer journal yields (fixture: pull-isolation.json). */
internal data class DeviceAssessment(
    val known: Long, val reset: Boolean, val mismatch: Boolean, val blocked: WebdavBlockCode?,
    val journalLastSeq: Long, val seqs: List<Long>, val entries: List<WebdavJournalEntry>,
)

/** Decision taken before downloading a peer journal (fixture: committed-view.json). */
internal data class JournalReadPlan(val known: Long, val reset: Boolean, val fetch: Boolean)

/**
 * Pure protocol rules shared with the desktop clients and exercised by the
 * cross-platform fixtures in SyncContractFixtures/webdav-v4.
 */
internal object WebdavProtocolRules {
    private val gson = GsonBuilder().disableHtmlEscaping().create()

    /**
     * HTTPS everywhere in release builds (stricter than the desktop shells,
     * which also allow loopback HTTP); debug builds accept plain HTTP for
     * local test servers. Fixture: base-url.json ("loopback" cases).
     */
    fun requireBaseUrl(value: String, allowInsecureHttp: Boolean = false): java.net.URI {
        val uri = runCatching { java.net.URI(value.trim()) }.getOrElse { throw IllegalArgumentException("WebDAV 服务器地址格式不正确") }
        require(uri.scheme == "https" || (allowInsecureHttp && uri.scheme == "http")) { "正式版同步服务必须使用 HTTPS" }
        require(!uri.host.isNullOrBlank()) { "WebDAV 服务器地址缺少主机名" }
        return uri
    }

    val SYNC_DEPENDENCY_RANK: Map<String, Int> = mapOf(
        "notebook" to 0,
        "section" to 1,
        "tag" to 2,
        "page" to 3,
        "document" to 4,
        "asset" to 4,
        "task_step" to 4,
        "page_tag" to 4,
        "page_link" to 4,
        "revision" to 4,
        "reading_position" to 4,
    )

    fun outboxDependencyOrderKey(entityType: String, operation: String): Int {
        val rank = SYNC_DEPENDENCY_RANK[entityType] ?: 5
        return if (operation == "delete") 11 - rank else rank
    }

    fun sortOutboxForPush(items: List<io.github.notebook.android.data.ApiSyncOutboxEntity>): List<io.github.notebook.android.data.ApiSyncOutboxEntity> =
        items.sortedWith(compareBy({ outboxDependencyOrderKey(it.entityType, it.operation) }, { it.createdAt }, { it.id }))

    fun compact(entries: List<WebdavJournalEntry>): CompactedJournal {
        // State is an LWW snapshot (including tombstones); revisions are
        // bounded history, not an ever-growing event stream.
        val state = entries.filterNot { it.type == "revision" }
            .groupBy { it.type to it.id }.values.map { it.maxBy { entry -> entry.seq } }
        val revisions = entries.filter { it.type == "revision" }
            .groupBy { it.type to it.id }.values.map { it.maxBy { entry -> entry.seq } }
            .sortedByDescending { it.seq }
        var revisionBytes = 0
        val retainedRevisions = mutableListOf<WebdavJournalEntry>()
        for (revision in revisions) {
            val size = gson.toJson(revision).toByteArray(Charsets.UTF_8).size + 1
            if (retainedRevisions.size >= WebdavJournalProtocol.MAX_REVISION_ENTRIES) break
            if (revisionBytes + size > WebdavJournalProtocol.MAX_REVISION_BYTES) break
            retainedRevisions.add(revision)
            revisionBytes += size
        }
        return CompactedJournal((state + retainedRevisions).sortedBy { it.seq }, state.size, retainedRevisions.size)
    }

    fun planJournalRead(headLastSeq: Long?, known: Long): JournalReadPlan = when {
        headLastSeq != null && headLastSeq < known -> JournalReadPlan(0L, reset = true, fetch = true)
        headLastSeq != null -> JournalReadPlan(known, reset = false, fetch = known < headLastSeq)
        else -> JournalReadPlan(known, reset = false, fetch = true)
    }

    fun committedView(entries: List<WebdavJournalEntry>, text: String, head: WebdavJournalHead?, known: Long): CommittedView {
        val journalLastSeq = entries.maxOfOrNull { it.seq } ?: 0L
        val reset = head == null && journalLastSeq < known
        val cursor = if (reset) 0L else known
        val bytes = text.toByteArray(Charsets.UTF_8)
        val mismatch = head != null && (bytes.size != head.journalBytes || !WebdavJournalProtocol.sha256(bytes).equals(head.journalSha256, ignoreCase = true))
        val seqs = entries.map { it.seq }.filter { it > cursor && it <= (head?.lastSeq ?: Long.MAX_VALUE) }
        return CommittedView(cursor, reset, mismatch, seqs, truncated = head != null && journalLastSeq < head.lastSeq, journalLastSeq = journalLastSeq)
    }

    /**
     * Like [planJournalRead], but a journal listed as shorter than the bytes the
     * marker committed is fetched even when the cursor is at the marker: it is
     * either mid-compaction or truncated, and only its last sequence tells which
     * (fixture: pull-isolation.json).
     */
    fun planJournalReadSized(head: WebdavJournalHead?, known: Long, listedBytes: Long?): JournalReadPlan {
        val plan = planJournalRead(head?.lastSeq, known)
        val suspicious = !plan.fetch && head != null && listedBytes != null && listedBytes < head.journalBytes
        return if (suspicious) plan.copy(fetch = true) else plan
    }

    /**
     * Judges a downloaded journal body against its (already parsed) marker. A
     * journal that fails to parse exposes nothing; a truncated one still
     * exposes its complete committed rows but is reported so nobody trusts the
     * gap. [text] is null when the file is gone.
     */
    fun assessJournal(text: String?, head: WebdavJournalHead?, known: Long): DeviceAssessment {
        fun withoutRows(blocked: WebdavBlockCode?) = DeviceAssessment(known, false, false, blocked, 0L, emptyList(), emptyList())
        // Gone between the listing and the read: only a problem when the marker
        // committed records this reader has not seen yet.
        if (text == null) return withoutRows(if (head != null && head.lastSeq > known) WebdavBlockCode.JOURNAL_MISSING else null)
        if (text.toByteArray(Charsets.UTF_8).size > WebdavJournalProtocol.MAX_LOG_BYTES) return withoutRows(WebdavBlockCode.JOURNAL_TOO_LARGE)
        val entries = try {
            WebdavJournalProtocol.parseJournal(text)
        } catch (error: Exception) {
            if (error is IOException || error is kotlin.coroutines.cancellation.CancellationException) throw error
            return withoutRows(WebdavBlockCode.JOURNAL_CORRUPT)
        }
        val view = committedView(entries, text, head, known)
        return DeviceAssessment(view.known, view.reset, view.mismatch, if (view.truncated) WebdavBlockCode.JOURNAL_TRUNCATED else null, view.journalLastSeq, view.seqs, entries)
    }

    /** Where a damaged journal is kept when it is rebuilt (never matched by a listing). */
    fun corruptBackupPath(path: String, stampMs: Long) = "$path.corrupt-$stampMs"

    private val integerText = Regex("^\\d+$")
    private fun com.google.gson.JsonElement?.integerOrNull(): Long? =
        this?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber && integerText.matches(it.asString) }?.let { runCatching { it.asLong }.getOrNull() }

    /**
     * The highest sequence number a damaged own journal and its marker still
     * vouch for (fixture: journal-rebuild.json). A rebuilt journal must
     * continue above it: other devices have already consumed everything up to
     * there. Both inputs are read leniently, since they are exactly the files
     * that failed strict parsing. Only integer values count.
     */
    fun rebuildFloor(journalText: String?, headText: String?): Long {
        val fromHead = headText?.let { runCatching { JsonParser.parseString(it).asJsonObject["lastSeq"].integerOrNull() }.getOrNull() } ?: 0L
        val fromRows = journalText?.split('\n')?.mapNotNull { line ->
            runCatching { JsonParser.parseString(line.trim()).asJsonObject["seq"].integerOrNull() }.getOrNull()
        }?.maxOrNull() ?: 0L
        return maxOf(fromHead, fromRows)
    }

    /** Devices are replayed in code point order of their id, records by seq (fixture: pull-order.json). */
    fun <T> pullOrder(items: List<T>, deviceId: (T) -> String, seq: (T) -> Long): List<T> =
        items.sortedWith(compareBy<T, String>(naturalOrder()) { deviceId(it) }.thenBy { seq(it) })
}

/** Per-device read cursor shared with the v4 journal repository. */
internal fun webdavDeviceId(prefs: SharedPreferences): String =
    prefs.getString("device", null) ?: UUID.randomUUID().toString().also { prefs.edit().putString("device", it).apply() }

/**
 * v4 append-only journal synchronizer over WebDAV (e.g. 坚果云), sharing the
 * ApiSync outbox/version tables so switching backends never loses queued
 * changes. Payload shapes match the /v1/sync API contract.
 */
internal data class RebuildOutcome(val backup: String?, val floorSeq: Long, val republished: Int)

internal const val OWN_JOURNAL_DAMAGED_MESSAGE = "本机在云端的同步日志已损坏，暂时无法上传。请在 同步设置 → 同步状态与修复 中选择“重建本机日志”。"

/** What still needs attention after a sync that otherwise succeeded. */
internal data class WebdavSyncIssues(val quarantined: List<QuarantinedRecord>, val blocked: List<WebdavBlockedDevice>, val v5Warnings: Int = 0) {
    val isEmpty get() = quarantined.isEmpty() && blocked.isEmpty() && v5Warnings == 0
}

/** A concurrent edit settled during the last sync: local kept, remote body copied when different. */
data class ResolvedWebdavConflict(val entityType: String, val entityId: String, val pageId: String?, val copyNoteId: String?)

class WebdavSyncClient(
    private val context: Context,
    private val dao: NotebookDao,
    private val prefs: SharedPreferences,
    private val api: ApiSyncClient,
    private val allowInsecureHttp: Boolean = BuildConfig.DEBUG,
    private val privacy: PrivateNoteIndex = PrivateNoteIndex(prefs),
    private val attachmentRoot: String = "next",
) {
    private val gson = GsonBuilder().disableHtmlEscaping().create()
    /** Entities that conflicted during the latest pull stay queued for the user. */
    private val conflictKeys = mutableSetOf<String>()
    private var privacyCipher=WebdavPrivacyCipher("")
    private var activeSettings: WebdavSettings? = null
    private val headCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, WebdavJournalHead>>()
    /** Conflicts settled automatically in the most recent [sync]. */
    @Volatile var lastResolved: List<ResolvedWebdavConflict> = emptyList()
        private set
    /** Number of records re-queued because the repository lost this device's journal. */
    @Volatile var lastRepublished: Int = 0
        private set
    private val resolved = mutableListOf<ResolvedWebdavConflict>()
    /** Devices whose journal could not be trusted in the latest [sync]. */
    @Volatile private var v5WarningCount = 0
    @Volatile internal var lastBlocked: List<WebdavBlockedDevice> = emptyList()
        private set
    /** Outgoing outbox items skipped in the latest [sync] due to isolated local/attachment issues. */
    @Volatile internal var lastPushSkipped: List<PushSkippedItem> = emptyList()
        private set

    fun fingerprint(settings: WebdavSettings) = "${settings.baseUrl.trim()}|${settings.username.trim()}|${settings.remotePath.trim()}"

    private fun headCacheKey(settings: WebdavSettings, deviceId: String) = "${fingerprint(settings)}|$deviceId"

    private fun clearHeadCache(settings: WebdavSettings) {
        val prefix = "${fingerprint(settings)}|"
        headCache.keys.removeIf { it.startsWith(prefix) }
    }

    private fun readJournalHead(settings: WebdavSettings, client: WebdavClient, deviceId: String, listedStrongEtag: String?): WebdavJournalHead? {
        val key = headCacheKey(settings, deviceId)
        if (listedStrongEtag != null) {
            val cached = headCache[key]
            if (cached != null && cached.first == listedStrongEtag) return cached.second
        }
        val fetched = client.getTextWithEtag(client.journalHeadPath(deviceId), WebdavJournalProtocol.MAX_HEAD_BYTES)
        if (fetched == null) {
            headCache.remove(key)
            return null
        }
        val parsed = try {
            WebdavJournalProtocol.parseHead(fetched.text, deviceId)
        } catch (error: Exception) {
            headCache.remove(key)
            throw error
        }
        val strongEtag = fetched.etag ?: listedStrongEtag
        if (strongEtag != null) headCache[key] = strongEtag to parsed else headCache.remove(key)
        return parsed
    }

    private fun client(settings: WebdavSettings) =
        WebdavClient(settings.baseUrl, settings.username, settings.appPassword, settings.remotePath, allowInsecureHttp = allowInsecureHttp)

    private fun validate(settings: WebdavSettings) {
        require(settings.baseUrl.isNotBlank()) { "请先配置坚果云 WebDAV 同步：服务器地址不能为空" }
        require(settings.username.isNotBlank()) { "请先配置坚果云 WebDAV 同步：用户名不能为空" }
        require(settings.appPassword.isNotBlank()) { "请先配置坚果云 WebDAV 同步：应用密码不能为空" }
        require(settings.remotePath.isNotBlank()) { "请先配置坚果云 WebDAV 同步：远端目录不能为空" }
    }

    suspend fun test(settings: WebdavSettings): WebdavTestResult = withContext(Dispatchers.IO) {
        val startedAt = System.currentTimeMillis()
        try {
            validate(settings)
            val client = client(settings)
            val exists = client.exists(safeRemotePath(settings.remotePath))
            if (!exists && !client.exists("")) throw IOException("WebDAV 服务器目录不可访问，请检查服务器地址")
            WebdavTestResult(true, exists, System.currentTimeMillis() - startedAt, "")
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            WebdavTestResult(false, false, System.currentTimeMillis() - startedAt, error.message ?: "无法连接 WebDAV 服务器")
        }
    }

    suspend fun inspectV5Status(settings: WebdavSettings): WebdavV5RepositoryStatus = withContext(Dispatchers.IO) {
        validate(settings)
        WebdavV5Protocol.inspectRepository(client(settings).asV5RemoteStore(), settings.v5Mode)
    }

    /** Restore only into a fresh database. Never create folders, seed, push or repair here. */
    internal suspend fun downloadDesktop(
        settings: WebdavSettings,
        expected: DesktopInventory,
        onProgress: (String) -> Unit,
    ) = withContext(Dispatchers.IO) {
        validate(settings)
        require(settings.v5Mode == WebdavV5RolloutMode.OFF)
        require(expected.pages > 0 || expected.tasks > 0)
        check(dao.allNoteIds().isEmpty() && knownSeqs(settings).isEmpty() &&
            dao.apiOutboxCount(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID) == 0)
        activeSettings = settings
        privacyCipher = WebdavPrivacyCipher(settings.syncPassword)
        val remote = client(settings)
        onProgress("正在读取电脑已同步的笔记和附件…")
        WebdavV5Protocol.enforceWriteGate(remote.asV5RemoteStore(), settings.v5Mode)
        val devices = pull(settings, remote, RemoteTransferLimits.Budget(), restoring = true)
        check(devices.isNotEmpty()) { "云端没有可用的电脑记录，请先在电脑上同步" }
        check(issues(settings).isEmpty && conflictKeys.isEmpty() && resolved.isEmpty()) {
            "云端存在未能读取的内容或冲突，请在电脑核对同步状态和隐私密钥"
        }
        check(dao.apiOutboxCount(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID) == 0) {
            "下载时产生了待上传内容，已停止切换"
        }
        onProgress("正在与电脑核对正文、待办、标签和附件…")
        val actual = readDesktopInventory(dao, privacy)
        check(actual == expected) {
            "云端内容与电脑不一致。请先在电脑完成同步，再生成新的重同步码"
        }
        // The verified private rows came from this repository. Do not seed them back.
        if (settings.syncPassword.isNotEmpty()) check(prefs.edit().putBoolean(privateSeedKey(settings), true).commit())
    }

    suspend fun sync(settings: WebdavSettings, onProgress: (String) -> Unit = {}) {
        validate(settings)
        withContext(Dispatchers.IO) {
            activeSettings = settings
            conflictKeys.clear()
            resolved.clear()
            lastResolved = emptyList()
            lastRepublished = 0
            lastBlocked = emptyList()
            lastPushSkipped = emptyList()
            privacyCipher=WebdavPrivacyCipher(settings.syncPassword)
            if(settings.syncPassword.isNotEmpty()) queuePrivateSnapshot(settings)
            val budget = RemoteTransferLimits.Budget()
            // Pull first so a device joining an existing repository adopts the
            // shared state before publishing; an empty repository is seeded by
            // the full local library (equivalent to the desktop migration).
            val client = client(settings)
            onProgress("正在读取云端更改…")
            // Records set aside earlier may be readable now (key configured, app
            // upgraded, object re-uploaded). A failure here must not stop the sync.
            runCatching { retryQuarantine(settings, automatic = true) }.onFailure { if (it is kotlin.coroutines.cancellation.CancellationException) throw it }
            val deviceIds = pull(settings, client, budget)
            val workspace = WebdavJournalProtocol.DEFAULT_WORKSPACE_ID
            val ownId = webdavDeviceId(prefs)
            // Nothing can be published while this device's own journal is damaged:
            // appending to it would fail (or, if truncated, could reuse sequence
            // numbers other devices already consumed). Say so instead of retrying.
            if (lastBlocked.any { it.deviceId == ownId && it.code != WebdavBlockCode.JOURNAL_MISSING }) throw IllegalStateException(OWN_JOURNAL_DAMAGED_MESSAGE)
            val ownSeq = knownSeqs(settings)[ownId] ?: 0L
            if (deviceIds.isEmpty() || (ownId !in deviceIds && ownSeq > 0)) {
                check(!prefs.getBoolean("desktopManaged", false)) {
                    "云端目录或手机日志缺失。为保护电脑笔记，已停止自动上传，请先在电脑核对同步目录"
                }
                // Empty folder, or this device's journal was deleted remotely:
                // other devices (and new installs) would never see existing
                // notes again. Publish the full library; sequence numbers
                // continue above the old cursor so stale readers still catch up.
                onProgress("云端缺少本机记录，正在重新排队全部内容…")
                val before = dao.apiOutboxCount(workspace)
                queueInitialSnapshot()
                if (settings.syncPassword.isNotEmpty()) {
                    prefs.edit().remove(privateSeedKey(settings)).commit()
                    queuePrivateSnapshot(settings)
                }
                if (deviceIds.isNotEmpty()) {
                    lastRepublished = maxOf(1, dao.apiOutboxCount(workspace) - before)
                    DiagnosticLogger.log(DiagnosticLevel.WARN, DiagnosticEvent.SYNC_REPUBLISH, counts = mapOf("queued" to lastRepublished.toLong(), "previousSeq" to ownSeq))
                }
            }
            else if (dao.apiOutboxCount(workspace) == 0 && (dao.dirtyNoteCount() > 0 || dao.dirtyAssetCount() > 0)) api.queueDirtyRecords(workspace)
            push(settings, client, budget, onProgress)
            // Second pull catches entries published by other devices while this
            // device was pushing (mirrors the API backend's pull/push/pull).
            onProgress("正在核对云端更改…")
            pull(settings, client, budget)
            lastResolved = resolved.toList()
        }
    }

    /** Repair: forget read positions so the next sync re-reads every journal (idempotent). */
    suspend fun resetReadPositions(settings: WebdavSettings) = withContext(Dispatchers.IO) {
        clearHeadCache(settings)
        prefs.edit().remove(knownSeqsKey(settings)).commit()
        dao.deleteApiCursorsWithPrefix(seqRowPrefix(settings))
    }

    /**
     * Repair for a device whose own journal can no longer be read or appended
     * to: keep copies of the damaged journal and marker, remove the live files
     * (journal first), and continue numbering above everything other devices
     * consumed. The whole library is queued for publication again. Nothing is
     * deleted unless its copy was stored first.
     */
    internal suspend fun rebuildOwnJournal(settings: WebdavSettings): RebuildOutcome = withContext(Dispatchers.IO) {
        validate(settings)
        val client = client(settings)
        val ownId = webdavDeviceId(prefs)
        WebdavV5Protocol.enforceWriteGate(client.asV5RemoteStore(), settings.v5Mode)
        val journalPath = client.journalPath(ownId)
        val headPath = client.journalHeadPath(ownId)
        val journal = client.getBytes(journalPath, WebdavJournalProtocol.MAX_LOG_BYTES)
        val head = client.getBytes(headPath, WebdavJournalProtocol.MAX_HEAD_BYTES * 2)
        val floor = WebdavProtocolRules.rebuildFloor(journal?.toString(Charsets.UTF_8), head?.toString(Charsets.UTF_8))
        val stamp = System.currentTimeMillis()
        var backup: String? = null
        if (journal != null) {
            backup = WebdavProtocolRules.corruptBackupPath(journalPath, stamp)
            client.putBytes(backup, journal)
        }
        if (head != null) client.putBytes(WebdavProtocolRules.corruptBackupPath(headPath, stamp), head)
        // Journal first: a marker without a journal is reported as missing,
        // while a journal without a marker would be read as a legacy one.
        client.delete(journalPath)
        client.delete(headPath)
        headCache.remove(headCacheKey(settings, ownId))
        prefs.edit().remove(syncedPrivateKey(settings)).commit()
        // The floor outlives the removed files: sequence numbers must never
        // move backwards, so it joins this device's own read position.
        val seqs = knownSeqs(settings)
        seqs[ownId] = maxOf(seqs[ownId] ?: 0L, floor)
        saveKnownSeqs(settings, seqs)
        lastBlocked = lastBlocked.filterNot { it.deviceId == ownId }
        val republished = queueFullRepublish(settings)
        DiagnosticLogger.log(DiagnosticLevel.WARN, DiagnosticEvent.SYNC_REPUBLISH, counts = mapOf("queued" to republished.toLong(), "previousSeq" to floor))
        RebuildOutcome(backup, floor, republished)
    }

    /** Repair: queue the whole library (and private data when a key is set) for publication. */
    suspend fun queueFullRepublish(settings: WebdavSettings): Int = withContext(Dispatchers.IO) {
        val workspace = WebdavJournalProtocol.DEFAULT_WORKSPACE_ID
        val before = dao.apiOutboxCount(workspace)
        queueInitialSnapshot()
        if (settings.syncPassword.isNotEmpty()) {
            privacyCipher = WebdavPrivacyCipher(settings.syncPassword)
            prefs.edit().remove(privateSeedKey(settings)).commit()
            queuePrivateSnapshot(settings)
        }
        maxOf(0, dao.apiOutboxCount(workspace) - before)
    }

    // ---- Pull -----------------------------------------------------------------

    private class JournalReplay(val deviceId:String,val entries:List<WebdavJournalEntry>,val own:Boolean=false) {
        val applied=BooleanArray(entries.size)
        var limit=entries.size
    }

    private fun requiredParentPage(entry:WebdavJournalEntry):String? {
        if(entry.op!="upsert")return null
        return when(entry.type) {
            "asset","task_step","reading_position","page_tag" -> entry.payload.string("pageId")
            "page_link" -> entry.payload.string("sourcePageId")
            else -> null
        }
    }

    private suspend fun pull(settings: WebdavSettings, client: WebdavClient, budget: RemoteTransferLimits.Budget, restoring: Boolean = false): List<String> {
        if (!restoring) client.ensureDirectory("${settings.remotePath.trim()}/journal")
        val listing = client.listJournal()
        val deviceIds = WebdavProtocolRules.pullOrder(listing.deviceIds, { it }, { 0L })
        val headOnlySet = listing.headOnlyDeviceIds.toHashSet()
        val candidateIds = WebdavProtocolRules.pullOrder((listing.deviceIds + listing.headOnlyDeviceIds).distinct(), { it }, { 0L })
        val seqs = knownSeqs(settings)
        val journals=mutableListOf<JournalReplay>()
        val bootstrap=seqs.isEmpty() && dao.allNotes().isEmpty()
        val ownId=webdavDeviceId(prefs)
        val blocked = mutableListOf<WebdavBlockedDevice>()
        val setAside = mutableListOf<QuarantinedRecord>()
        // Records applied beyond a cursor that is held back (by a record still
        // waiting for its note) must not be replayed as if they were new: a
        // replay of an old body over a newer local edit would look like a conflict.
        val appliedKey="webdav-applied:${fingerprint(settings)}"
        val appliedBeyond=runCatching{JsonParser.parseString(prefs.getString(appliedKey,"{}")).asJsonObject}.getOrDefault(JsonObject())
            .entrySet().associate{(device,values)->device to (runCatching{values.asJsonArray.map{it.asLong}.toSet()}.getOrDefault(emptySet()))}
        // Only the failure of one device's *data* is isolated. Network and
        // authentication errors (IOException) still fail the pull: they say
        // nothing about that device and hiding them would make every device
        // look healthy.
        for (deviceId in candidateIds) {
            var known = seqs[deviceId] ?: 0L
            var head: WebdavJournalHead? = null
            try {
                head = readJournalHead(settings, client, deviceId, listing.headEtags[deviceId])
            } catch (error: Exception) {
                if (error is IOException || error is kotlin.coroutines.cancellation.CancellationException) throw error
                blocked.add(WebdavBlockedDevice(deviceId, WebdavBlockCode.HEAD_CORRUPT, error.message.orEmpty(), known))
                continue
            }
            val missingFromListing = deviceId in headOnlySet
            // A marker behind our cursor means the journal was deleted and
            // recreated; skipping it would hide every new record. A marker at
            // or below the cursor means there is nothing new to download,
            // unless the listed size says the journal is shorter than committed
            // or `.head.json` appeared in PROPFIND without `.jsonl`.
            val plan = WebdavProtocolRules.planJournalReadSized(head, known, listing.sizes[deviceId])
            if (plan.reset) {
                DiagnosticLogger.log(DiagnosticLevel.WARN,DiagnosticEvent.SYNC_REPOSITORY_RESET,resourceId=deviceId,counts=mapOf("known" to known,"remote" to (head?.lastSeq ?: 0L)))
                known = 0L
                seqs[deviceId] = 0L
            }
            if (!plan.fetch && !missingFromListing) continue
            // No head is a legacy v4 journal; retain its full-read compatibility.
            val text = client.getText(client.journalPath(deviceId), maxBytes = WebdavJournalProtocol.MAX_LOG_BYTES)
            if (missingFromListing && text == null) {
                if (head != null) {
                    blocked.add(
                        WebdavBlockedDevice(
                            deviceId,
                            WebdavBlockCode.JOURNAL_MISSING,
                            "远端日志 $deviceId.jsonl 不存在，但提交标记指向序号 ${head.lastSeq}",
                            known,
                            head.lastSeq,
                            null,
                        ),
                    )
                }
                continue
            }
            if (text != null) {
                val journalBytes=utf8Size(text).toLong()
                budget.consume(journalBytes,journalBytes)
            }
            val assessment = WebdavProtocolRules.assessJournal(text, head, known)
            if (assessment.reset) {
                known = 0L
                seqs[deviceId] = 0L
            }
            assessment.blocked?.let { code ->
                val message = when (code) {
                    WebdavBlockCode.JOURNAL_CORRUPT -> "远端日志 $deviceId.jsonl 含有无法解析的记录"
                    WebdavBlockCode.JOURNAL_TRUNCATED -> "远端日志 $deviceId.jsonl 被截断（日志序号 ${assessment.journalLastSeq}，提交标记 ${head?.lastSeq ?: 0}）"
                    WebdavBlockCode.JOURNAL_MISSING -> "远端日志 $deviceId.jsonl 不存在，但提交标记指向序号 ${head?.lastSeq ?: 0}"
                    WebdavBlockCode.JOURNAL_TOO_LARGE -> "远端日志 $deviceId.jsonl 超过 100 MB 上限"
                    WebdavBlockCode.HEAD_CORRUPT -> ""
                }
                blocked.add(WebdavBlockedDevice(deviceId, code, message, known, head?.lastSeq, if (code == WebdavBlockCode.JOURNAL_TRUNCATED) assessment.journalLastSeq else null))
            }
            val entries = assessment.entries
            val visible = assessment.seqs.toHashSet()
            if (visible.isEmpty()) continue
            // A journal whose marker PUT failed (or an old writer without
            // markers) still contains only complete JSON rows. Expose the
            // committed sequence range instead of blocking every device until
            // the writer comes back; its unacknowledged rows are republished.

            val alreadyApplied=appliedBeyond[deviceId].orEmpty()
            val quarantinedSeqs = mutableSetOf<Long>()
            val decoded=entries.filter { it.seq in visible }.map { entry ->
                if(entry.seq in alreadyApplied)return@map entry
                try {
                    decodeEntry(client, entry, budget)
                } catch (error: Exception) {
                    // A record that cannot be read (object gone, no key, damaged)
                    // is set aside with its position instead of failing the
                    // sync; everything else in the journal still applies.
                    val failure = classifyMaterializeFailure(error) ?: throw error
                    if (failure.reason == QuarantineReason.NEEDS_KEY || failure.reason == QuarantineReason.BAD_KEY) {
                        retractLocalCleartextIfPublic(entry.type, entry.id, entry.ts)
                    }
                    setAside.add(quarantinedRecord(deviceId, entry, failure))
                    quarantinedSeqs.add(entry.seq)
                    entry
                }
            }
            journals.add(JournalReplay(deviceId,decoded,deviceId==ownId).apply{
                decoded.forEachIndexed{index,entry->if(entry.seq in alreadyApplied || entry.seq in quarantinedSeqs)applied[index]=true}
            })
        }
        val discoveredDeviceIds = deviceIds.toMutableList()
        v5WarningCount = 0
        if (settings.v5Mode.readsV5) {
            val v4MaxSeqs = HashMap<String, Long>()
            for (dev in candidateIds) {
                val maxPulled = journals.firstOrNull { it.deviceId == dev }?.entries?.maxOfOrNull { it.seq } ?: 0L
                v4MaxSeqs[dev] = maxOf(seqs[dev] ?: 0L, maxPulled)
            }
            val v5Pulled = WebdavV5Protocol.pullV5Peers(client.asV5RemoteStore(), seqs, v4MaxSeqs)
            v5WarningCount = v5Pulled.warnings.size
            for (v5Dev in v5Pulled.v5DeviceIds) {
                if (v5Dev !in discoveredDeviceIds) discoveredDeviceIds.add(v5Dev)
            }
            for (peer in v5Pulled.peers) {
                if (peer.resetCursor) {
                    DiagnosticLogger.log(DiagnosticLevel.WARN, DiagnosticEvent.SYNC_REPOSITORY_RESET, resourceId = peer.deviceId)
                    seqs[peer.deviceId] = 0L
                }
                if (peer.entries.isEmpty()) continue
                val alreadyApplied = appliedBeyond[peer.deviceId].orEmpty()
                val quarantinedSeqs = mutableSetOf<Long>()
                val decoded = peer.entries.map { entry ->
                    if (entry.seq in alreadyApplied) return@map entry
                    try {
                        decodeEntry(client, entry, budget)
                    } catch (error: Exception) {
                        val failure = classifyMaterializeFailure(error) ?: throw error
                        if (failure.reason == QuarantineReason.NEEDS_KEY || failure.reason == QuarantineReason.BAD_KEY) {
                            retractLocalCleartextIfPublic(entry.type, entry.id, entry.ts)
                        }
                        setAside.add(quarantinedRecord(peer.deviceId, entry, failure))
                        quarantinedSeqs.add(entry.seq)
                        entry
                    }
                }
                journals.add(JournalReplay(peer.deviceId, decoded, peer.deviceId == ownId).apply {
                    decoded.forEachIndexed { index, entry -> if (entry.seq in alreadyApplied || entry.seq in quarantinedSeqs) applied[index] = true }
                })
            }
        }
        val bootstrapParents=if(bootstrap)journals.flatMap{it.entries}.groupBy{it.type to it.id}.mapValues{(_,rows)->rows.maxOf{it.ver}} else emptyMap()
        // A compacted journal, or another device's journal, can contain a child
        // before its page. Defer that child without losing its cursor position,
        // then retry after all available parent records have been materialized.
        // Keep changes to the same entity in order, including a later delete.
        while(true) {
            var progressed=false
            for(journal in journals) {
                val blockedEntities=mutableSetOf<Pair<String,String>>()
                for(index in 0 until journal.limit) {
                    if(journal.applied[index])continue
                    val entry=journal.entries[index]
                    val entity=entry.type to entry.id
                    if(entity in blockedEntities)continue
                    if(entry.ver<(bootstrapParents[entity]?:entry.ver) && dao.apiVersion(api.versionKey(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID,entry.type,entry.id))==null) {
                        blockedEntities.add(entity);continue
                    }
                    val parent=requiredParentPage(entry)
                    if(parent!=null && dao.getNoteHeader(parent)==null && dao.tombstone("note|$parent")==null) {
                        blockedEntities.add(entity)
                        continue
                    }
                    if(!applyIsolated(client,entry,budget,journal.own,journal.deviceId,setAside)) {
                        journal.limit=index
                        break
                    }
                    journal.applied[index]=true
                    progressed=true
                }
            }
            if(progressed)continue
            // An unrelated conflict must not make an existing remote-only
            // parent look missing. Import only the absent page prerequisites
            // from validated tails; their source cursor still stops before
            // its unresolved conflict, and no existing local page is changed.
            val missingParents=journals.flatMap { journal ->
                (0 until journal.limit).mapNotNull { index ->
                    if(journal.applied[index])null else requiredParentPage(journal.entries[index])
                }
            }.toSet()
            for(journal in journals)for(index in journal.entries.indices) {
                if(journal.applied[index])continue
                val entry=journal.entries[index]
                if(entry.type!="page" || entry.op!="upsert" || entry.id !in missingParents || dao.getNoteHeader(entry.id)!=null)continue
                val knownPage=dao.apiVersion(api.versionKey(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID,"page",entry.id))
                if(knownPage!=null && dao.apiPage(entry.id)==null)continue
                if(applyIsolated(client,entry,budget,journal.own,journal.deviceId,setAside)) {
                    journal.applied[index]=true
                    progressed=true
                }
            }
            if(progressed)continue
            // A confirmed remote page tombstone makes its remaining children
            // obsolete. Consume those records without resurrecting the page.
            for(journal in journals)for(index in 0 until journal.limit) {
                if(journal.applied[index])continue
                val entry=journal.entries[index]
                val parent=requiredParentPage(entry)?:continue
                val parentVersion=dao.apiVersion(api.versionKey(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID,"page",parent))
                if(dao.getNoteHeader(parent)==null && dao.apiPage(parent)==null && parentVersion!=null) {
                    val key=api.versionKey(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID,entry.type,entry.id)
                    dao.putApiVersion(ApiSyncVersionEntity(key,maxOf(dao.apiVersion(key)?.version?:0L,entry.ver+1)))
                    journal.applied[index]=true
                    progressed=true
                }
            }
            if(!progressed)break
        }
        // A record whose note has not arrived yet (its page may sit in the
        // writer's next upload batch) keeps that device's cursor in place so it
        // is retried; later records were still applied above and replay
        // idempotently. It must not fail the whole sync or block publishing.
        // If the note never appears (deleted or private elsewhere), give up on
        // the record after two days so the cursor cannot stay stuck forever.
        val orphanKey="webdav-orphans:${fingerprint(settings)}"
        val firstSeen=runCatching{JsonParser.parseString(prefs.getString(orphanKey,"{}")).asJsonObject}.getOrDefault(JsonObject())
        val stillWaiting=JsonObject()
        val now=System.currentTimeMillis()
        for(journal in journals)for(index in 0 until journal.limit) {
            if(journal.applied[index])continue
            val entry=journal.entries[index]
            if(requiredParentPage(entry)==null)continue
            val key="${journal.deviceId}:${entry.seq}"
            val since=firstSeen[key]?.takeIf{it.isJsonPrimitive}?.asLong?:now
            if(now-since>ORPHAN_GRACE_MS) {
                DiagnosticLogger.log(DiagnosticLevel.WARN,DiagnosticEvent.SYNC_FAILURE,operationId="orphan-record-skipped",resourceId=entry.id,counts=mapOf("seq" to entry.seq))
                // Not silently dropped: kept in the quarantine so it can be retried.
                setAside.add(quarantinedRecord(journal.deviceId, entry, MaterializeFailure(QuarantineReason.INVALID_PAYLOAD, "所属笔记 48 小时内没有出现")))
                journal.applied[index]=true
            } else stillWaiting.addProperty(key,since)
        }
        if (restoring) check(journals.all { it.applied.all { done -> done } }) {
            "部分记录的所属笔记尚未出现，请先在电脑上完成同步"
        }
        prefs.edit().putString(orphanKey,stillWaiting.toString()).apply()
        val nextApplied=JsonObject()
        for(journal in journals) {
            val firstOpen=journal.entries.indices.firstOrNull{!journal.applied[it]}?:continue
            val beyond=com.google.gson.JsonArray()
            for(index in firstOpen+1 until journal.entries.size)if(journal.applied[index])beyond.add(journal.entries[index].seq)
            if(beyond.size()>0)nextApplied.add(journal.deviceId,beyond)
        }
        prefs.edit().putString(appliedKey,nextApplied.toString()).apply()
        for(journal in journals) {
            var committed=seqs[journal.deviceId]?:0L
            for((index,entry) in journal.entries.withIndex()) {
                if(!journal.applied[index])break
                committed=max(committed,entry.seq)
            }
            seqs[journal.deviceId]=committed
        }
        // Set-aside records are stored before the read position moves past
        // them: a crash in between re-reads them (idempotent) instead of
        // losing them.
        quarantine(settings).put(setAside)
        for (record in setAside) DiagnosticLogger.log(DiagnosticLevel.WARN, DiagnosticEvent.SYNC_FAILURE, operationId = "record-quarantined", resourceId = record.id, counts = mapOf("seq" to record.seq))
        for (device in blocked) DiagnosticLogger.log(DiagnosticLevel.WARN, DiagnosticEvent.SYNC_FAILURE, operationId = "device-blocked:${device.code.code}", resourceId = device.deviceId)
        lastBlocked = blocked.filterNot { it.deviceId == ownId && it.code == WebdavBlockCode.JOURNAL_MISSING }
        saveKnownSeqs(settings, seqs)
        return WebdavProtocolRules.pullOrder(discoveredDeviceIds, { it }, { 0L })
    }

    private fun quarantine(settings: WebdavSettings) = WebdavQuarantineStore(prefs, fingerprint(settings))

    private fun quarantinedRecord(deviceId: String, entry: WebdavJournalEntry, failure: MaterializeFailure) = QuarantinedRecord(
        deviceId = deviceId, seq = entry.seq, type = entry.type, id = entry.id, op = entry.op, ver = entry.ver,
        reason = failure.reason, message = failure.message, payload = entry.payload, hash = entry.hash, encrypted = entry.encrypted,
    )

    /** Download, decrypt and verify everything one journal record needs before it is applied. */
    private fun decodeEntry(client: WebdavClient, entry: WebdavJournalEntry, budget: RemoteTransferLimits.Budget): WebdavJournalEntry {
        if (entry.type !in SUPPORTED_TYPES) throw UnknownRecordTypeException(entry.type)
        var payload=entry.payload
        payload[WebdavJournalProtocol.PAYLOAD_OBJECT_MARKER]?.takeIf{it.isJsonPrimitive}?.asString?.let { marker ->
            val hash=WebdavJournalProtocol.requireHash(marker)
            payload=JsonParser.parseString(String(downloadObjectBytes(client,hash,budget),Charsets.UTF_8)).asJsonObject
        }
        val encrypted=WebdavPrivacyCipher.isEncrypted(payload)
        if(encrypted)payload=privacyCipher.decryptPayload(entry.type,entry.id,payload,entry.op,entry.ver)
        SyncEntityIdentityContract.requireChange(entry.type,entry.id,payload)
        return entry.copy(payload=payload,encrypted=entry.encrypted||encrypted)
    }

    /**
     * Applies one record; trouble with the record's own data sets it aside
     * (counted as consumed) instead of failing the sync. False still means a
     * conflict that holds the cursor.
     */
    private suspend fun applyIsolated(client: WebdavClient, entry: WebdavJournalEntry, budget: RemoteTransferLimits.Budget, own: Boolean, deviceId: String, setAside: MutableList<QuarantinedRecord>): Boolean {
        if (entry.type !in SUPPORTED_TYPES) {
            setAside.add(quarantinedRecord(deviceId, entry, MaterializeFailure(QuarantineReason.UNKNOWN_TYPE, "不支持的记录类型：${entry.type}")))
            return true
        }
        return try {
            applyJournalEntry(client, entry, budget, own)
        } catch (error: Exception) {
            val failure = classifyMaterializeFailure(error, applying = true) ?: throw error
            setAside.add(quarantinedRecord(deviceId, entry, failure))
            true
        }
    }

    /** Set-aside records and the devices whose journal could not be trusted, as of the latest sync. */
    internal fun issues(settings: WebdavSettings) = WebdavSyncIssues(quarantine(settings).list(), lastBlocked, v5WarningCount)

    /** Drop set-aside records the user chose not to keep. */
    fun dismissQuarantine(settings: WebdavSettings, keys: Collection<String>) = quarantine(settings).remove(keys)

    /** Try set-aside records again (all of them, or only those whose cause may be gone); returns how many remain. */
    suspend fun retryQuarantine(settings: WebdavSettings, automatic: Boolean = false): Int = withContext(Dispatchers.IO) {
        validate(settings)
        activeSettings = settings
        privacyCipher=WebdavPrivacyCipher(settings.syncPassword)
        val store = quarantine(settings)
        if (store.count() == 0) return@withContext 0
        val client = client(settings)
        val budget = RemoteTransferLimits.Budget()
        val ownId = webdavDeviceId(prefs)
        for (record in store.list()) {
            if (automatic && !shouldRetryAutomatically(record, settings.syncPassword.isNotEmpty())) continue
            val raw = WebdavJournalEntry(record.seq, "", record.op, record.type, record.id, record.ver, record.hash, record.payload, record.encrypted)
            try {
                val again = mutableListOf<QuarantinedRecord>()
                val consumed = applyIsolated(client, decodeEntry(client, raw, budget), budget, record.deviceId == ownId, record.deviceId, again)
                if (again.isNotEmpty()) store.put(again) else if (consumed) store.remove(listOf(record.key))
            } catch (error: Exception) {
                val failure = classifyMaterializeFailure(error) ?: throw error
                store.put(listOf(quarantinedRecord(record.deviceId, raw, failure)))
            }
        }
        store.count()
    }

    private fun shouldRetryAutomatically(record: QuarantinedRecord, hasKey: Boolean): Boolean = when (record.reason) {
        QuarantineReason.NEEDS_KEY, QuarantineReason.BAD_KEY -> hasKey && record.attempts < AUTOMATIC_RETRY_ATTEMPTS
        QuarantineReason.UNKNOWN_TYPE -> record.type in SUPPORTED_TYPES
        QuarantineReason.MISSING_OBJECT, QuarantineReason.OBJECT_CORRUPT -> record.attempts < AUTOMATIC_RETRY_ATTEMPTS
        // A newer app version may accept what an older one rejected: once per launch.
        QuarantineReason.INVALID_PAYLOAD -> retriedThisLaunch.add(record.key)
        else -> false
    }

    /** Returns false for a conflict so the caller can keep the cursor at the committed prefix. */
    private suspend fun applyJournalEntry(client: WebdavClient, entry: WebdavJournalEntry, budget: RemoteTransferLimits.Budget, fromOwnDevice: Boolean = false): Boolean {
        val type = entry.type
        val id = entry.id
        val version = entry.ver
        val operation = entry.op
        var payload = entry.payload
        if (type == "document" && operation == "upsert") {
            val payloadMarker = payload[WebdavJournalProtocol.PAYLOAD_OBJECT_MARKER]
                ?.takeIf { it.isJsonPrimitive }?.asString
            if (payloadMarker != null) {
                val hash = WebdavJournalProtocol.requireHash(payloadMarker)
                val bytes = downloadObjectBytes(client, hash, budget)
                require(WebdavJournalProtocol.sha256(bytes).equals(hash, ignoreCase = true)) { "远端对象 $hash 的 SHA-256 校验失败" }
                payload = JsonParser.parseString(String(bytes, Charsets.UTF_8)).asJsonObject
            }
        }
        if (operation == "upsert") try {
            SyncEntityIdentityContract.requireChange(type, id, payload)
        } catch (error: IllegalArgumentException) {
            throw IllegalArgumentException("云端 $type 记录（序号 ${entry.seq}）：${error.message}", error)
        }
        val writtenAt=runCatching{java.time.Instant.parse(entry.ts).toEpochMilli()}.getOrNull()
        if(operation=="upsert"&&(type=="page"||type=="document"))api.reviveRemotelyDeletedNote(id,writtenAt,entry.encrypted)
        if(api.consumeChangeForDeletedPage(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID,type,id,payload,version+1))return true
        // Compare the actual document, rather than an external-object marker,
        // when a retained cursor causes an already applied record to replay.
        if (type == "document" && operation == "upsert") {
            val marker = payload["tiptapJson"]?.takeIf { it.isJsonObject }?.asJsonObject
                ?.get(WebdavJournalProtocol.OBJECT_MARKER)?.takeIf { it.isJsonPrimitive }?.asString
            if (marker != null) {
                val hash = WebdavJournalProtocol.requireHash(marker)
                val bytes = downloadObjectBytes(client, hash, budget)
                require(WebdavJournalProtocol.sha256(bytes).equals(hash, ignoreCase = true)) { "远端对象 $hash 的 SHA-256 校验失败" }
                payload = payload.deepCopy()
                payload.add("tiptapJson", JsonParser.parseString(String(bytes, Charsets.UTF_8)))
            }
        }
        val pending = dao.apiOutboxItem(type, id)
        val affectedPage = api.pageIdFor(type, id, payload)
        val locallyDirty = affectedPage?.let { dao.get(it)?.dirty } == true
        val localVersion = dao.apiVersion(api.versionKey(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID, type, id))?.version ?: 0L
        // `ver` is a parent version. A second v0 record is a sibling of the
        // initial state, not an automatic overwrite: after accepting the first
        // v0 our local version is 1, so only an identical replay is safe. A few
        // early peers emitted v1 before a local baseline existed; accept that
        // historical 0 -> 1 progression once for compatibility.
        val parentMismatch = when {
            version == 0L -> localVersion != 0L
            localVersion == 0L && version == 1L -> false
            else -> version != localVersion
        }
        val localStateExists = hasLocalState(type, id, payload)
        // Our own journal only replays work this device already has; a lost
        // cursor must never turn that replay into a conflict.
        if(fromOwnDevice && (pending!=null || localVersion>=version+1))return true
        // A delete is authoritative whatever version it was written against:
        // the counters of two devices drift apart, and treating that drift as
        // a conflict (or as an old ancestor) silently kept deleted notes. Only
        // an edit this device has not sent yet keeps the note alive.
        val isDelete=operation=="delete"
        if (isDelete && payload.boolean("privacyRetraction")) {
            val privateLocal = (affectedPage != null && affectedPage in encryptedNoteIds()) ||
                (type == "section" && dao.getFolder(id)?.type == "encryptedFolder")
            if (privateLocal) {
                dao.putApiVersion(ApiSyncVersionEntity(api.versionKey(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID, type, id), maxOf(localVersion, version + 1)))
                return true
            }
        }
        if(!isDelete && pending==null && !locallyDirty && version+1<localVersion)return true
        // With an edit queued, a record older than the accepted baseline is an
        // ancestor this device has already moved past.
        if(!isDelete && pending!=null && version+1<localVersion)return true
        val compactedAdvance=pending==null && !locallyDirty && version>localVersion
        // Only the note's own page/body compete with an unsaved local edit;
        // tags, steps or attachments from another device are simply applied.
        val dirtyConflict=locallyDirty && (type=="page" || type=="document")
        if ((pending != null && (isDelete || version > pending.expectedVersion)) || dirtyConflict || (!isDelete && parentMismatch && !compactedAdvance && localStateExists && !sameRemoteState(type, id, payload, entry.hash))) {
            // Concurrent edits never stop synchronization: keep the local
            // version, republish it as the successor and keep the other
            // device's body as a separate "conflict copy" note.
            settleConflict(entry, payload, pending, localVersion, affectedPage)
            return true
        }
        // A retry/replay with identical content is safe to acknowledge without
        // rewriting local state. This is what prevents an old journal copy from
        // turning a matching snapshot into a false conflict.
        if (!isDelete && parentMismatch && !compactedAdvance && localStateExists) {
            dao.putApiVersion(ApiSyncVersionEntity(api.versionKey(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID, type, id), maxOf(localVersion, version + 1)))
            return true
        }
        if (type == "asset" && operation == "upsert") {
            val hash = payload.optionalString("objectHash") ?: entry.hash ?: payload.optionalString("checksum")
            require(hash != null) { "附件 $id 缺少对象哈希，已停止同步" }
            downloadAsset(client, id, payload, WebdavJournalProtocol.requireHash(hash), budget,entry.encrypted)
        }
        if(entry.encrypted && type=="page") {
            rememberPrivatePage(id,payload.optionalString("sectionId"))
            activeSettings?.let { recordSyncedPrivateEntity(it, "page", id) }
        }
        if(entry.encrypted && type=="section") {
            activeSettings?.let { recordSyncedPrivateEntity(it, "section", id) }
        }
        if(type=="notebook" && operation=="upsert") {
            val values=JsonParser.parseString(prefs.getString("webdavNotebookPayloads","{}")).asJsonObject
            values.add(id,payload);prefs.edit().putString("webdavNotebookPayloads",gson.toJson(values)).apply()
        }
        if (operation == "delete") api.applyDelete(type, id, payload, writtenAt ?: System.currentTimeMillis()) else when (type) {
            "notebook" -> dao.putApiNotebook(io.github.notebook.android.data.ApiNotebookEntity(
                id, payload.string("workspaceId", WebdavJournalProtocol.DEFAULT_WORKSPACE_ID), payload.string("name"),
                payload.optionalString("emoji"), payload.optionalString("color"), payload.integer("sortOrder"),
                payload.millis("createdAt"), payload.millis("updatedAt"), payload.optionalMillis("deletedAt"),
            ))
            "section" -> dao.putFolder(FolderEntity(
                id, payload.string("name"), payload.integer("sortOrder"), if(entry.encrypted)"encryptedFolder" else "noteFolder", payload.millis("updatedAt"),
                payload.string("notebookId", "personal"), payload.optionalString("parentSectionId"), payload.optionalString("color"),
            ))
            "tag" -> dao.putTag(TagEntity(id, payload.string("name"), payload.string("color", "gray"), payload.millis("updatedAt")))
            "page" -> api.applyPage(id, payload, version)
            "document" -> api.applyDocument(id, payload)
            "page_tag" -> api.applyPageTag(payload, true)
            "task_step" -> dao.putStep(TodoStepEntity(
                id, payload.string("pageId"), payload.string("text"), payload.boolean("checked"),
                payload.integer("sortOrder"), payload.millis("createdAt"),
            ))
            "reading_position" -> dao.putReadingPosition(io.github.notebook.android.data.ReadingPositionEntity(
                payload.string("pageId"), payload.integer("anchorUtf16Offset"), payload.double("viewportOffsetFraction"),
                payload.millis("updatedAt"), payload.string("deviceId"),
            ))
            "page_link" -> api.applyPageLink(id, payload)
            "revision" -> api.applyRevision(id, payload)
        }
        dao.putApiVersion(ApiSyncVersionEntity(api.versionKey(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID, type, id), version + 1))
        return true
    }

    private suspend fun settleConflict(entry: WebdavJournalEntry, payload: JsonObject, pending: io.github.notebook.android.data.ApiSyncOutboxEntity?, localVersion: Long, affectedPage: String?) {
        val workspace = WebdavJournalProtocol.DEFAULT_WORKSPACE_ID
        val target = maxOf(localVersion, pending?.expectedVersion ?: 0L, entry.ver + 1)
        dao.putApiVersion(ApiSyncVersionEntity(api.versionKey(workspace, entry.type, entry.id), target))
        if (pending != null) dao.rebaseApiOutbox(entry.type, entry.id, target)
        var copyId: String? = null
        if (entry.type == "document" && entry.op == "upsert") {
            val remoteBody = TipTapCodec.decode(api.documentRepresentation(payload))
            val local = dao.get(entry.id)
            if (remoteBody.isNotBlank() && remoteBody.trim() != local?.body?.trim()) copyId = createConflictCopy(local, entry.id, remoteBody, entry.encrypted)
        }
        affectedPage?.let { pageId ->
            dao.get(pageId)?.let { note ->
                val cleared = if (note.conflict) note.copy(conflict = false, conflictSnapshotJson = null).also { dao.put(it) } else note
                // A dirty note without a queued row must still reach the remote
                // as the successor of the branch it just superseded.
                if (pending == null && cleared.dirty && (entry.type == "page" || entry.type == "document")) api.queueNote(workspace, cleared)
            }
        }
        resolved += ResolvedWebdavConflict(entry.type, entry.id, affectedPage, copyId)
        DiagnosticLogger.log(
            DiagnosticLevel.WARN,
            DiagnosticEvent.SYNC_CONFLICT_RESOLVED,
            resourceId = entry.id,
            counts = mapOf("remoteParent" to entry.ver, "localVersion" to localVersion, "copy" to if (copyId != null) 1L else 0L),
        )
    }

    private suspend fun createConflictCopy(local: io.github.notebook.android.data.NoteEntity?, originalId: String, body: String, encrypted: Boolean): String {
        val now = System.currentTimeMillis()
        val copyId = UUID.randomUUID().toString()
        val stamp = java.text.SimpleDateFormat("M月d日 HH:mm", Locale.CHINA).format(Date(now))
        val firstLine = body.lineSequence().map { it.trimStart('#', ' ', '>').trim() }.firstOrNull { it.isNotBlank() }?.take(60)
        val baseTitle = local?.title?.takeIf { it.isNotBlank() } ?: firstLine ?: "未命名笔记"
        val copy = io.github.notebook.android.data.NoteEntity(
            id = copyId, title = "$baseTitle（冲突副本 $stamp）", body = body,
            previewText = TipTapCodec.plainText(body).take(240), createdAt = now, updatedAt = now,
            folderId = local?.folderId, folderName = local?.folderName ?: "未分类", icon = local?.icon,
            parentPageId = local?.parentPageId, sortOrder = (local?.sortOrder ?: 0.0) + 0.5, treeUpdatedAt = now,
            itemType = local?.itemType ?: "note", dirty = true,
        )
        dao.put(copy)
        val index = privacy.snapshot()
        if (encrypted || index.isPrivate(originalId)) {
            val folder = index.folderOf(originalId, local?.folderId) ?: local?.folderId ?: "webdav-private"
            privacy.update { it.copy(noteIds = it.noteIds + copyId, mappings = it.mappings + (copyId to folder)) }
        }
        api.queueNote(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID, copy)
        return copyId
    }

    private fun downloadObjectBytes(client: WebdavClient, hash:String, budget:RemoteTransferLimits.Budget):ByteArray {
        val bytes = client.getBytes(client.objectPath(hash)) ?: error("远端对象 $hash 不存在")
        budget.consume(bytes.size.toLong(), bytes.size.toLong())
        return bytes
    }

    private suspend fun sameRemoteState(type:String,id:String,payload:JsonObject,hash:String?):Boolean {
        return when(type) {
            "page" -> {
                val accepted=dao.apiPage(id)?.let { JsonParser.parseString(it.payloadJson).asJsonObject }
                if(accepted!=null)accepted.string("title")==payload.string("title") && accepted.string("preview")==payload.string("preview")
                else dao.get(id)?.let { it.title == payload.string("title") && it.previewText == payload.string("preview") } == true
            }
            "document" -> {
                val tiptap = api.documentRepresentation(payload)
                val accepted=dao.apiDocument(id)?.let { JsonParser.parseString(it.tiptapJson) }
                accepted==tiptap || dao.get(id)?.let { TipTapCodec.decode(tiptap) == it.body } == true
            }
            "asset" -> dao.getAsset(id)?.let { asset ->
                val remoteHash = payload.optionalString("checksum") ?: payload.optionalString("objectHash") ?: hash
                remoteHash != null && asset.contentHash.equals(remoteHash, ignoreCase = true)
            } == true
            "page_link" -> payload.optionalString("sourcePageId")?.let { source -> dao.pageLinks(source).any { it.id == id } } == true
            "revision" -> payload.optionalString("pageId")?.let { noteId -> dao.remoteRevisions(noteId).any { it.id == id } } == true
            else -> false
        }
    }

    private suspend fun hasLocalState(type:String,id:String,payload:JsonObject):Boolean = when(type) {
        "page", "document" -> dao.get(id) != null
        "asset" -> dao.getAsset(id) != null
        "page_link" -> payload.optionalString("sourcePageId")?.let { dao.pageLinks(it).any { link -> link.id == id } } == true
        "revision" -> payload.optionalString("pageId")?.let { dao.remoteRevisions(it).any { revision -> revision.id == id } } == true
        else -> false
    }

    private suspend fun downloadAsset(client: WebdavClient, id: String, payload: JsonObject, hash: String, budget: RemoteTransferLimits.Budget,encrypted:Boolean=false) {
        val filename = payload.string("filename", "attachment").replace(Regex("[^A-Za-z0-9._\\-\\u4e00-\\u9fff]"), "_")
        val relative = "$attachmentRoot/$id/$filename"
        val target = AttachmentStorageContract.file(context, relative)
        target.parentFile?.mkdirs()
        val temp = AttachmentStorageContract.temporaryFile(target, context)
        try {
            client.downloadObjectToFile(hash, temp, budget)
            if(encrypted) {
                val envelope=JsonParser.parseString(temp.readText()).asJsonObject
                temp.writeBytes(privacyCipher.decrypt("asset-bytes:$id",envelope))
            }
            val contentHash=temp.inputStream().use(WebdavJournalProtocol::sha256)
            payload.optionalString("checksum")?.takeIf { it.isNotBlank() }?.let { expected ->
                require(expected.equals(contentHash, ignoreCase = true)) { "附件 $id 的 SHA-256 校验失败" }
            }
            if (!temp.renameTo(target)) { temp.copyTo(target, true); temp.delete() }
            dao.putAssets(listOf(AssetEntity(
                id, payload.string("pageId"), payload.string("kind", "file"), filename,
                payload.string("mimeType", "application/octet-stream"), relative, target.absolutePath, contentHash, target.length(), false,
                width=payload["width"]?.takeUnless{it.isJsonNull}?.asInt,height=payload["height"]?.takeUnless{it.isJsonNull}?.asInt,
                durationMs=payload["durationMs"]?.takeUnless{it.isJsonNull}?.asLong,caption=payload.optionalString("caption"),
                displayWidth=payload["displayWidth"]?.takeUnless{it.isJsonNull}?.asInt,alignment=payload.optionalString("alignment"),
            )))
        } catch (error: Throwable) {
            temp.delete()
            throw error
        }
    }

    // ---- Push -----------------------------------------------------------------

    private suspend fun rememberPrivatePage(id:String,sectionId:String?) {
        val folderId=sectionId?:"webdav-private"
        if(dao.getFolder(folderId)==null)dao.putFolder(FolderEntity(folderId,"隐私笔记",type="encryptedFolder"))
        privacy.update{it.copy(noteIds=it.noteIds+id,mappings=it.mappings+(id to folderId))}
    }

    private fun privateSeedKey(settings:WebdavSettings)="webdav-private-seeded:${fingerprint(settings)}:${WebdavJournalProtocol.sha256(settings.syncPassword.toByteArray())}"

    private suspend fun queuePrivateSnapshot(settings:WebdavSettings) {
        val seed=privateSeedKey(settings)
        if(prefs.getBoolean(seed,false))return
        val workspace=WebdavJournalProtocol.DEFAULT_WORKSPACE_ID
        val payloads=JsonParser.parseString(prefs.getString("webdavNotebookPayloads","{}")).asJsonObject
        for(folder in dao.allFolders().filter{it.type=="encryptedFolder"}) {
            val parent=payloads[folder.notebookId]?.takeIf{it.isJsonObject}?.asJsonObject
            val privateParent=parent?.get("locked")?.asBoolean==true
            val notebookId=if(privateParent)folder.notebookId else "private-${folder.id}"
            val notebook=if(privateParent)parent!! else JsonObject().apply{
                addProperty("id",notebookId);addProperty("workspaceId",workspace);addProperty("name",folder.name);addProperty("sortOrder",folder.sortOrder)
                addProperty("createdAt",Instant.ofEpochMilli(folder.updatedAt).toString());addProperty("updatedAt",Instant.ofEpochMilli(folder.updatedAt).toString());addProperty("locked",true)
            }
            payloads.add(notebookId,notebook);api.enqueue(workspace,"notebook",notebookId,"upsert",notebook)
            val placed=folder.copy(notebookId=notebookId);dao.putFolder(placed);api.queueFolder(workspace,placed)
        }
        prefs.edit().putString("webdavNotebookPayloads",gson.toJson(payloads)).apply()
        val ids=encryptedNoteIds()
        dao.allNotes().filter{it.id in ids}.forEach{note->
            api.queueNote(workspace,note);dao.assets(note.id).forEach{api.queueAsset(workspace,it)}
        }
        dao.allReadingPositions().filter{it.noteId in ids}.forEach{api.queueReadingPosition(workspace,it)}
        prefs.edit().putBoolean(seed,true).apply()
    }

    /** First publication: mirror the desktop v3→v4 migration by uploading the
     *  full local library as version-0 entries. Encrypted folders stay local. */
    private suspend fun queueInitialSnapshot() {
        val workspace = WebdavJournalProtocol.DEFAULT_WORKSPACE_ID
        val encryptedNotes = encryptedNoteIds()
        dao.allFolders().filter { it.type != "encryptedFolder" }.forEach { api.queueFolder(workspace, it) }
        dao.allTags().forEach { api.queueTag(workspace, it) }
        dao.allNotes().filter { it.id !in encryptedNotes }.forEach { note ->
            api.queueNote(workspace, note)
            dao.assets(note.id).forEach { api.queueAsset(workspace, it) }
        }
        dao.allReadingPositions().filter { it.noteId !in encryptedNotes }.forEach { api.queueReadingPosition(workspace, it) }
    }

    /** Notes inside encrypted folders must never leave this device in plaintext. */
    private suspend fun encryptedNoteIds(): Set<String> {
        val snapshot = privacy.snapshot()
        val ids = snapshot.noteIds
        val mappings = snapshot.mappings
        val encryptedFolderIds = dao.allFolders().filter { it.type == "encryptedFolder" }.map { it.id }.toSet()
        return ids + mappings.filterValues { it in encryptedFolderIds }.keys
    }

    /** Recover bytes without acknowledging the queued edit before its journal commits. */
    private suspend fun resolveAssetFile(
        client: WebdavClient,
        asset: AssetEntity,
        budget: RemoteTransferLimits.Budget,
        onProgress: (String) -> Unit,
    ): File {
        asset.localPath?.let(::File)?.takeIf(File::isFile)?.let { return it }
        // Absolute paths may outlive an app-directory move or be absent on
        // legacy imported metadata. The relative path remains portable.
        val target = AttachmentStorageContract.file(context, asset.relativePath)
        val hash = asset.contentHash.takeIf { it.isNotBlank() }?.let(WebdavJournalProtocol::requireHash)
        if (target.isFile && (hash == null || target.inputStream().use(WebdavJournalProtocol::sha256).equals(hash, true))) {
            dao.putAssets(listOf(asset.copy(localPath = target.absolutePath)))
            return target
        }
        if (hash == null) throw MissingAttachmentException(asset.filename)
        onProgress("正在从云端恢复附件 ${asset.filename}…")
        target.parentFile?.mkdirs()
        val temp = AttachmentStorageContract.temporaryFile(target, context)
        try {
            client.downloadObjectToFile(hash, temp, budget)
            if (!temp.renameTo(target)) { temp.copyTo(target, true); temp.delete() }
            dao.putAssets(listOf(asset.copy(localPath = target.absolutePath, size = target.length())))
            return target
        } catch (error: WebdavObjectNotFoundException) {
            throw MissingAttachmentException(asset.filename)
        } finally {
            temp.delete()
        }
    }

    private fun syncedPrivateKey(settings: WebdavSettings) = "webdav-synced-private:${fingerprint(settings)}"

    private fun loadSyncedPrivateIds(settings: WebdavSettings): MutableSet<String> =
        runCatching { gson.fromJson(prefs.getString(syncedPrivateKey(settings), "[]"), Array<String>::class.java)?.toMutableSet() }
            .getOrNull() ?: mutableSetOf()

    private fun saveSyncedPrivateIds(settings: WebdavSettings, ids: Set<String>) {
        prefs.edit().putString(syncedPrivateKey(settings), gson.toJson(ids.toTypedArray())).commit()
    }

    private fun recordSyncedPrivateEntity(settings: WebdavSettings, type: String, id: String) {
        val current = loadSyncedPrivateIds(settings)
        if (current.add("$type:$id")) saveSyncedPrivateIds(settings, current)
    }

    /** Retract unencrypted local copies when a peer publishes an encrypted replacement we cannot decrypt yet. */
    private suspend fun retractLocalCleartextIfPublic(type: String, id: String, ts: String) {
        val privateNotes = encryptedNoteIds()
        val privateFolders = dao.allFolders().filter { it.type == "encryptedFolder" }.map { it.id }.toSet()
        val at = runCatching { Instant.parse(ts).toEpochMilli() }.getOrNull() ?: System.currentTimeMillis()
        when (type) {
            "page" -> if (id !in privateNotes && dao.getNoteHeader(id) != null) api.applyDelete("page", id, JsonObject(), at)
            "document" -> if (id !in privateNotes) dao.deleteApiDocument(id)
            "asset" -> {
                val asset = dao.getAsset(id)
                if (asset != null && asset.noteId !in privateNotes) api.deleteAssetAndFile(id)
            }
            "task_step" -> {
                val step = dao.getStep(id)
                if (step != null && step.noteId !in privateNotes) dao.deleteStep(id)
            }
            "reading_position" -> {
                val noteId = id.substringBefore(':')
                if (noteId.isNotBlank() && noteId !in privateNotes) dao.deleteReadingPosition(noteId)
            }
            "section" -> if (id !in privateFolders && dao.getFolder(id) != null) dao.deleteFolder(id)
        }
    }

    private suspend fun preparePrivacyRetractions(
        settings: WebdavSettings,
        client: WebdavClient,
        workspace: String,
        encryptedNotes: Set<String>,
        encryptedFolders: Set<String>,
        retractTs: String,
    ): Pair<List<JsonObject>, Map<String, Long>> {
        val syncedPrivate = loadSyncedPrivateIds(settings)
        // Drop markers for anything no longer private locally so re-locking retracts again.
        val activeMarkers = syncedPrivate.filterTo(mutableSetOf()) { marker ->
            when {
                marker.startsWith("page:") -> marker.removePrefix("page:") in encryptedNotes
                marker.startsWith("section:") -> marker.removePrefix("section:") in encryptedFolders
                else -> false
            }
        }
        if (activeMarkers.size != syncedPrivate.size) saveSyncedPrivateIds(settings, activeMarkers)

        val newlyPrivateNotes = encryptedNotes.filter { noteId ->
            "page:$noteId" !in activeMarkers && (
                dao.apiVersion(api.versionKey(workspace, "page", noteId)) != null ||
                    (dao.getNoteHeader(noteId)?.lastSyncedVersion ?: 0L) > 0L
                )
        }
        val newlyPrivateFolders = encryptedFolders.filter { folderId ->
            "section:$folderId" !in activeMarkers &&
                dao.apiVersion(api.versionKey(workspace, "section", folderId)) != null
        }
        if (newlyPrivateNotes.isEmpty() && newlyPrivateFolders.isEmpty()) return emptyList<JsonObject>() to emptyMap()

        if (settings.syncPassword.isNotEmpty()) {
            val payloads = JsonParser.parseString(prefs.getString("webdavNotebookPayloads", "{}")).asJsonObject
            var notebookChanged = false
            val targetFolderIds = (newlyPrivateFolders + newlyPrivateNotes.mapNotNull { privacy.snapshot().mappings[it] ?: dao.getNoteHeader(it)?.folderId })
                .filter { it in encryptedFolders }
                .toSet()
            for (folderId in targetFolderIds) {
                val folder = dao.getFolder(folderId) ?: continue
                val parent = payloads[folder.notebookId]?.takeIf { it.isJsonObject }?.asJsonObject
                val privateParent = parent?.get("locked")?.asBoolean == true
                val notebookId = if (privateParent) folder.notebookId else "private-${folder.id}"
                if (!privateParent) {
                    val notebook = JsonObject().apply {
                        addProperty("id", notebookId)
                        addProperty("workspaceId", workspace)
                        addProperty("name", folder.name)
                        addProperty("sortOrder", folder.sortOrder)
                        addProperty("createdAt", Instant.ofEpochMilli(folder.updatedAt).toString())
                        addProperty("updatedAt", Instant.ofEpochMilli(folder.updatedAt).toString())
                        addProperty("locked", true)
                    }
                    payloads.add(notebookId, notebook)
                    notebookChanged = true
                    api.enqueue(workspace, "notebook", notebookId, "upsert", notebook)
                }
                val placed = if (folder.notebookId == notebookId) folder else folder.copy(notebookId = notebookId).also { dao.putFolder(it) }
                api.queueFolder(workspace, placed)
            }
            if (notebookChanged) prefs.edit().putString("webdavNotebookPayloads", gson.toJson(payloads)).apply()
            for (noteId in newlyPrivateNotes) {
                dao.get(noteId)?.let { note ->
                    api.queueNote(workspace, note)
                    dao.assets(noteId).forEach { api.queueAsset(workspace, it) }
                    dao.readingPosition(noteId)?.let { api.queueReadingPosition(workspace, it) }
                }
            }
        }

        data class RetractionSpec(val type: String, val id: String, val payload: JsonObject)
        val specs = LinkedHashMap<String, RetractionSpec>()
        fun addSpec(type: String, id: String, payload: JsonObject) {
            specs.putIfAbsent("$type:$id", RetractionSpec(type, id, payload))
        }
        val allVersions = dao.apiVersionsWithPrefix("$workspace:")
        for (noteId in newlyPrivateNotes) {
            dao.assets(noteId).forEach { asset ->
                if (dao.apiVersion(api.versionKey(workspace, "asset", asset.id)) != null) {
                    addSpec("asset", asset.id, JsonObject().apply { addProperty("pageId", noteId); addProperty("privacyRetraction", true) })
                }
            }
            dao.steps(noteId).forEach { step ->
                if (dao.apiVersion(api.versionKey(workspace, "task_step", step.id)) != null) {
                    addSpec("task_step", step.id, JsonObject().apply { addProperty("pageId", noteId); addProperty("privacyRetraction", true) })
                }
            }
            dao.pageLinks(noteId).forEach { link ->
                if (dao.apiVersion(api.versionKey(workspace, "page_link", link.id)) != null) {
                    addSpec("page_link", link.id, JsonObject().apply { addProperty("sourcePageId", noteId); addProperty("privacyRetraction", true) })
                }
            }
            dao.remoteRevisionHeaders(noteId).forEach { rev ->
                if (dao.apiVersion(api.versionKey(workspace, "revision", rev.id)) != null) {
                    addSpec("revision", rev.id, JsonObject().apply { addProperty("pageId", noteId); addProperty("privacyRetraction", true) })
                }
            }
            val tagPrefix = "$workspace:page_tag:$noteId:"
            allVersions.filter { it.id.startsWith(tagPrefix) }.forEach { verRow ->
                val compositeId = verRow.id.removePrefix("$workspace:page_tag:")
                val tagId = compositeId.substringAfter(':', "")
                if (tagId.isNotEmpty()) {
                    addSpec("page_tag", compositeId, JsonObject().apply {
                        addProperty("pageId", noteId)
                        addProperty("tagId", tagId)
                        addProperty("privacyRetraction", true)
                    })
                }
            }
            if (dao.apiVersion(api.versionKey(workspace, "reading_position", noteId)) != null) {
                addSpec("reading_position", noteId, JsonObject().apply { addProperty("pageId", noteId); addProperty("privacyRetraction", true) })
            }
            if (dao.apiVersion(api.versionKey(workspace, "document", noteId)) != null) {
                addSpec("document", noteId, JsonObject().apply { addProperty("pageId", noteId); addProperty("privacyRetraction", true) })
            }
            addSpec("page", noteId, JsonObject().apply { addProperty("privacyRetraction", true) })
        }
        for (folderId in newlyPrivateFolders) {
            addSpec("section", folderId, JsonObject().apply { addProperty("privacyRetraction", true) })
        }
        val ownJournalEntries = runCatching {
            val ownId = WebdavJournalProtocol.requireDeviceId(webdavDeviceId(prefs))
            client.getText(client.journalPath(ownId), maxBytes = WebdavJournalProtocol.MAX_LOG_BYTES)
                ?.let(WebdavJournalProtocol::parseJournal)
        }.getOrNull().orEmpty()
        for (entry in ownJournalEntries) {
            if (entry.op != "upsert" || WebdavPrivacyCipher.isEncrypted(entry.payload)) continue
            val ownerPage = api.pageIdFor(entry.type, entry.id, entry.payload)
            if (ownerPage != null && ownerPage in newlyPrivateNotes) {
                val payload = JsonObject().apply {
                    when (entry.type) {
                        "page" -> Unit
                        "page_link" -> addProperty("sourcePageId", ownerPage)
                        "page_tag" -> {
                            addProperty("pageId", ownerPage)
                            val tagId = entry.payload.optionalString("tagId") ?: entry.id.substringAfter(':', "")
                            if (tagId.isNotEmpty()) addProperty("tagId", tagId)
                        }
                        else -> addProperty("pageId", ownerPage)
                    }
                    addProperty("privacyRetraction", true)
                }
                addSpec(entry.type, entry.id, payload)
            }
        }

        val orderedSpecs = specs.values.sortedBy { WebdavProtocolRules.outboxDependencyOrderKey(it.type, "delete") }
        val nextVersions = mutableMapOf<String, Long>()
        val entries = orderedSpecs.map { spec ->
            val currentVer = dao.apiVersion(api.versionKey(workspace, spec.type, spec.id))?.version ?: 0L
            nextVersions["${spec.type}:${spec.id}"] = currentVer + 1
            JsonObject().apply {
                addProperty("ts", retractTs)
                addProperty("op", "delete")
                addProperty("type", spec.type)
                addProperty("id", spec.id)
                addProperty("ver", currentVer)
                add("payload", spec.payload)
            }
        }
        return entries to nextVersions
    }

    private suspend fun push(settings: WebdavSettings, client: WebdavClient, budget: RemoteTransferLimits.Budget, onProgress: (String) -> Unit) {
        val workspace = WebdavJournalProtocol.DEFAULT_WORKSPACE_ID
        val encryptedNotes = encryptedNoteIds()
        val encryptedFolders = dao.allFolders().filter { it.type == "encryptedFolder" }.map { it.id }.toSet()
        val baseNowMs = System.currentTimeMillis()
        val (retractionEntries, retractedNextVersions) = preparePrivacyRetractions(
            settings = settings,
            client = client,
            workspace = workspace,
            encryptedNotes = encryptedNotes,
            encryptedFolders = encryptedFolders,
            retractTs = Instant.ofEpochMilli(baseNowMs - 1).toString(),
        )
        val outgoing = WebdavProtocolRules.sortOutboxForPush(
            dao.apiOutbox(workspace, 200).filter { "${it.entityType}:${it.entityId}" !in conflictKeys },
        )
        if (outgoing.isEmpty() && retractionEntries.isEmpty()) return
        WebdavV5Protocol.enforceWriteGate(client.asV5RemoteStore(), settings.v5Mode)
        val deviceId = WebdavJournalProtocol.requireDeviceId(webdavDeviceId(prefs))
        val notebookPayloads=JsonParser.parseString(prefs.getString("webdavNotebookPayloads","{}")).asJsonObject
        val entries = mutableListOf<JsonObject>()
        // Only acknowledge rows that were actually serialized into the journal.
        // Broken per-item records stay queued for repair without blocking the batch.
        // Private records without a privacy key are removed from the network outbox.
        val published = mutableListOf<Pair<io.github.notebook.android.data.ApiSyncOutboxEntity, Long>>()
        val localOnly = mutableListOf<io.github.notebook.android.data.ApiSyncOutboxEntity>()
        val skipped = mutableListOf<PushSkippedItem>()
        val syncedPrivateMarkers = mutableSetOf<String>()
        for ((index, item) in outgoing.withIndex()) {
            onProgress("正在上传更改 ${index + 1}/${outgoing.size}…")
            var payload = runCatching { JsonParser.parseString(item.payloadJson).asJsonObject }.getOrNull()
            if (payload == null) {
                skipped.add(PushSkippedItem(item.entityType, item.entityId, "待上传记录 JSON 损坏"))
                DiagnosticLogger.log(DiagnosticLevel.WARN, DiagnosticEvent.SYNC_FAILURE, operationId = "push-item-isolated", resourceId = item.entityId)
                continue
            }
            // Assets, steps, page-tag relations and reading positions use ids
            // different from their owning note, so resolve pageId from payload.
            val affectedPage = api.pageIdFor(item.entityType, item.entityId, payload)
            val isPublicRetraction = item.operation == "delete" && payload.boolean("privacyRetraction")
            val privateItem = !isPublicRetraction && (
                affectedPage in encryptedNotes ||
                    (item.entityType == "section" && item.entityId in encryptedFolders) ||
                    (item.entityType == "notebook" && notebookPayloads[item.entityId]?.asJsonObject?.get("locked")?.asBoolean == true)
                )
            if (privateItem && settings.syncPassword.isEmpty()) {
                localOnly.add(item)
                continue
            }
            val expectedVer = maxOf(item.expectedVersion, retractedNextVersions["${item.entityType}:${item.entityId}"] ?: 0L)
            try {
                if (privateItem && item.entityType == "page") payload.addProperty("locked", true)
                val entry = JsonObject()
                entry.addProperty("ts", Instant.ofEpochMilli(maxOf(System.currentTimeMillis(), baseNowMs)).toString())
                entry.addProperty("op", item.operation)
                entry.addProperty("type", item.entityType)
                entry.addProperty("id", item.entityId)
                entry.addProperty("ver", expectedVer)
                when (item.entityType) {
                    "document" -> if (item.operation == "upsert" && !privateItem) {
                        val bytes = gson.toJson(payload).toByteArray(Charsets.UTF_8)
                        if (bytes.size > WebdavJournalProtocol.EXTERNALIZE_BYTES) {
                            val hash = WebdavJournalProtocol.sha256(bytes)
                            client.putObject(hash, bytes)
                            payload = JsonObject().apply { addProperty(WebdavJournalProtocol.PAYLOAD_OBJECT_MARKER, hash) }
                            entry.addProperty("hash", hash)
                        }
                    }
                    "asset" -> if (item.operation == "upsert") {
                        val asset = dao.getAsset(item.entityId) ?: throw MissingAttachmentException(item.entityId)
                        val file = resolveAssetFile(client, asset, budget, onProgress)
                        RemoteTransferLimits.requireUploadSize(file.length())
                        val contentHash = file.inputStream().use(WebdavJournalProtocol::sha256)
                        val hash = if (privateItem) {
                            val bytes = gson.toJson(privacyCipher.encrypt("asset-bytes:${item.entityId}", file.readBytes())).toByteArray(Charsets.UTF_8)
                            RemoteTransferLimits.requireUploadSize(bytes.size.toLong())
                            WebdavJournalProtocol.sha256(bytes).also { client.putObject(it, bytes) }
                        } else contentHash.also { client.putObject(it, file) }
                        payload.addProperty("objectHash", hash)
                        payload.addProperty("checksum", contentHash)
                        payload.addProperty("byteSize", file.length())
                        entry.addProperty("hash", hash)
                    }
                }
                if (privateItem) {
                    payload = privacyCipher.encryptPayload(item.entityType, item.entityId, payload, item.operation, expectedVer)
                    val bytes = gson.toJson(payload).toByteArray(Charsets.UTF_8)
                    if (bytes.size > WebdavJournalProtocol.EXTERNALIZE_BYTES) {
                        val hash = WebdavJournalProtocol.sha256(bytes)
                        client.putObject(hash, bytes)
                        payload = JsonObject().apply { addProperty(WebdavJournalProtocol.PAYLOAD_OBJECT_MARKER, hash) }
                        entry.addProperty("hash", hash)
                    }
                    if (item.entityType == "page" || item.entityType == "section") {
                        syncedPrivateMarkers.add("${item.entityType}:${item.entityId}")
                    }
                }
                entry.add("payload", payload)
                entries.add(entry)
                published.add(item to expectedVer)
            } catch (error: Exception) {
                val reason = classifyOutgoingPushFailure(error) ?: throw error
                skipped.add(PushSkippedItem(item.entityType, item.entityId, reason))
                DiagnosticLogger.log(DiagnosticLevel.WARN, DiagnosticEvent.SYNC_FAILURE, operationId = "push-item-isolated", resourceId = item.entityId, error = error)
            }
        }
        lastPushSkipped = skipped
        for (item in localOnly) {
            dao.deleteApiOutboxById(item.id)
            if (item.entityType == "page") dao.get(item.entityId)?.let { dao.put(it.copy(dirty = false)) }
            if (item.entityType == "asset") dao.getAsset(item.entityId)?.let { dao.putAssets(listOf(it.copy(dirty = false))) }
        }
        val allEntries = retractionEntries + entries
        if (allEntries.isEmpty()) return
        onProgress("正在提交同步记录…")
        val pushed = appendJournal(client, deviceId, allEntries, knownSeqs(settings)[deviceId] ?: 0L, settings.v5Mode)
        headCache.remove(headCacheKey(settings, deviceId))
        for ((key, nextVer) in retractedNextVersions) {
            val type = key.substringBefore(':')
            val id = key.substringAfter(':')
            dao.putApiVersion(ApiSyncVersionEntity(api.versionKey(workspace, type, id), nextVer))
            if (type == "page" || type == "section") syncedPrivateMarkers.add("$type:$id")
        }
        for ((item, expectedVer) in published) {
            dao.deleteApiOutboxById(item.id)
            val version = expectedVer + 1
            dao.putApiVersion(ApiSyncVersionEntity(api.versionKey(workspace, item.entityType, item.entityId), version))
            if (item.entityType == "page") dao.get(item.entityId)?.let { dao.put(it.copy(dirty = false, lastSyncedVersion = version)) }
            if (item.entityType == "asset") dao.getAsset(item.entityId)?.let { dao.putAssets(listOf(it.copy(dirty = false))) }
            if (item.entityType == "reading_position") markReadingPositionSynced(item.payloadJson)
        }
        if (syncedPrivateMarkers.isNotEmpty()) {
            val updated = loadSyncedPrivateIds(settings).apply { addAll(syncedPrivateMarkers) }
            saveSyncedPrivateIds(settings, updated)
        }
        val seqs = knownSeqs(settings)
        seqs[deviceId] = max(seqs[deviceId] ?: 0L, pushed.first + pushed.second - 1)
        saveKnownSeqs(settings, seqs)
    }

    /** WebDAV has no append primitive: fetch the journal, append locally, PUT the whole file. */
    private fun appendJournal(
        client: WebdavClient,
        deviceId: String,
        entries: List<JsonObject>,
        minSeq: Long = 0L,
        v5Mode: WebdavV5RolloutMode = WebdavV5RolloutMode.OFF,
    ): Pair<Long, Int> {
        WebdavV5Protocol.enforceWriteGate(client.asV5RemoteStore(), v5Mode)
        val path = client.journalPath(deviceId)
        // A device is the sole writer of its journal. It may have exceeded the
        // 4 MB steady-state limit before this push gets a chance to compact it,
        // so allow the larger object safety cap while reading our own log.
        val existing = client.getText(path, maxBytes = WebdavJournalProtocol.MAX_LOG_BYTES)
            ?.let { WebdavJournalProtocol.parseJournal(it) } ?: emptyList()
        // Keep the sequence numbers monotonic across compaction: other devices
        // filter by per-device cursors, so seq values must never shrink.
        // A deleted remote journal must not restart at 1: readers keep their
        // old cursor for this device and would silently skip the new rows.
        val firstSeq = maxOf(existing.maxOfOrNull { it.seq } ?: 0L, minSeq) + 1
        val lines = entries.mapIndexed { index, entry ->
            entry.deepCopy().apply { addProperty("seq", firstSeq + index) }
        }
        val appended = existing + lines.map { it.toJournalEntry() }
        // Compact every write (shared rule: journal-compact.json).
        val compacted = WebdavProtocolRules.compact(appended)
        val retained = compacted.entries
        if (retained.size > WebdavJournalProtocol.MAX_ENTRIES) error("设备日志条目数超过 10 万，请先压缩日志")
        val body = retained.joinToString("\n") { gson.toJson(it) } + "\n"
        if (utf8Size(body) > WebdavJournalProtocol.MAX_LOG_BYTES) error("设备日志压缩后超过 100 MB 上限")
        client.putText(path, body)
        // The head is the commit marker: readers trust it only after the journal
        // exists with the exact advertised bytes and checksum.
        val bodyBytes = body.toByteArray(Charsets.UTF_8)
        val head = JsonObject().apply {
            addProperty("version", 1)
            addProperty("deviceId", deviceId)
            addProperty("lastSeq", retained.maxOfOrNull { it.seq } ?: 0L)
            addProperty("journalBytes", bodyBytes.size)
            addProperty("journalSha256", WebdavJournalProtocol.sha256(bodyBytes))
            addProperty("updatedAt", Instant.now().toString())
            addProperty("stateEntries", compacted.stateEntries)
            addProperty("historyEntries", compacted.historyEntries)
        }
        client.putText(client.journalHeadPath(deviceId), gson.toJson(head))
        if (v5Mode == WebdavV5RolloutMode.DUAL_WRITE && lines.isNotEmpty()) {
            WebdavV5Protocol.publishDualWriteSegment(client.asV5RemoteStore(), deviceId, lines)
        }
        return firstSeq to entries.size
    }

    private fun utf8Size(text: String) = text.toByteArray(Charsets.UTF_8).size

    private suspend fun markReadingPositionSynced(payloadJson: String) {
        val payload = runCatching { JsonParser.parseString(payloadJson).asJsonObject }.getOrNull() ?: return
        val noteId = payload.optionalString("pageId") ?: return
        val updatedAt = payload.optionalMillis("updatedAt") ?: return
        dao.markReadingPositionSynced(noteId, updatedAt)
    }

    private fun JsonObject.toJournalEntry() = WebdavJournalEntry(
        seq = get("seq").asLong,
        ts = get("ts").asString,
        op = get("op").asString,
        type = get("type").asString,
        id = get("id").asString,
        ver = get("ver").asLong,
        hash = get("hash")?.takeUnless { it.isJsonNull }?.asString,
        payload = getAsJsonObject("payload"),
    )

    // ---- Per-repository read cursors -------------------------------------------

    private fun knownSeqsKey(settings: WebdavSettings) = "webdav-seqs:${fingerprint(settings)}"
    /** Room mirror of the cursors: survives a process kill that loses an async prefs write. */
    private fun seqRowPrefix(settings: WebdavSettings) = "webdav-seq:${WebdavJournalProtocol.sha256(fingerprint(settings).toByteArray()).take(24)}:"

    private suspend fun knownSeqs(settings: WebdavSettings): MutableMap<String, Long> {
        val stored = runCatching { JsonParser.parseString(prefs.getString(knownSeqsKey(settings), "{}")).asJsonObject }.getOrDefault(JsonObject())
        val fromPrefs = stored.entrySet().mapNotNull { (device, seq) ->
            if (seq.isJsonPrimitive && seq.asJsonPrimitive.isNumber && seq.asLong > 0) device to seq.asLong else null
        }.toMap()
        val prefix = seqRowPrefix(settings)
        val rows = runCatching { dao.apiCursorsWithPrefix(prefix) }.getOrDefault(emptyList())
            .associate { it.workspaceId.removePrefix(prefix) to it.cursor }
        if (rows.isEmpty()) return fromPrefs.toMutableMap()
        val merged = fromPrefs.toMutableMap()
        // Room rows are written synchronously with every save; an explicit 0
        // there records a detected remote reset.
        rows.forEach { (device, seq) -> merged[device] = if (seq == 0L) 0L else maxOf(merged[device] ?: 0L, seq) }
        return merged.filterValues { it > 0 }.toMutableMap()
    }

    private suspend fun saveKnownSeqs(settings: WebdavSettings, seqs: Map<String, Long>) {
        val json = JsonObject()
        seqs.forEach { (device, seq) -> if (seq > 0) json.addProperty(device, seq) }
        prefs.edit().putString(knownSeqsKey(settings), json.toString()).commit()
        val prefix = seqRowPrefix(settings)
        seqs.forEach { (device, seq) -> dao.putApiCursor(io.github.notebook.android.data.ApiSyncCursorEntity(prefix + device, maxOf(0L, seq))) }
    }
}

/** How long a record may wait for its note to arrive before it is skipped. */
private const val ORPHAN_GRACE_MS = 48L * 60 * 60 * 1000
private const val AUTOMATIC_RETRY_ATTEMPTS = 5
private val retriedThisLaunch = java.util.Collections.synchronizedSet(mutableSetOf<String>())
private val SUPPORTED_TYPES = setOf("notebook", "section", "page", "document", "tag", "task_step", "asset", "page_link", "reading_position", "revision", "page_tag")

private fun JsonObject.string(key: String, default: String = "") = get(key)?.takeUnless { it.isJsonNull }?.asString ?: default
private fun JsonObject.optionalString(key: String) = get(key)?.takeUnless { it.isJsonNull }?.asString
private fun JsonObject.integer(key: String, default: Int = 0) = get(key)?.takeUnless { it.isJsonNull }?.asInt ?: default
private fun JsonObject.double(key: String, default: Double = 0.0) = get(key)?.takeUnless { it.isJsonNull }?.asDouble ?: default
private fun JsonObject.boolean(key: String, default: Boolean = false) = get(key)?.takeUnless { it.isJsonNull }?.asBoolean ?: default
private fun JsonObject.millis(key: String) = optionalMillis(key) ?: System.currentTimeMillis()
private fun JsonObject.optionalMillis(key: String) = optionalString(key)?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() }
