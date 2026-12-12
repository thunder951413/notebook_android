package io.github.notebook.android.sync

import com.google.gson.JsonObject
import io.github.notebook.android.data.NotebookDao
import java.io.File
import java.security.MessageDigest

/** Same field order as renderer/src/sync/desktopRestore.ts. No note text in the QR. */
data class DesktopInventory(val pages: Int, val tasks: Int, val assets: Int, val digest: String)

internal fun parseDesktopRestore(root: JsonObject, now: Long): ParsedQrConfig.Restore {
    require(root["version"]?.asInt == 1)
    val issued = root["issuedAt"].asLong
    require(issued in (now - 30 * 60_000)..(now + 120_000)) { "重同步码已过期或设备时间不一致，请在电脑上重新生成" }
    val data = root.getAsJsonObject("inventory")
    fun count(name: String) = data[name].asString.toInt().also { require(it >= 0) }
    val expected = DesktopInventory(count("pages"), count("tasks"), count("assets"), data["digest"].asString)
    require(expected.pages > 0 || expected.tasks > 0)
    require(expected.digest.matches(Regex("[0-9a-f]{64}")))
    require(!root.has("v5Mode")) { "仅支持稳定版 v4.1" }
    val settings = parseWebdavQrConfig(root.deepCopy().apply { addProperty("type", "notebook-webdav") }.toString())
    return ParsedQrConfig.Restore(settings, expected, issued)
}

private fun hash(value: String): String {
    val bytes = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
    val hex = "0123456789abcdef"
    return buildString(64) {
        for (b in bytes) {
            append(hex[(b.toInt() ushr 4) and 15])
            append(hex[b.toInt() and 15])
        }
    }
}

internal suspend fun readDesktopInventory(dao: NotebookDao, privacy: PrivateNoteIndex): DesktopInventory {
    val rows = mutableListOf<String>()
    fun row(vararg fields: String) { rows.add(hash(fields.joinToString("") { hash(it) })) }
    fun bit(value: Boolean) = if (value) "1" else "0"
    var pages = 0
    var tasks = 0
    var assets = 0
    val privateNotes = privacy.snapshot()
    // Read large Markdown bodies one at a time, including recoverable trash.
    for (id in dao.allNoteIds()) {
        val note = requireNotNull(dao.get(id))
        check(!note.conflict) { "下载内容仍有冲突，请先在电脑上解决" }
        if (note.deletedAt == null) {
            if (note.itemType == "todo") tasks++ else pages++
        }
        row("page", id, note.title, if (note.itemType == "todo") "task" else "note",
            note.folderId.orEmpty(), note.parentPageId.orEmpty(), bit(note.deletedAt != null),
            bit(note.completedAt != null), bit(privateNotes.isPrivate(id)), note.body)
        for (step in dao.steps(id)) row("step", step.id, id, step.text, bit(step.checked))
        for (tag in note.tagIds.split(',').filter(String::isNotBlank)) row("tag", id, tag)
        for (asset in dao.assets(id)) {
            val file = File(requireNotNull(asset.localPath))
            check(file.isFile && file.length() == asset.size) { "附件不完整，请在电脑上重新同步" }
            // downloadAsset computed the plaintext checksum after verifying the remote object.
            row("asset", asset.id, id, asset.contentHash)
            assets++
        }
    }
    return DesktopInventory(pages, tasks, assets, hash(rows.sorted().joinToString("")))
}
