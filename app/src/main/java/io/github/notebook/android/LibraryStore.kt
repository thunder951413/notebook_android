package io.github.notebook.android

import android.content.Context
import io.github.notebook.android.data.NotebookDatabase
import io.github.notebook.android.reminder.Reminders
import io.github.notebook.android.sync.ParsedQrConfig
import io.github.notebook.android.sync.SyncRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** One durable pointer switches the database, attachment namespace and encrypted sync state together. */
internal class LibraryStore(
    private val context: Context,
    private val registryName: String = "library-locations",
) {
    data class Library(val id: String, val database: NotebookDatabase, val repository: SyncRepository)
    private val registry = context.getSharedPreferences(registryName, Context.MODE_PRIVATE)
    private val switching = Mutex()
    private val opened = mutableMapOf<String, Library>()
    private fun dbName(id: String) = if (id.isEmpty()) "notebook.db" else "notebook-$id.db"
    private fun online(id: String) = registry.getString("active", "") == id && registry.getString("primary", "") == id
    private fun open(id: String): Library {
        require(id.isEmpty() || UUID.fromString(id).toString() == id)
        val db = NotebookDatabase.create(context, dbName(id))
        return try {
            Library(id, db, SyncRepository(context, db.dao(), libraryId = id, onlineLibrary = { online(id) }))
        } catch (error: Throwable) {
            db.close()
            throw error
        }
    }

    val current = MutableStateFlow(open(registry.getString("active", "").orEmpty()).also { opened[it.id] = it })
    val primary get() = registry.getString("primary", "").orEmpty()
    fun archives(): List<String> = registry.getStringSet("archives", emptySet()).orEmpty()
        .sortedByDescending { registry.getLong("saved-$it", 0) }
    fun savedAt(id: String) = registry.getLong("saved-$id", 0)

    suspend fun restore(code: ParsedQrConfig.Restore, progress: (String) -> Unit) = withContext(Dispatchers.IO) {
        switching.withLock {
            val previous = current.value
            check(online(previous.id)) { "请先返回当前笔记库" }
            previous.repository.withLibraryPaused {
                check(code.issuedAt in (System.currentTimeMillis() - 1_800_000)..(System.currentTimeMillis() + 120_000)) {
                    "重同步码已过期，请在电脑重新生成"
                }
                val id = UUID.randomUUID().toString()
                val candidate = open(id)
                try {
                    candidate.repository.prepareFromDesktop(code, progress)
                    currentCoroutineContext().ensureActive()
                    activate(candidate, previous)
                } finally {
                    // The old database and its files are never touched, even on cancellation.
                    if (current.value !== candidate) {
                        candidate.database.close()
                        context.deleteDatabase(dbName(id))
                        context.deleteSharedPreferences("ssh-$id")
                        File(context.filesDir, "attachments/desktop/$id").deleteRecursively()
                    }
                }
            }
        }
    }

    /** Old libraries are local-only. Returning to the primary library resumes its own sync state. */
    suspend fun select(id: String) = withContext(Dispatchers.IO) {
        switching.withLock {
            require(id == primary || id in archives())
            val from = current.value
            if (id == from.id) return@withLock
            from.repository.withLibraryPaused {
                check(context.getDatabasePath(dbName(id)).isFile) { "找不到原笔记库文件" }
                val next = opened[id] ?: open(id)
                next.database.dao().allNoteIds() // Fail before changing the pointer on an unreadable database.
                currentCoroutineContext().ensureActive()
                activate(next)
            }
        }
    }

    private suspend fun activate(next: Library, previous: Library? = null) = withContext(NonCancellable) {
        val edit = registry.edit().putString("active", next.id)
        if (previous != null) {
            edit.putString("primary", next.id).putStringSet("archives", archives().toSet() + previous.id)
                .putLong("saved-${previous.id}", System.currentTimeMillis())
        }
        if (!edit.commit()) {
            // SharedPreferences updates its in-memory map even if writing to disk failed.
            val oldId = current.value.id
            val rollback = registry.edit().putString("active", oldId)
            if (previous != null) {
                rollback.putString("primary", oldId).putStringSet("archives", archives().toSet() - oldId)
                    .remove("saved-$oldId")
            }
            check(rollback.commit()) { "存储空间不足，未能确认笔记库位置。请释放空间后重新打开应用" }
            error("无法保存笔记库位置，请检查剩余空间")
        }
        opened[next.id] = next
        current.value = next
        next.repository.rebuildReferenceIndexAsync()
        runCatching { Reminders.reconcile(context, next.database.dao().reminders()) }
        Unit
    }
}
