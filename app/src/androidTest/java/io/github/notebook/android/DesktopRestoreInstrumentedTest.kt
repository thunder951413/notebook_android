package io.github.notebook.android

import android.content.Context
import android.util.Base64
import androidx.test.platform.app.InstrumentationRegistry
import io.github.notebook.android.data.NoteEntity
import io.github.notebook.android.sync.ParsedQrConfig
import io.github.notebook.android.sync.parseNotebookQrConfig
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID

/** Runs only against the isolated loopback WebDAV fixture with a desktop-generated test code. */
class DesktopRestoreInstrumentedTest {
    @Test
    fun verifyAndSwitchWithoutUploadingOldPhoneData() = runBlocking {
        val payload = InstrumentationRegistry.getArguments().getString("desktopFixtureCode").orEmpty()
        assumeTrue("No desktop fixture", payload.isNotEmpty())
        val code = parseNotebookQrConfig(String(Base64.decode(payload, Base64.URL_SAFE))) as ParsedQrConfig.Restore
        require(code.settings.baseUrl.trimEnd('/') == "http://127.0.0.1:25947/dav" && BuildConfig.DEBUG)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val id = UUID.randomUUID().toString()
        val name = "test-library-$id"
        val registry = context.getSharedPreferences(name, Context.MODE_PRIVATE)
        check(registry.edit().putString("active", id).putString("primary", id).commit())
        val libraries = LibraryStore(context, name)
        val before = libraries.current.value
        val phone = "phone-only"
        before.database.dao().put(NoteEntity(phone, title = "手机未上传", body = "保留这一段", dirty = true))
        before.repository.saveWebdavSettings(code.settings)
        assertTrue(before.repository.hasRemoteConfiguration())
        before.repository.pauseForRestore(true)
        assertFalse(before.repository.hasRemoteConfiguration())
        assertTrue(runCatching { before.repository.sync() }.isFailure)
        val interrupted = LibraryStore(context, name).current.value
        assertTrue(interrupted.repository.restorePaused.value)
        assertFalse(interrupted.repository.hasRemoteConfiguration())
        interrupted.database.close()
        before.repository.pauseForRestore(false)
        assertTrue(before.repository.hasRemoteConfiguration())
        before.repository.pauseForRestore(true)
        val cancelled = runCatching {
            libraries.restore(code) { throw kotlinx.coroutines.CancellationException("模拟取消下载") }
        }.exceptionOrNull()
        assertTrue(cancelled is kotlinx.coroutines.CancellationException)
        assertSame(before, libraries.current.value)
        assertTrue(libraries.archives().isEmpty())
        val badCode = code.copy(expected = code.expected.copy(digest = "0".repeat(64)))
        val mismatch = runCatching { libraries.restore(badCode) {} }.exceptionOrNull()
        assertTrue(mismatch.toString(), mismatch?.message?.contains("与电脑不一致") == true)
        assertSame(before, libraries.current.value)
        assertTrue(libraries.archives().isEmpty())
        assertEquals("保留这一段", before.database.dao().get(phone)?.body)
        assertFalse(before.repository.hasRemoteConfiguration())
        libraries.restore(code) {}
        val restored = libraries.current.value
        assertNotEquals(before.id, restored.id)
        assertEquals(3, restored.database.dao().allNoteIds().size)
        val page = "20000000-0000-4000-8000-000000000003"
        assertEquals("# 读书会 📚\n\n周六一起读第三章。\n", restored.database.dao().get(page)?.body)
        assertNull(restored.database.dao().get(phone))
        val asset = restored.database.dao().assets(page).single()
        assertEquals("offline-attachment-v1", File(requireNotNull(asset.localPath)).readText())
        assertTrue(restored.repository.hasRemoteConfiguration())
        assertEquals(0, restored.repository.pendingUploadCount())
        assertTrue(before.repository.isOfflineArchive())
        assertTrue(runCatching { before.repository.sync() }.isFailure)
        libraries.select(id)
        assertTrue(libraries.current.value.repository.isOfflineArchive())
        assertEquals("手机未上传", libraries.current.value.database.dao().get(phone)?.title)
        libraries.select(libraries.primary)
        assertTrue(libraries.current.value.repository.hasRemoteConfiguration())
        val reopened = LibraryStore(context, name)
        assertEquals(restored.id, reopened.current.value.id)
        assertEquals(3, reopened.current.value.database.dao().allNoteIds().size)
        assertEquals(code.settings, reopened.current.value.repository.webdavSettings())
        reopened.current.value.database.close()
        for (library in listOf(before, restored)) {
            library.database.close()
            context.deleteDatabase("notebook-${library.id}.db")
            context.deleteSharedPreferences("ssh-${library.id}")
            File(context.filesDir,"attachments/desktop/${library.id}").deleteRecursively()
        }
        context.deleteSharedPreferences(name)
        Unit
    }
}
