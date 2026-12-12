package io.github.notebook.android.sync

import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.github.notebook.android.data.ApiSyncOutboxEntity
import io.github.notebook.android.data.AssetEntity
import io.github.notebook.android.data.FolderEntity
import io.github.notebook.android.data.NoteEntity
import io.github.notebook.android.data.NotebookDatabase
import io.github.notebook.android.data.ReadingPositionEntity
import io.github.notebook.android.data.TagEntity
import io.github.notebook.android.data.TodoStepEntity
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID

/** In-memory WebDAV endpoint for the transport and engine tests. */
private class FakeWebdavServer(private val server: MockWebServer) {
    val files = mutableMapOf<String, ByteArray>()
    private val dirs = mutableSetOf<String>()
    val journalPuts = mutableListOf<String>()
    val objectPuts = mutableListOf<String>()
    val gets = mutableListOf<String>()
    val heads = mutableListOf<String>()
    var headAllowed: Boolean = true
    var emitEtags: Boolean = false

    init {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val raw = request.path.orEmpty().substringBefore('?')
                val path = raw.removePrefix("/dav/")
                when (request.method) {
                    "MKCOL" -> {
                        if (dirs.contains(path) || files.containsKey(path) || dirs.any { it.startsWith("$path/") } || files.keys.any { it.startsWith("$path/") }) {
                            return MockResponse().setResponseCode(405)
                        }
                        dirs.add(path)
                        return MockResponse().setResponseCode(201)
                    }
                    "PUT" -> {
                        if (path.endsWith(".jsonl") && path.contains("/journal/")) journalPuts.add(path)
                        if (path.contains("/objects/")) objectPuts.add(path)
                        files[path] = request.body.readByteArray()
                        return MockResponse().setResponseCode(201)
                    }
                    "DELETE" -> return MockResponse().setResponseCode(if (files.remove(path) != null) 204 else 404)
                    "HEAD" -> {
                        heads.add(path)
                        if (!headAllowed) return MockResponse().setResponseCode(405)
                        val data = files[path] ?: return MockResponse().setResponseCode(404)
                        return MockResponse()
                            .setResponseCode(200)
                            .setHeader("Content-Length", data.size.toString())
                    }
                    "GET" -> {
                        gets.add(path)
                        val data = files[path] ?: return MockResponse().setResponseCode(404)
                        val response = MockResponse().setResponseCode(200).setBody(okio.Buffer().apply { write(data) })
                        if (emitEtags) response.setHeader("ETag", "\"${WebdavJournalProtocol.sha256(data).take(16)}\"")
                        return response
                    }
                    "PROPFIND" -> {
                        val depth = request.headers["Depth"] ?: "1"
                        val exists = dirs.contains(path) || files.containsKey(path) || dirs.any { it.startsWith("$path/") }
                        if (!exists) return MockResponse().setResponseCode(404)
                        val children = mutableListOf<String>()
                        if (depth == "0") {
                            if (dirs.contains(path) || files.containsKey(path)) children.add(path)
                        } else {
                            dirs.filter { it != path && it.startsWith("$path/") && !it.removePrefix("$path/").contains('/') }
                                .forEach { children.add("$it/") }
                            files.keys.filter { it != path && it.startsWith("$path/") && !it.removePrefix("$path/").contains('/') }
                                .forEach { children.add(it) }
                        }
                        val responses = children.joinToString("\n") { href ->
                            val isDir = dirs.contains(href.trimEnd('/'))
                            val fileBytes = if (isDir) null else files[href]
                            val sizeProp = if (fileBytes != null) "<d:getcontentlength>${fileBytes.size}</d:getcontentlength>" else ""
                            val etagProp = if (emitEtags && fileBytes != null) "<d:getetag>\"${WebdavJournalProtocol.sha256(fileBytes).take(16)}\"</d:getetag>" else ""
                            "  <d:response><d:href>$href</d:href><d:propstat><d:prop>${if (isDir) "<d:resourcetype><d:collection/></d:resourcetype>" else "<d:resourcetype/>"}<d:displayname>${href.substringAfterLast('/')}</d:displayname>$sizeProp$etagProp</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat></d:response>"
                        }
                        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<d:multistatus xmlns:d=\"DAV:\">\n$responses\n</d:multistatus>"
                        return MockResponse().setResponseCode(207).setHeader("Content-Type", "application/xml").setBody(body)
                    }
                    "OPTIONS" -> return MockResponse().setResponseCode(200).setHeader("DAV", "1")
                    else -> return MockResponse().setResponseCode(405)
                }
            }
        }
    }

    fun journalText(deviceId: String): String? {
        val bytes = files["notebook_backup/journal/$deviceId.jsonl"] ?: return null
        return String(bytes, StandardCharsets.UTF_8)
    }
    fun putJournal(deviceId: String, lines: List<String>) {
        files["notebook_backup/journal/$deviceId.jsonl"] = (lines.joinToString("\n") + "\n").toByteArray(StandardCharsets.UTF_8)
        dirs.add("notebook_backup/journal")
    }
    fun putHead(deviceId: String, journalBytes: Int, journalSha256: String, lastSeq: Long) {
        val head = """{"version":1,"deviceId":"$deviceId","lastSeq":$lastSeq,"journalBytes":$journalBytes,"journalSha256":"$journalSha256","updatedAt":"2026-08-04T00:00:00Z","stateEntries":1,"historyEntries":0}"""
        files["notebook_backup/journal/$deviceId.head.json"] = head.toByteArray(StandardCharsets.UTF_8)
        dirs.add("notebook_backup/journal")
    }
    fun putObject(hash: String, data: ByteArray) {
        files["notebook_backup/objects/${hash.take(2)}/$hash"] = data
        dirs.add("notebook_backup/objects/${hash.take(2)}")
    }
}

@RunWith(RobolectricTestRunner::class)
class WebdavSyncTest {
    private lateinit var database: NotebookDatabase
    private lateinit var server: MockWebServer
    private lateinit var webdav: FakeWebdavServer
    private lateinit var prefs: android.content.SharedPreferences
    private lateinit var client: WebdavSyncClient
    private lateinit var api: ApiSyncClient
    private val deviceId = "00000000-0000-4000-8000-000000000001"
    private val noteId = "20000000-0000-4000-8000-000000000001"

    @Before
    fun setUp() {
        database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), NotebookDatabase::class.java).allowMainThreadQueries().build()
        server = MockWebServer().apply { start() }
        webdav = FakeWebdavServer(server)
        prefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences("webdav-test-${UUID.randomUUID()}", android.content.Context.MODE_PRIVATE)
        prefs.edit().putString("device", deviceId).apply()
        api = ApiSyncClient(ApplicationProvider.getApplicationContext(), database.dao(), allowInsecureHttp = true)
        client = WebdavSyncClient(ApplicationProvider.getApplicationContext(), database.dao(), prefs, api, allowInsecureHttp = true)
    }

    @After
    fun tearDown() {
        database.close()
        server.shutdown()
    }

    private fun settings() = WebdavSettings(
        baseUrl = "http://127.0.0.1:${server.port}/dav/",
        username = "user",
        appPassword = "app-password",
        remotePath = "notebook_backup",
    )

    private fun desktopFixture(): JsonObject = requireNotNull(
        javaClass.getResourceAsStream("/sync-contract/desktop-restore.json")
    ).bufferedReader().use { JsonParser.parseReader(it).asJsonObject }

    @Test
    fun restoreRequiresFreshDedicatedCodeAndStableProtocol() {
        val inventory = desktopFixture()["inventory"]
        val now = 2_000_000_000_000L
        val qr = JsonParser.parseString(
            """{"type":"notebook-desktop-restore","version":1,"baseUrl":"https://example.invalid","username":"user","appPassword":"test","remotePath":"test"}"""
        ).asJsonObject.apply {
            add("inventory", inventory)
            addProperty("issuedAt", now)
        }
        assertEquals(1, parseDesktopRestore(qr, now).expected.tasks)
        assertTrue(runCatching { parseWebdavQrConfig(qr.toString()) }.isFailure)
        assertTrue(runCatching { parseDesktopRestore(qr, now + 1_800_001) }.isFailure)
        assertTrue(runCatching { parseDesktopRestore(qr, now - 120_001) }.isFailure)
        qr.addProperty("v5Mode", "dual-write")
        assertTrue(runCatching { parseDesktopRestore(qr, now) }.isFailure)
    }

    @Test
    fun restoreReadsWithoutPublishingAndNormalSyncDoesNotEchoDesktop() = runBlocking {
        val fixture = desktopFixture()
        val bundle = fixture.getAsJsonObject("bundle")
        val expected = com.google.gson.Gson().fromJson(fixture["inventory"], DesktopInventory::class.java)
        val bytes = fixture["attachment"].asString.toByteArray()
        val hash = WebdavJournalProtocol.sha256(bytes)
        val peer = "10000000-0000-4000-8000-000000000111"
        val lines = mutableListOf<String>()
        for ((collection, type) in listOf(
            "notebooks" to "notebook", "sections" to "section", "pages" to "page", "documents" to "document",
            "tags" to "tag", "pageTags" to "page_tag", "taskSteps" to "task_step", "assets" to "asset",
        )) {
            for (item in bundle.getAsJsonArray(collection)) {
                val payload = item.asJsonObject
                val id = when (type) {
                    "document" -> payload["pageId"].asString
                    "page_tag" -> payload["pageId"].asString + ":" + payload["tagId"].asString
                    else -> payload["id"].asString
                }
                if (type == "asset") payload.addProperty("objectHash", hash)
                lines.add(remoteEntry(lines.size + 1L, type, id, payload))
            }
        }
        webdav.putJournal(peer, lines)
        webdav.putObject(hash, bytes)
        client.downloadDesktop(settings(), expected) {}
        assertTrue(server.requestCount > 0)
        repeat(server.requestCount) { assertTrue(server.takeRequest().method in setOf("GET", "PROPFIND")) }
        assertEquals(3, database.dao().allNoteIds().size)
        prefs.edit().putBoolean("desktopManaged", true).commit()
        client.sync(settings())
        assertNull(webdav.journalText(deviceId))
        assertEquals(0, client.lastRepublished)
        webdav.files.clear()
        val failure = runCatching { client.sync(settings()) }.exceptionOrNull()
        assertTrue(failure.toString(), failure?.message?.contains("停止自动上传") == true)
        assertNull(webdav.journalText(deviceId))
    }

    @Test
    fun restoreRefusesAnEmptyRemoteWithoutCreatingDirectories() = runBlocking {
        val expected = com.google.gson.Gson().fromJson(desktopFixture()["inventory"], DesktopInventory::class.java)
        assertTrue(runCatching { client.downloadDesktop(settings(), expected) {} }.isFailure)
        assertTrue(database.dao().allNoteIds().isEmpty())
        assertTrue(server.requestCount > 0)
        repeat(server.requestCount) { assertTrue(server.takeRequest().method in setOf("GET", "PROPFIND")) }
    }

    @Test
    fun connectionTestChecksMissingDirectoryWithoutCreatingIt() = runBlocking {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method != "PROPFIND") return MockResponse().setResponseCode(405)
                if (request.path != "/dav/") return MockResponse().setResponseCode(404)
                return MockResponse().setResponseCode(207).setBody(
                    """<d:multistatus xmlns:d="DAV:"><d:response><d:href>/dav/</d:href></d:response></d:multistatus>"""
                )
            }
        }

        val result = client.test(settings())

        assertTrue(result.ok)
        assertFalse(result.remotePathExists)
        assertEquals(2, server.requestCount)
        assertEquals("PROPFIND", server.takeRequest().method)
        assertEquals("PROPFIND", server.takeRequest().method)
    }

    private fun note(title: String = "本地笔记", body: String = "# 标题\n- [x] 完成") = NoteEntity(
        id = noteId, title = title, body = body, previewText = body.take(30),
        createdAt = System.currentTimeMillis(), updatedAt = System.currentTimeMillis(),
        folderId = null, folderName = "未分类", version = 0, dirty = true,
    )

    private fun remoteEntry(seq:Long,type:String,id:String,payload:JsonObject,op:String="upsert",version:Long=0) = JsonObject().apply {
        addProperty("seq",seq);addProperty("ts","2026-08-04T00:00:00Z");addProperty("op",op)
        addProperty("type",type);addProperty("id",id);addProperty("ver",version);add("payload",payload)
    }.toString()

    private fun remotePage() = JsonObject().apply {
        addProperty("id",noteId);addProperty("title","Restored page");addProperty("kind","document")
        addProperty("createdAt","2026-08-04T00:00:00Z");addProperty("updatedAt","2026-08-04T00:00:00Z")
    }

    @Test fun `permanent deletion consumes conflicted remote edits and publishes deletes without resurrection`() = runBlocking {
        database.dao().put(note())
        client.sync(settings())
        val peer = "30000000-0000-4000-8000-000000000002"
        val document = JsonObject().apply {
            addProperty("pageId", noteId); addProperty("markdown", "服务器冲突正文")
            add("tiptapJson", TipTapCodec.encode("服务器冲突正文")); addProperty("updatedAt", "2026-08-04T00:00:00Z")
        }
        webdav.putJournal(peer, listOf(
            remoteEntry(1, "page", noteId, remotePage().apply { addProperty("title", "服务器冲突标题") }, version = 1),
            remoteEntry(2, "document", noteId, document, version = 1),
            remoteEntry(3, "tag", "after-deletion", JsonObject().apply { addProperty("id", "after-deletion"); addProperty("name", "后续记录") }),
        ))
        val edited = database.dao().get(noteId)!!.copy(title = "本机冲突标题", dirty = true)
        database.dao().put(edited); api.queueNote(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID, edited)
        client.sync(settings())
        // The concurrent edit no longer blocks: local metadata wins, the other
        // body is preserved as a separate conflict copy, later records apply.
        assertFalse(database.dao().get(noteId)!!.conflict)
        assertEquals("本机冲突标题", database.dao().get(noteId)!!.title)
        val copy = database.dao().allNotes().single { it.title.contains("冲突副本") }
        assertEquals("服务器冲突正文", copy.body)
        assertEquals(2, client.lastResolved.size)
        database.dao().putTombstone(io.github.notebook.android.data.TombstoneEntity("note|$noteId", noteId, "note", System.currentTimeMillis(), deviceId))
        api.queueDelete(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID, "document", noteId)
        api.queueDelete(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID, "page", noteId)
        database.dao().deleteApiDocument(noteId); database.dao().deleteApiPage(noteId)
        database.dao().deleteNotePermanently(noteId)
        client.sync(settings())
        client.sync(settings())
        assertNull("远端冲突版本不能复活已彻底删除的笔记", database.dao().get(noteId))
        assertNotNull("已解决的删除不能继续阻挡后面的日志", database.dao().getTag("after-deletion"))
        assertTrue(database.dao().apiOutbox(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID).isEmpty())
        val deletes = webdav.journalText(deviceId)!!.lineSequence().filter(String::isNotBlank).map { JsonParser.parseString(it).asJsonObject }.filter { it["op"].asString == "delete" }.toList()
        assertEquals(setOf("page", "document"), deletes.map { it["type"].asString }.toSet())
        assertTrue(deletes.all { it["ver"].asLong >= 2L })
        val fresh = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), NotebookDatabase::class.java).allowMainThreadQueries().build()
        try {
            val freshPrefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(UUID.randomUUID().toString(), 0)
            val freshClient = WebdavSyncClient(ApplicationProvider.getApplicationContext(), fresh.dao(), freshPrefs, ApiSyncClient(ApplicationProvider.getApplicationContext(), fresh.dao(), allowInsecureHttp = true), allowInsecureHttp = true)
            freshClient.sync(settings())
            assertNull("新设备只应恢复删除结果", fresh.dao().get(noteId))
        } finally { fresh.close() }
    }

    @Test fun `deleted remote journal is republished above the old sequence and stale readers re-read it`() = runBlocking {
        database.dao().put(note(title = "需要保住的笔记"))
        client.sync(settings())
        val before = webdav.journalText(deviceId)!!.lineSequence().filter(String::isNotBlank).maxOf { JsonParser.parseString(it).asJsonObject["seq"].asLong }
        // Someone empties the remote folder.
        webdav.files.keys.filter { it.startsWith("notebook_backup/journal/") }.toList().forEach { webdav.files.remove(it) }
        client.sync(settings())
        val after = webdav.journalText(deviceId)!!.lineSequence().filter(String::isNotBlank).map { JsonParser.parseString(it).asJsonObject }.toList()
        assertTrue("全部内容重新上传", after.any { it["type"].asString == "page" && it["id"].asString == noteId })
        assertTrue("序号不能回退", after.all { it["seq"].asLong > before })
        // A reader whose cursor is far ahead (journal recreated by an old client) re-reads it.
        webdav.putJournal(deviceId, webdav.journalText(deviceId)!!.lineSequence().filter(String::isNotBlank).map { line ->
            JsonParser.parseString(line).asJsonObject.apply { addProperty("seq", get("seq").asLong - before) }.toString()
        }.toList())
        webdav.files.remove("notebook_backup/journal/$deviceId.head.json")
        val fresh = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), NotebookDatabase::class.java).allowMainThreadQueries().build()
        try {
            val freshPrefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(UUID.randomUUID().toString(), 0)
            freshPrefs.edit().putString("webdav-seqs:${client.fingerprint(settings())}", """{"$deviceId":999}""").commit()
            val freshClient = WebdavSyncClient(ApplicationProvider.getApplicationContext(), fresh.dao(), freshPrefs, ApiSyncClient(ApplicationProvider.getApplicationContext(), fresh.dao(), allowInsecureHttp = true), allowInsecureHttp = true)
            freshClient.sync(settings())
            assertEquals("需要保住的笔记", fresh.dao().get(noteId)!!.title)
        } finally { fresh.close() }
    }

    @Test fun `empty replica adopts compacted successors before old peer snapshots without conflicts`() = runBlocking {
        val old=remotePage().apply{addProperty("title","old bootstrap")}
        val latest=remotePage().apply{addProperty("title","current desktop")}
        webdav.putJournal("30000000-0000-4000-8000-000000000001",listOf(remoteEntry(1,"page",noteId,old)))
        webdav.putJournal("30000000-0000-4000-8000-000000000002",listOf(remoteEntry(20,"page",noteId,latest,version=4)))
        client.sync(settings());client.sync(settings())
        assertEquals("current desktop",database.dao().get(noteId)!!.title)
        assertFalse(database.dao().get(noteId)!!.conflict)
        assertEquals(5L,database.dao().apiVersion(api.versionKey(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID,"page",noteId))!!.version)
    }

    @Test fun `large Unicode bodies documents history and outbox load without a full CursorWindow row`() = runBlocking {
        val body="中文🙂".repeat(300_000)
        val large=note("Large note",body)
        database.dao().put(large)
        assertEquals(body,database.dao().get(noteId)!!.body)
        api.queueNote(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID,large)
        assertEquals(body,TipTapCodec.decode(JsonParser.parseString(database.dao().apiDocument(noteId)!!.tiptapJson)))
        val queued=database.dao().apiOutbox(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID).first{it.entityType=="document"}
        assertEquals(body,JsonParser.parseString(queued.payloadJson).asJsonObject["markdown"].asString)
        val revision=JsonObject().apply{addProperty("pageId",noteId);addProperty("reason","manual");addProperty("createdAt","2026-10-01T00:00:00Z");add("document",JsonObject().apply{addProperty("markdown",body)})}
        api.applyRevision("large-revision",revision)
        assertEquals(body,database.dao().remoteRevisions(noteId).single().markdown)
    }

    @Test fun `private snapshot encrypts notebook metadata body attachments and positions before publication`() = runBlocking {
        val privateNote=note("PRIVATE TITLE","PRIVATE BODY").copy(dirty=false,folderId="private-folder")
        database.dao().put(privateNote)
        database.dao().putFolder(FolderEntity("private-folder","PRIVATE FOLDER",type="encryptedFolder"))
        prefs.edit().putString("encryptedNoteIds","[\"$noteId\"]").putString("encryptedMappings","{\"$noteId\":\"private-folder\"}").apply()
        val file=File(ApplicationProvider.getApplicationContext<Context>().filesDir,"private-test-file");file.writeText("PRIVATE BYTES")
        database.dao().putAssets(listOf(AssetEntity("private-asset",noteId,"file","PRIVATE FILE","text/plain","private-test-file",file.absolutePath,size=file.length())))
        database.dao().putReadingPosition(ReadingPositionEntity(noteId,12,0.2,1,"private-device"))
        val configuration=settings().copy(syncPassword="shared-private-key")
        client.sync(configuration)
        val journal=webdav.files["notebook_backup/journal/$deviceId.jsonl"]!!.toString(Charsets.UTF_8)
        assertFalse(journal.contains("PRIVATE"))
        assertTrue(journal.contains("\$encrypted"))
        for((path,bytes) in webdav.files)if(path.contains("/objects/"))assertFalse(String(bytes).contains("PRIVATE"))
        val rows=WebdavJournalProtocol.parseJournal(journal)
        val page=rows.first{it.type=="page"}
        assertEquals("PRIVATE TITLE",WebdavPrivacyCipher(configuration.syncPassword).decryptPayload(page.type,page.id,page.payload)["title"].asString)
    }

    @Test fun `wrong private key sets the record aside without importing it, and the right key brings it in`() = runBlocking {
        val encrypted=WebdavPrivacyCipher("correct-key").encryptPayload("page",noteId,remotePage().apply{addProperty("locked",true)})
        val peer="30000000-0000-4000-8000-000000000019"
        webdav.putJournal(peer,listOf(remoteEntry(1,"page",noteId,encrypted)))
        // The sync itself succeeds: one unreadable private record must not stop the library.
        client.sync(settings().copy(syncPassword="wrong-key"))
        assertNull(database.dao().get(noteId))
        val waiting=client.issues(settings()).quarantined
        assertEquals(listOf(QuarantineReason.BAD_KEY),waiting.map{it.reason})
        // Fixing the key is enough: the next sync retries the record by itself.
        client.sync(settings().copy(syncPassword="correct-key"))
        assertFalse(database.dao().get(noteId)!!.conflict)
        assertTrue(prefs.getString("encryptedNoteIds","")!!.contains(noteId))
        assertTrue(client.issues(settings()).isEmpty)
    }

    @Test fun `no key keeps private records waiting while public records still sync`() = runBlocking {
        val peer="30000000-0000-4000-8000-000000000029"
        val publicId="20000000-0000-4000-8000-0000000000aa"
        val sealed=WebdavPrivacyCipher("some-key").encryptPayload("page",noteId,remotePage().apply{addProperty("locked",true)})
        val open=remotePage().apply{addProperty("id",publicId);addProperty("title","Open page")}
        webdav.putJournal(peer,listOf(remoteEntry(1,"page",noteId,sealed),remoteEntry(2,"page",publicId,open)))
        client.sync(settings())
        assertEquals("Open page",database.dao().get(publicId)!!.title)
        assertNull(database.dao().get(noteId))
        assertEquals(listOf(QuarantineReason.NEEDS_KEY),client.issues(settings()).quarantined.map{it.reason})
        client.sync(settings().copy(syncPassword="some-key"))
        assertNotNull(database.dao().get(noteId))
        assertTrue(client.issues(settings()).isEmpty)
    }

    @Test fun `a record of an unknown type is set aside and later records still apply`() = runBlocking {
        val peer="30000000-0000-4000-8000-000000000039"
        webdav.putJournal(peer,listOf(
            remoteEntry(1,"hologram","h1",JsonObject().apply{addProperty("id","h1")}),
            remoteEntry(2,"page",noteId,remotePage()),
        ))
        client.sync(settings())
        println("DEBUG issues="+client.issues(settings()).quarantined.map{it.reason+":"+it.type+":"+it.message})
        assertEquals("Restored page",database.dao().get(noteId)!!.title)
        assertEquals(listOf(QuarantineReason.UNKNOWN_TYPE),client.issues(settings()).quarantined.map{it.reason})
    }

    @Test fun `a traversal asset id is set aside and never applied`() = runBlocking {
        val peer="30000000-0000-4000-8000-000000000049"
        webdav.putJournal(peer,listOf(
            remoteEntry(1,"asset","../escape",JsonObject().apply{addProperty("pageId",noteId);addProperty("filename","x.bin")}),
            remoteEntry(2,"page",noteId,remotePage()),
        ))
        client.sync(settings())
        assertNull(database.dao().getAsset("../escape"))
        assertEquals("Restored page",database.dao().get(noteId)!!.title)
        assertEquals(listOf(QuarantineReason.INVALID_PAYLOAD),client.issues(settings()).quarantined.map{it.reason})
    }

    @Test fun `a damaged own journal stops publishing, and rebuilding keeps a copy and continues above the old sequence`() = runBlocking {
        val body=remoteEntry(1,"page",noteId,remotePage())+"\n"+remoteEntry(2,"tag","t1",JsonObject().apply{addProperty("id","t1");addProperty("name","tag");addProperty("color","gray");addProperty("updatedAt","2026-08-04T00:00:00Z")})+"\n"
        webdav.putJournal(deviceId,listOf(remoteEntry(1,"page",noteId,remotePage()),remoteEntry(2,"tag","t1",JsonObject().apply{addProperty("id","t1")}),"{truncated record"))
        webdav.putHead(deviceId,body.toByteArray().size,WebdavJournalProtocol.sha256(body.toByteArray()),5)
        val damaged=webdav.files["notebook_backup/journal/$deviceId.jsonl"]!!.copyOf()

        val failure=runCatching{client.sync(settings())}.exceptionOrNull()
        assertEquals(OWN_JOURNAL_DAMAGED_MESSAGE,failure?.message)
        assertEquals(WebdavBlockCode.JOURNAL_CORRUPT,client.issues(settings()).blocked.single().code)

        val outcome=client.rebuildOwnJournal(settings())
        assertEquals(5L,outcome.floorSeq)
        assertArrayEquals(damaged,webdav.files[requireNotNull(outcome.backup)])
        assertNull(webdav.files["notebook_backup/journal/$deviceId.jsonl"])
        assertNull(webdav.files["notebook_backup/journal/$deviceId.head.json"])

        // Writing again continues above the floor, so readers that consumed up to 5 see the new rows.
        database.dao().put(note())
        client.sync(settings())
        val rows=WebdavJournalProtocol.parseJournal(webdav.journalText(deviceId)!!)
        assertTrue(rows.isNotEmpty())
        assertTrue("sequence numbers must stay above the floor: ${rows.map{it.seq}}",rows.all{it.seq>5})
        assertTrue(client.issues(settings()).blocked.isEmpty())
    }

    @Test fun `a broken peer journal is isolated and the healthy peer keeps syncing`() = runBlocking {
        val healthy="30000000-0000-4000-8000-0000000000a1"
        val corrupt="30000000-0000-4000-8000-0000000000a2"
        val truncated="30000000-0000-4000-8000-0000000000a3"
        val healthyBody=remoteEntry(1,"page",noteId,remotePage())+"\n"
        webdav.putJournal(healthy,listOf(remoteEntry(1,"page",noteId,remotePage())))
        webdav.putHead(healthy,healthyBody.toByteArray().size,WebdavJournalProtocol.sha256(healthyBody.toByteArray()),1)
        webdav.putJournal(corrupt,listOf(remoteEntry(1,"page","20000000-0000-4000-8000-0000000000c1",remotePage().apply{addProperty("id","20000000-0000-4000-8000-0000000000c1")}),"{not json"))
        val full=listOf(remoteEntry(1,"page","20000000-0000-4000-8000-0000000000d1",remotePage().apply{addProperty("id","20000000-0000-4000-8000-0000000000d1")}),remoteEntry(2,"page","20000000-0000-4000-8000-0000000000d2",remotePage().apply{addProperty("id","20000000-0000-4000-8000-0000000000d2")})).joinToString("\n")+"\n"
        webdav.putJournal(truncated,listOf(remoteEntry(1,"page","20000000-0000-4000-8000-0000000000d1",remotePage().apply{addProperty("id","20000000-0000-4000-8000-0000000000d1")})))
        webdav.putHead(truncated,full.toByteArray().size,WebdavJournalProtocol.sha256(full.toByteArray()),2)

        client.sync(settings())

        assertEquals("Restored page",database.dao().get(noteId)!!.title)
        assertNull(database.dao().get("20000000-0000-4000-8000-0000000000c1"))
        assertNotNull(database.dao().get("20000000-0000-4000-8000-0000000000d1"))
        assertEquals(mapOf(corrupt to WebdavBlockCode.JOURNAL_CORRUPT,truncated to WebdavBlockCode.JOURNAL_TRUNCATED),client.issues(settings()).blocked.associate{it.deviceId to it.code})
    }

    @Test fun `private remote body and attachment decrypt and remain locked on repeated SQLite replay`() = runBlocking {
        val secret="private-fixture-key";val cipher=WebdavPrivacyCipher(secret)
        val bytes="PRIVATE ATTACHMENT".toByteArray()
        val stored=cipher.encrypt("asset-bytes:private-asset",bytes).toString().toByteArray()
        val hash=WebdavJournalProtocol.sha256(stored);webdav.putObject(hash,stored)
        val asset=JsonObject().apply{
            addProperty("pageId",noteId);addProperty("filename","private.txt");addProperty("mimeType","text/plain")
            addProperty("objectHash",hash);addProperty("checksum",WebdavJournalProtocol.sha256(bytes));addProperty("caption","private caption")
        }
        val document=JsonObject().apply{addProperty("pageId",noteId);addProperty("markdown","PRIVATE MARKDOWN\n");addProperty("schemaVersion",3)}
        val peer="30000000-0000-4000-8000-000000000020"
        webdav.putJournal(peer,listOf(
            remoteEntry(1,"asset","private-asset",cipher.encryptPayload("asset","private-asset",asset)),
            remoteEntry(2,"document",noteId,cipher.encryptPayload("document",noteId,document)),
            remoteEntry(3,"page",noteId,cipher.encryptPayload("page",noteId,remotePage().apply{addProperty("locked",true)}))
        ))
        client.sync(settings().copy(syncPassword=secret));client.sync(settings().copy(syncPassword=secret))
        assertEquals("PRIVATE MARKDOWN\n",database.dao().get(noteId)!!.body)
        assertFalse(database.dao().get(noteId)!!.conflict)
        val restored=database.dao().getAsset("private-asset")!!
        assertArrayEquals(bytes,File(restored.localPath!!).readBytes())
        assertEquals("private caption",restored.caption)
        assertEquals("encryptedFolder",database.dao().getFolder("webdav-private")!!.type)
    }

    @Test fun `first sync restores dependents before a later page in the same journal`() = runBlocking {
        val remoteDevice="30000000-0000-4000-8000-000000000021"
        val bytes="restored attachment".toByteArray()
        val hash=WebdavJournalProtocol.sha256(bytes)
        webdav.putObject(hash,bytes)
        webdav.putJournal(remoteDevice,listOf(
            remoteEntry(1,"reading_position",noteId,JsonObject().apply {
                addProperty("pageId",noteId);addProperty("deviceId",remoteDevice);addProperty("anchorUtf16Offset",7)
            }),
            remoteEntry(2,"asset","asset-early",JsonObject().apply {
                addProperty("pageId",noteId);addProperty("filename","early.txt");addProperty("checksum",hash);addProperty("byteSize",bytes.size)
            }),
            remoteEntry(3,"task_step","step-early",JsonObject().apply {
                addProperty("pageId",noteId);addProperty("text","Preserved step")
            }),
            remoteEntry(4,"page_tag","$noteId:tag-early",JsonObject().apply {
                addProperty("pageId",noteId);addProperty("tagId","tag-early")
            }),
            remoteEntry(5,"page_link","link-early",JsonObject().apply {
                addProperty("sourcePageId",noteId);addProperty("targetPageId","target-page");addProperty("kind","link")
            }),
            remoteEntry(6,"page",noteId,remotePage()),
        ))

        client.sync(settings())

        assertEquals(7,database.dao().readingPosition(noteId)!!.anchorUtf16Offset)
        assertArrayEquals(bytes,File(database.dao().getAsset("asset-early")!!.localPath!!).readBytes())
        assertEquals("Preserved step",database.dao().getStep("step-early")!!.text)
        assertEquals("tag-early",database.dao().get(noteId)!!.tagIds)
        assertEquals("link-early",database.dao().pageLinks(noteId).single().id)
        assertEquals(6L,JsonParser.parseString(prefs.getString("webdav-seqs:${client.fingerprint(settings())}","{}")).asJsonObject[remoteDevice].asLong)
        client.sync(settings())
        assertEquals(1,database.dao().steps(noteId).size)
    }

    @Test fun `first sync restores a dependent from a journal listed before its parent journal`() = runBlocking {
        val childDevice="30000000-0000-4000-8000-000000000022"
        val parentDevice="30000000-0000-4000-8000-000000000023"
        webdav.putJournal(childDevice,listOf(remoteEntry(1,"reading_position",noteId,JsonObject().apply {
            addProperty("pageId",noteId);addProperty("deviceId",childDevice);addProperty("anchorUtf16Offset",11)
        })))
        webdav.putJournal(parentDevice,listOf(remoteEntry(1,"page",noteId,remotePage())))

        client.sync(settings())

        assertEquals("Restored page",database.dao().get(noteId)!!.title)
        assertEquals(11,database.dao().readingPosition(noteId)!!.anchorUtf16Offset)
        val seqs=JsonParser.parseString(prefs.getString("webdav-seqs:${client.fingerprint(settings())}","{}")).asJsonObject
        assertEquals(1L,seqs[childDevice].asLong);assertEquals(1L,seqs[parentDevice].asLong)
    }

    @Test fun `missing parent keeps the cursor before the dependent and recovers on retry`() = runBlocking {
        val remoteDevice="30000000-0000-4000-8000-000000000024"
        val child=remoteEntry(1,"task_step","waiting-step",JsonObject().apply {
            addProperty("pageId",noteId);addProperty("text","Wait for parent")
        })
        webdav.putJournal(remoteDevice,listOf(child))

        // Waiting for the note must not fail the sync (or block publishing).
        client.sync(settings())

        assertNull(database.dao().getStep("waiting-step"))
        val seqs=JsonParser.parseString(prefs.getString("webdav-seqs:${client.fingerprint(settings())}","{}")).asJsonObject
        assertEquals(0L,seqs[remoteDevice]?.asLong?:0L)
        webdav.putJournal(remoteDevice,listOf(child,remoteEntry(2,"page",noteId,remotePage())))
        client.sync(settings())
        assertEquals("Wait for parent",database.dao().getStep("waiting-step")!!.text)
    }

    @Test fun `stale dependents of a deleted page do not recreate the page or block later entries`() = runBlocking {
        val remoteDevice="30000000-0000-4000-8000-000000000025"
        webdav.putJournal(remoteDevice,listOf(
            remoteEntry(1,"task_step","stale-step",JsonObject().apply {addProperty("pageId",noteId);addProperty("text","Stale")}),
            remoteEntry(2,"page",noteId,JsonObject(),op="delete"),
            remoteEntry(3,"tag","after-delete",JsonObject().apply {addProperty("id","after-delete");addProperty("name","Still syncs")}),
        ))

        client.sync(settings())

        assertNull(database.dao().get(noteId));assertNull(database.dao().getStep("stale-step"))
        assertNotNull(database.dao().getTag("after-delete"))
        assertEquals(3L,JsonParser.parseString(prefs.getString("webdav-seqs:${client.fingerprint(settings())}","{}")).asJsonObject[remoteDevice].asLong)
    }

    @Test fun `document received before page metadata keeps its body when the page arrives`() = runBlocking {
        val remoteDevice="30000000-0000-4000-8000-000000000026"
        webdav.putJournal(remoteDevice,listOf(
            remoteEntry(1,"document",noteId,JsonObject().apply {
                addProperty("pageId",noteId);addProperty("schemaVersion",1)
                add("tiptapJson",TipTapCodec.encode("Body received first"))
                addProperty("updatedAt","2026-08-04T00:00:01Z")
            }),
            remoteEntry(2,"page",noteId,remotePage()),
        ))

        client.sync(settings())

        assertEquals("Body received first",database.dao().get(noteId)!!.body)
        assertFalse(database.dao().get(noteId)!!.dirty)
    }

    @Test fun `identical externalized document and page metadata replays do not create conflicts`() = runBlocking {
        val firstDevice="30000000-0000-4000-8000-000000000027"
        val replayDevice="30000000-0000-4000-8000-000000000028"
        val document=TipTapCodec.encode("Body changes the reader preview")
        val hash=WebdavJournalProtocol.sha256(document.toString().toByteArray())
        val inline=JsonObject().apply {addProperty("pageId",noteId);add("tiptapJson",document)}
        webdav.putJournal(firstDevice,listOf(remoteEntry(1,"document",noteId,inline),remoteEntry(2,"page",noteId,remotePage())))
        client.sync(settings())
        webdav.putObject(hash,document.toString().toByteArray())
        val externalized=JsonObject().apply {
            addProperty("pageId",noteId)
            add("tiptapJson",JsonObject().apply {addProperty(WebdavJournalProtocol.OBJECT_MARKER,hash)})
        }
        webdav.putJournal(replayDevice,listOf(remoteEntry(1,"page",noteId,remotePage()),remoteEntry(2,"document",noteId,externalized)))

        client.sync(settings())

        assertFalse(database.dao().get(noteId)!!.conflict)
        assertEquals("Body changes the reader preview",database.dao().get(noteId)!!.body)
        assertEquals(2L,JsonParser.parseString(prefs.getString("webdav-seqs:${client.fingerprint(settings())}","{}")).asJsonObject[replayDevice].asLong)
    }

    @Test fun `canonical Markdown wins over an empty projection and survives page hydration and publication`() = runBlocking {
        val remoteDevice="30000000-0000-4000-8000-000000000029"
        val markdown="# Exact Markdown\n\n| Name | Value |\n| --- | --- |\n| A | **B** |\n\n![](notebook-asset:asset-1)\n"
        val payload=JsonObject().apply {
            addProperty("pageId",noteId);addProperty("schemaVersion",3);addProperty("markdown",markdown)
            add("tiptapJson",JsonObject().apply {addProperty("type","doc");add("content",com.google.gson.JsonArray())})
        }
        webdav.putJournal(remoteDevice,listOf(remoteEntry(1,"document",noteId,payload),remoteEntry(2,"page",noteId,remotePage())))
        client.sync(settings())
        val restored=database.dao().get(noteId)!!
        assertEquals(markdown,restored.body)
        assertEquals(markdown,TipTapCodec.decode(JsonParser.parseString(database.dao().apiDocument(noteId)!!.tiptapJson)))

        api.queueNote(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID,restored.copy(body=markdown+"Edited\n",dirty=true))

        val queued=JsonParser.parseString(database.dao().apiOutboxItem("document",noteId)!!.payloadJson).asJsonObject
        assertEquals(3,queued["schemaVersion"].asInt)
        assertEquals(markdown+"Edited\n",queued["markdown"].asString)
    }

    @Test fun `an unrelated conflict does not conceal a remote-only parent or advance its journal cursor`() = runBlocking {
        val blockedDevice="30000000-0000-4000-8000-000000000030"
        val childDevice="30000000-0000-4000-8000-000000000031"
        val localId="locally-edited-page"
        database.dao().put(note().copy(id=localId,title="Keep local edit",dirty=true))
        webdav.putJournal(blockedDevice,listOf(
            remoteEntry(1,"page",localId,JsonObject().apply {addProperty("id",localId);addProperty("title","Conflicting edit")}),
            remoteEntry(2,"page",noteId,remotePage()),
            remoteEntry(3,"tag","blocked-tag",JsonObject().apply {addProperty("id","blocked-tag");addProperty("name","Must stay blocked")}),
        ))
        webdav.putJournal(childDevice,listOf(remoteEntry(1,"reading_position",noteId,JsonObject().apply {
            addProperty("pageId",noteId);addProperty("deviceId",childDevice);addProperty("anchorUtf16Offset",19)
        })))

        client.sync(settings())

        // A concurrent metadata edit keeps the local version and never holds
        // back the rest of that device's journal.
        assertEquals("Keep local edit",database.dao().get(localId)!!.title)
        assertFalse(database.dao().get(localId)!!.conflict)
        assertEquals("Restored page",database.dao().get(noteId)!!.title)
        assertEquals(19,database.dao().readingPosition(noteId)!!.anchorUtf16Offset)
        assertNotNull(database.dao().getTag("blocked-tag"))
        val seqs=JsonParser.parseString(prefs.getString("webdav-seqs:${client.fingerprint(settings())}","{}")).asJsonObject
        assertEquals(3L,seqs[blockedDevice].asLong)
        assertEquals(1L,seqs[childDevice].asLong)
        assertTrue("本机版本作为后继版本发布", webdav.journalText(deviceId)!!.contains("Keep local edit"))
    }

    @Test
    fun `first sync publishes the full local library as version-0 journal entries`() = runBlocking {
        database.dao().putFolder(FolderEntity("folder-1", "收集箱", 0, "noteFolder", System.currentTimeMillis()))
        database.dao().putTag(TagEntity("tag-1", "重要", "red", System.currentTimeMillis()))
        database.dao().put(note())
        database.dao().putStep(TodoStepEntity("step-1", noteId, "买牛奶", false, 0, System.currentTimeMillis()))

        val result = runCatching { client.sync(settings()) }

        assertTrue("sync failed: ${result.exceptionOrNull()}", result.isSuccess)
        val journal = webdav.journalText(deviceId) ?: error("journal not published")
        assertTrue(journal.contains("\"type\":\"page\""))
        assertTrue(journal.contains("\"type\":\"document\""))
        assertTrue(journal.contains("\"type\":\"section\""))
        assertTrue(journal.contains("\"type\":\"tag\""))
        assertTrue(journal.contains("\"type\":\"task_step\""))
        // Every first-publication entry starts at version 0.
        journal.split('\n').filter { it.isNotBlank() }.forEach { line ->
            val root = JsonParser.parseString(line).asJsonObject
            assertEquals(0L, root["ver"].asLong)
            assertTrue("missing seq on $line", root["seq"].asLong > 0)
        }
        // Entries were acknowledged and the device is clean.
        assertTrue(database.dao().apiOutbox(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID).isEmpty())
        assertFalse(database.dao().get(noteId)!!.dirty)
    }

    @Test
    fun `pull applies remote pages and externalized document objects`() = runBlocking {
        val remoteDevice = "30000000-0000-4000-8000-000000000002"
        val body = "来自远端的正文"
        val tiptap = JsonObject().apply {
            addProperty("type", "doc")
            add("content", com.google.gson.JsonArray().apply {
                add(JsonObject().apply {
                    addProperty("type", "paragraph")
                    add("content", com.google.gson.JsonArray().apply {
                        add(JsonObject().apply { addProperty("type", "text"); addProperty("text", body) })
                    })
                })
            })
        }
        val objectHash = WebdavJournalProtocol.sha256(tiptap.toString().toByteArray(StandardCharsets.UTF_8))
        webdav.putObject(objectHash, tiptap.toString().toByteArray(StandardCharsets.UTF_8))
        webdav.putJournal(remoteDevice, listOf(
            """{"seq":1,"ts":"2026-08-04T00:00:00Z","op":"upsert","type":"page","id":"$noteId","ver":0,"payload":{"id":"$noteId","workspaceId":"00000000-0000-4000-8000-000000000001","kind":"document","title":"远端笔记","preview":"正文","favorite":false,"syncStatus":"synced","createdAt":"2026-08-04T00:00:00Z","updatedAt":"2026-08-04T00:00:00Z"}}""",
            """{"seq":2,"ts":"2026-08-04T00:00:01Z","op":"upsert","type":"document","id":"$noteId","ver":0,"hash":"$objectHash","payload":{"pageId":"$noteId","schemaVersion":1,"tiptapJson":{"${'$'}object":"$objectHash"},"updatedAt":"2026-08-04T00:00:01Z"}}""",
        ))

        client.sync(settings())

        val note = database.dao().get(noteId) ?: error("remote note not applied")
        assertEquals("远端笔记", note.title)
        assertEquals(body, note.body)
        assertFalse(note.dirty)
        // The same entries are not re-applied on the next sync.
        val updatedAt = note.updatedAt
        client.sync(settings())
        assertEquals(updatedAt, database.dao().get(noteId)!!.updatedAt)
    }

    @Test
    fun `a conflicting remote edit keeps the local version, publishes it as successor and continues`() = runBlocking {
        database.dao().put(note(title = "本地修改"))
        client.sync(settings()) // initial publish at ver 0
        val remoteDevice = "30000000-0000-4000-8000-000000000002"
        webdav.putJournal(remoteDevice, listOf(
            """{"seq":1,"ts":"2026-08-04T00:00:00Z","op":"upsert","type":"page","id":"$noteId","ver":1,"payload":{"id":"$noteId","workspaceId":"00000000-0000-4000-8000-000000000001","kind":"document","title":"远端改写","preview":"","favorite":false,"syncStatus":"synced","createdAt":"2026-08-04T00:00:00Z","updatedAt":"2026-08-04T00:00:00Z"}}""",
            """{"seq":2,"ts":"2026-08-04T00:00:01Z","op":"upsert","type":"tag","id":"after-conflict","ver":0,"payload":{"id":"after-conflict","name":"不能越过冲突","color":"red","updatedAt":"2026-08-04T00:00:01Z"}}""",
        ))
        // Local edit after the initial publish, queued through the shared outbox.
        val edited = database.dao().get(noteId)!!.copy(title = "本地改写", dirty = true)
        database.dao().put(edited)
        api.queueNote(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID, edited)

        client.sync(settings())

        assertFalse(database.dao().get(noteId)!!.conflict)
        assertEquals("本地改写", database.dao().get(noteId)!!.title)
        // The local page went out as the successor of the remote branch (parent 1 -> ver 2).
        val published = webdav.journalText(deviceId)!!.lineSequence().filter(String::isNotBlank).map { JsonParser.parseString(it).asJsonObject }
            .last { it["type"].asString == "page" && it["id"].asString == noteId }
        assertEquals(2L, published["ver"].asLong)
        assertNotNull(database.dao().getTag("after-conflict"))
        assertTrue(prefs.getString("webdav-seqs:${client.fingerprint(settings())}", "{}").orEmpty().contains(remoteDevice))
        // A second device applies the successor without any conflict.
        val fresh = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext<Context>(), NotebookDatabase::class.java).allowMainThreadQueries().build()
        try {
            val freshPrefs = ApplicationProvider.getApplicationContext<Context>().getSharedPreferences(UUID.randomUUID().toString(), 0)
            val freshClient = WebdavSyncClient(ApplicationProvider.getApplicationContext(), fresh.dao(), freshPrefs, ApiSyncClient(ApplicationProvider.getApplicationContext(), fresh.dao(), allowInsecureHttp = true), allowInsecureHttp = true)
            freshClient.sync(settings())
            assertEquals("本地改写", fresh.dao().get(noteId)!!.title)
            assertFalse(fresh.dao().get(noteId)!!.conflict)
        } finally { fresh.close() }
    }

    @Test
    fun `large document bodies are externalized into content-addressed objects`() = runBlocking {
        val bigBody = "# 长文\n\n" + "x".repeat(3000)
        database.dao().put(note(body = bigBody))
        client.sync(settings())
        val journal = webdav.journalText(deviceId)!!
        val line = journal.split('\n').first { it.contains("\"type\":\"document\"") }
        val root = JsonParser.parseString(line).asJsonObject
        val marker = root["payload"].asJsonObject
        assertEquals(WebdavJournalProtocol.PAYLOAD_OBJECT_MARKER, marker.entrySet().single().key)
        val hash = marker.entrySet().single().value.asString
        assertTrue(webdav.files.containsKey("notebook_backup/objects/${hash.take(2)}/$hash"))
        // The object holds the complete document payload, including Markdown.
        val stored = webdav.files["notebook_backup/objects/${hash.take(2)}/$hash"]!!.toString(StandardCharsets.UTF_8)
        assertTrue(stored.contains("x".repeat(3000)))
        assertTrue(stored.contains("长文"))
    }

    @Test
    fun `pull materializes the full document payload marker`() = runBlocking {
        database.dao().put(note(body = "旧正文").copy(dirty = false))
        val remoteDevice = "30000000-0000-4000-8000-000000000004"
        val payload = JsonObject().apply {
            addProperty("pageId", noteId)
            addProperty("schemaVersion", 1)
            add("tiptapJson", TipTapCodec.encode("来自完整对象的新正文"))
            addProperty("updatedAt", "2026-08-04T00:00:01Z")
        }
        val bytes = payload.toString().toByteArray(StandardCharsets.UTF_8)
        val hash = WebdavJournalProtocol.sha256(bytes)
        webdav.putObject(hash, bytes)
        webdav.putJournal(remoteDevice, listOf(
            """{"seq":1,"ts":"2026-08-04T00:00:01Z","op":"upsert","type":"document","id":"$noteId","ver":0,"hash":"$hash","payload":{"${'$'}payloadObject":"$hash"}}""",
        ))

        client.sync(settings())

        assertEquals("来自完整对象的新正文", database.dao().get(noteId)!!.body)
    }

    @Test
    fun `asset bytes round trip through objects with sha256 verification`() = runBlocking {
        val assetId = "40000000-0000-4000-8000-000000000001"
        val context = ApplicationProvider.getApplicationContext<Context>()
        val assetFile = File(context.filesDir, "attachments/$noteId/$assetId-a.png").apply {
            parentFile?.mkdirs()
            writeBytes(ByteArray(4096) { (it % 251).toByte() })
        }
        val hash = assetFile.inputStream().use { WebdavJournalProtocol.sha256(it) }
        database.dao().put(note())
        database.dao().putAssets(listOf(io.github.notebook.android.data.AssetEntity(
            assetId, noteId, "image", "a.png", "image/png", "$noteId/$assetId-a.png", assetFile.absolutePath, hash, 4096, true,
        )))

        client.sync(settings())

        val journal = webdav.journalText(deviceId)!!
        val line = journal.split('\n').first { it.contains("\"type\":\"asset\"") }
        val root = JsonParser.parseString(line).asJsonObject
        assertEquals(hash, root["hash"].asString)
        assertEquals(hash, root["payload"].asJsonObject["objectHash"].asString)
        assertTrue(webdav.files.containsKey("notebook_backup/objects/${hash.take(2)}/$hash"))

        // Now wipe the local asset bytes and restore them from the remote object.
        val otherDevice = "30000000-0000-4000-8000-000000000002"
        webdav.putJournal(otherDevice, listOf(
            """{"seq":1,"ts":"2026-08-04T00:00:00Z","op":"upsert","type":"asset","id":"$assetId","ver":0,"hash":"$hash","payload":{"id":"$assetId","pageId":"$noteId","kind":"image","filename":"a.png","mimeType":"image/png","byteSize":4096,"objectHash":"$hash","createdAt":"2026-08-04T00:00:00Z"}}""",
        ))
        database.dao().deleteAsset(assetId)
        assetFile.delete()

        client.sync(settings())

        val restored = database.dao().getAsset(assetId) ?: error("asset not restored")
        val restoredFile = File(restored.localPath!!)
        assertTrue(restoredFile.isFile)
        assertEquals(4096, restoredFile.length())
        assertEquals(hash, restored.contentHash)
    }

    @Test
    fun `queued asset with missing local bytes recovers the verified remote object`() = runBlocking {
        val bytes = ByteArray(4096) { (it % 251).toByte() }
        val asset = missingAsset(bytes)
        webdav.putObject(asset.contentHash, bytes)
        val progress = mutableListOf<String>()

        client.sync(settings(), progress::add)

        val restored = database.dao().getAsset(asset.id)!!
        assertArrayEquals(bytes, File(restored.localPath!!).readBytes())
        assertTrue(progress.any { it.contains("恢复附件") })
        assertEquals(asset.caption, restored.caption)
        assertEquals(asset.width, restored.width)
        assertFalse(restored.dirty)
        assertNull(database.dao().apiOutboxItem("asset", asset.id))
        assertTrue(webdav.objectPuts.isEmpty())
        assertEquals(1, webdav.gets.count { it.endsWith(asset.contentHash) })
        assertTrue(webdav.journalText(deviceId)!!.contains(asset.contentHash))
    }

    @Test
    fun `stale absolute asset path is repaired from the app attachment directory`() = runBlocking {
        val bytes = "existing local attachment".toByteArray()
        val asset = missingAsset(bytes)
        val context = ApplicationProvider.getApplicationContext<Context>()
        val file = AttachmentStorageContract.file(context, asset.relativePath).apply {
            parentFile?.mkdirs()
            writeBytes(bytes)
        }

        client.sync(settings())

        assertEquals(file.absolutePath, database.dao().getAsset(asset.id)!!.localPath)
        assertArrayEquals(bytes, webdav.files.getValue("notebook_backup/objects/${asset.contentHash.take(2)}/${asset.contentHash}"))
    }

    @Test
    fun `missing cloud and local attachment isolates broken asset while publishing healthy note until bytes are restored`() = runBlocking {
        val bytes = "recover later".toByteArray()
        val asset = missingAsset(bytes)

        client.sync(settings())

        assertEquals(1, client.lastPushSkipped.size)
        assertEquals(asset.id, client.lastPushSkipped.single().entityId)
        assertTrue(client.lastPushSkipped.single().message.contains(asset.filename))
        assertFalse(database.dao().get(noteId)!!.dirty)
        assertTrue(database.dao().getAsset(asset.id)!!.dirty)
        assertNotNull(database.dao().apiOutboxItem("asset", asset.id))
        assertFalse(webdav.journalText(deviceId).orEmpty().contains(asset.id))
        webdav.putObject(asset.contentHash, bytes)

        client.sync(settings())

        assertTrue(client.lastPushSkipped.isEmpty())
        assertFalse(database.dao().get(noteId)!!.dirty)
        assertFalse(database.dao().getAsset(asset.id)!!.dirty)
        assertNull(database.dao().apiOutboxItem("asset", asset.id))
        assertTrue(webdav.journalText(deviceId)!!.contains(asset.id))
    }

    @Test
    fun `corrupt recovery object is rejected without publishing broken asset or clearing its dirty state`() = runBlocking {
        val asset = missingAsset("expected bytes".toByteArray())
        webdav.putObject(asset.contentHash, "corrupt".toByteArray())

        client.sync(settings())

        assertEquals(1, client.lastPushSkipped.size)
        assertEquals(asset.id, client.lastPushSkipped.single().entityId)
        assertTrue(client.lastPushSkipped.single().message.contains("SHA-256"))
        assertTrue(database.dao().getAsset(asset.id)!!.dirty)
        assertNotNull(database.dao().apiOutboxItem("asset", asset.id))
        assertFalse(webdav.journalText(deviceId).orEmpty().contains(asset.id))
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertFalse(AttachmentStorageContract.file(context, asset.relativePath).exists())
    }

    @Test
    fun `invalid directory XML fails before an empty repository can be seeded`() = runBlocking {
        database.dao().put(note())
        val invalidBodies = listOf(
            "", "<html>not WebDAV</html>", "<d:multistatus xmlns:d=\"DAV:\"><d:response>",
            """<!DOCTYPE multistatus [<!ENTITY external SYSTEM "file:///etc/passwd">]><multistatus xmlns="DAV:"><response><href>&external;</href></response></multistatus>""",
        )
        for (body in invalidBodies) {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest) =
                    if (request.method == "MKCOL") MockResponse().setResponseCode(405)
                    else MockResponse().setResponseCode(207).setBody(body)
            }

            val failure = runCatching { client.sync(settings()) }.exceptionOrNull()

            assertTrue("invalid directory accepted: $body", failure is java.io.IOException)
            assertTrue(failure?.message.orEmpty().contains("WebDAV"))
            assertTrue(database.dao().get(noteId)!!.dirty)
            assertEquals(0, database.dao().apiOutboxCount(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID))
        }
    }

    @Test
    fun `desktop migrated asset and sidecar ids survive pull and delete without remapping`() = runBlocking {
        database.dao().put(note().copy(dirty = false))
        val ids = listOf("legacy-asset:$noteId:asset-1", "legacy-asset:$noteId:asset-1:sidecar:0")
        val bytes = "migrated asset bytes".toByteArray()
        val hash = WebdavJournalProtocol.sha256(bytes)
        webdav.putObject(hash, bytes)
        val remoteDevice = "30000000-0000-4000-8000-000000000019"
        val entries = ids.mapIndexed { index, id ->
            """{"seq":${index + 1},"ts":"2026-08-04T00:00:00Z","op":"upsert","type":"asset","id":"$id","ver":0,"hash":"$hash","payload":{"id":"$id","pageId":"$noteId","filename":"image.png","objectHash":"$hash"}}"""
        }
        webdav.putJournal(remoteDevice, entries)

        client.sync(settings())

        for (id in ids) assertArrayEquals(bytes, File(database.dao().getAsset(id)!!.localPath!!).readBytes())
        webdav.putJournal(remoteDevice, entries + """{"seq":3,"ts":"2026-08-04T00:00:01Z","op":"delete","type":"asset","id":"${ids[1]}","ver":1,"payload":{}}""")
        client.sync(settings())
        assertNotNull(database.dao().getAsset(ids[0]))
        assertNull(database.dao().getAsset(ids[1]))
        for (unsafe in listOf("legacy-asset:../secret", "legacy-asset:page:../../file", "legacy-asset:page:bad\\id")) {
            assertTrue(runCatching { SyncEntityIdentityContract.requireEntityId("asset", unsafe) }.isFailure)
        }
    }

    private suspend fun missingAsset(bytes: ByteArray): AssetEntity {
        val id = UUID.randomUUID().toString()
        val asset = AssetEntity(
            id, noteId, "image", "image.png", "image/png", "$noteId/$id-image.png",
            "/missing/$id-image.png", WebdavJournalProtocol.sha256(bytes), bytes.size.toLong(), true,
            width = 320, caption = "keep attachment metadata",
        )
        database.dao().put(note())
        database.dao().putAssets(listOf(asset))
        return asset
    }

    @Test
    fun `concurrent remote sibling keeps the local page without blocking`() = runBlocking {
        database.dao().put(note().copy(dirty = false))
        database.dao().putApiVersion(io.github.notebook.android.data.ApiSyncVersionEntity(
            api.versionKey(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID, "page", noteId), 2,
        ))
        val remoteDevice = "30000000-0000-4000-8000-000000000009"
        webdav.putJournal(remoteDevice, listOf(
            """{"seq":1,"ts":"2026-08-04T00:00:00Z","op":"upsert","type":"page","id":"$noteId","ver":1,"payload":{"id":"$noteId","workspaceId":"00000000-0000-4000-8000-000000000001","kind":"document","title":"远端分支","preview":"不同内容","favorite":false,"syncStatus":"synced","createdAt":"2026-08-04T00:00:00Z","updatedAt":"2026-08-04T00:00:00Z"}}""",
        ))

        client.sync(settings())

        assertFalse(database.dao().get(noteId)!!.conflict)
        assertEquals("本地笔记", database.dao().get(noteId)!!.title)
        assertEquals(2, database.dao().apiVersion(api.versionKey(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID, "page", noteId))!!.version)
        assertEquals(1, client.lastResolved.size)
    }

    @Test
    fun `second v0 journal sibling is settled automatically while identical replay is consumed`() = runBlocking {
        val remoteDevice = "30000000-0000-4000-8000-000000000008"
        val first = """{"seq":1,"ts":"2026-08-04T00:00:00Z","op":"upsert","type":"page","id":"$noteId","ver":0,"payload":{"id":"$noteId","workspaceId":"00000000-0000-4000-8000-000000000001","kind":"document","title":"共同初始","preview":"相同","favorite":false,"syncStatus":"synced","createdAt":"2026-08-04T00:00:00Z","updatedAt":"2026-08-04T00:00:00Z"}}"""
        webdav.putJournal(remoteDevice, listOf(first))
        client.sync(settings())
        assertEquals(1, database.dao().apiVersion(api.versionKey(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID,"page",noteId))!!.version)

        // A second identical v0 copy is a retry and can advance the device cursor.
        webdav.putJournal(remoteDevice, listOf(first.replace("\"seq\":1","\"seq\":2")))
        client.sync(settings())
        assertFalse(database.dao().get(noteId)!!.conflict)

        webdav.putJournal(remoteDevice, listOf(
            """{"seq":3,"ts":"2026-08-04T00:00:03Z","op":"upsert","type":"page","id":"$noteId","ver":0,"payload":{"id":"$noteId","workspaceId":"00000000-0000-4000-8000-000000000001","kind":"document","title":"并发分支","preview":"不同","favorite":false,"syncStatus":"synced","createdAt":"2026-08-04T00:00:00Z","updatedAt":"2026-08-04T00:00:03Z"}}""",
        ))
        client.sync(settings())
        assertFalse(database.dao().get(noteId)!!.conflict)
        assertEquals("共同初始", database.dao().get(noteId)!!.title)
        assertEquals(1, client.lastResolved.size)
    }

    @Test
    fun `oversized journal is compacted on push without changing seq semantics`() {
        runBlocking {
        database.dao().put(note())
        // Seed an oversized journal for this device: 8000 updates of one entity.
        val big = (1..8000).joinToString("\n") { index ->
            """{"seq":$index,"ts":"2026-08-04T00:00:00Z","op":"upsert","type":"page","id":"page-x","ver":${index - 1},"payload":{"id":"page-x","title":"r$index","body":"${"x".repeat(500)}"}}"""
        } + "\n"
        assertTrue("seeded journal must exceed the 4 MB limit", big.toByteArray().size > 4 * 1024 * 1024)
        webdav.files["notebook_backup/journal/$deviceId.jsonl"] = big.toByteArray()
        // Mark everything already consumed so the pull does not replay 8000 rows.
        prefs.edit().putString("webdav-seqs:${client.fingerprint(settings())}", """{"$deviceId":8000}""").apply()

        client.sync(settings())

        val stored = webdav.files["notebook_backup/journal/$deviceId.jsonl"] ?: error("journal missing")
        assertTrue("journal was not compacted", stored.size < 4 * 1024 * 1024)
        val parsed = String(stored, Charsets.UTF_8).trim().split('\n').map { JsonParser.parseString(it).asJsonObject }
        // The compacted entity keeps only its latest record with the original seq.
        val pageX = parsed.filter { it["id"].asString == "page-x" }
        assertEquals(1, pageX.size)
        assertEquals(8000L, pageX.single()["seq"].asLong)
        // New entries keep monotonic seqs beyond the pre-compaction tail.
        val ownNote = parsed.filter { it["id"].asString == noteId }
        assertTrue(ownNote.isNotEmpty())
        assertTrue(ownNote.all { it["seq"].asLong > 8000 })
        // Leave the shared fixture clean for the tests that follow.
        webdav.files.remove("notebook_backup/journal/$deviceId.jsonl")
        }
    }

    @Test
    fun `push keeps malformed outbox rows while acknowledging published rows`() = runBlocking {
        val workspace = WebdavJournalProtocol.DEFAULT_WORKSPACE_ID
        database.dao().putApiOutbox(ApiSyncOutboxEntity(
            id = "malformed-row", workspaceId = workspace, entityType = "reading_position", entityId = "bad-row",
            expectedVersion = 0, operation = "upsert", payloadJson = "not json", createdAt = 1,
        ))
        database.dao().putApiOutbox(ApiSyncOutboxEntity(
            id = "published-row", workspaceId = workspace, entityType = "reading_position", entityId = "good-row",
            expectedVersion = 0, operation = "upsert",
            payloadJson = """{"pageId":"$noteId","anchorUtf16Offset":0,"viewportOffsetFraction":0,"updatedAt":"2026-08-04T00:00:00Z","deviceId":"$deviceId"}""",
            createdAt = 2,
        ))

        client.sync(settings())

        val remaining = database.dao().apiOutbox(workspace)
        assertEquals(listOf("malformed-row"), remaining.map { it.id })
        assertTrue(webdav.journalText(deviceId)!!.contains("good-row"))
    }

    @Test
    fun `unchanged head skips journal downloads`() = runBlocking {
        database.dao().put(note())
        client.sync(settings())
        assertTrue(webdav.files.containsKey("notebook_backup/journal/$deviceId.head.json"))
        webdav.gets.clear()

        client.sync(settings())

        assertFalse(webdav.gets.any { it.endsWith(".jsonl") })
        assertTrue(webdav.gets.any { it.endsWith(".head.json") })
        assertTrue(database.dao().apiOutbox(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID).isEmpty())
    }

    @Test
    fun `head checksum mismatch exposes only the committed range without failing`() = runBlocking {
        val remoteDevice = "30000000-0000-4000-8000-000000000002"
        val line = """{"seq":1,"ts":"2026-08-04T00:00:00Z","op":"upsert","type":"tag","id":"tag-x","ver":0,"payload":{"id":"tag-x","name":"committed","color":"red","updatedAt":"2026-08-04T00:00:00Z"}}"""
        val tail = """{"seq":2,"ts":"2026-08-04T00:00:00Z","op":"upsert","type":"tag","id":"tag-y","ver":0,"payload":{"id":"tag-y","name":"uncommitted","color":"red","updatedAt":"2026-08-04T00:00:00Z"}}"""
        webdav.putJournal(remoteDevice, listOf(line, tail))
        webdav.putHead(remoteDevice, line.toByteArray(StandardCharsets.UTF_8).size + 1, "0".repeat(64), 1)

        client.sync(settings())

        assertNotNull(database.dao().getTag("tag-x"))
        assertNull("未提交的尾部保持不可见", database.dao().getTag("tag-y"))
    }

    @Test
    fun `existing content addressed object is not uploaded twice`() = runBlocking {
        val body = "x".repeat(3000)
        database.dao().put(note(body = body))
        client.sync(settings())
        val uploaded = webdav.objectPuts.size
        val edited = database.dao().get(noteId)!!.copy(body = body, dirty = true)
        database.dao().put(edited)
        api.queueNote(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID, edited)

        client.sync(settings())

        assertEquals(uploaded, webdav.objectPuts.size)
    }

    @Test
    fun `corrupt existing content addressed object is repaired before journal publication`() = runBlocking {
        val body = "repair-me-" + "x".repeat(3000)
        database.dao().put(note(body = body))
        client.sync(settings())
        val objectPath = webdav.files.keys.single { it.contains("/objects/") }
        val expected = webdav.files.getValue(objectPath)
        val uploaded = webdav.objectPuts.size
        webdav.files[objectPath] = "corrupt".toByteArray()
        val edited = database.dao().get(noteId)!!.copy(body = body, dirty = true)
        database.dao().put(edited)
        api.queueNote(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID, edited)

        client.sync(settings())

        assertArrayEquals(expected, webdav.files.getValue(objectPath))
        assertEquals(uploaded + 1, webdav.objectPuts.size)
    }

    @Test
    fun `private note and every related entity remain local only`() = runBlocking {
        val workspace = WebdavJournalProtocol.DEFAULT_WORKSPACE_ID
        val folderId = "50000000-0000-4000-8000-000000000001"
        val stepId = "60000000-0000-4000-8000-000000000001"
        val assetId = "70000000-0000-4000-8000-000000000001"
        val secret = "PRIVATE-PLAINTEXT-MUST-NOT-LEAVE"
        val folder = FolderEntity(folderId, "$secret-folder", 0, "encryptedFolder")
        val privateNote = note(title = "$secret-title", body = "$secret-body").copy(folderId = folderId, folderName = "$secret-folder")
        val step = TodoStepEntity(stepId, noteId, "$secret-step")
        val bytes = "$secret-asset".toByteArray()
        val file = File(ApplicationProvider.getApplicationContext<Context>().filesDir, "attachments/$noteId/private.bin").apply {
            parentFile?.mkdirs(); writeBytes(bytes)
        }
        val asset = AssetEntity(assetId, noteId, "file", "private.bin", "application/octet-stream", "$noteId/private.bin", file.absolutePath, WebdavJournalProtocol.sha256(bytes), bytes.size.toLong(), true)
        val position = ReadingPositionEntity(noteId, 11, 0.25, System.currentTimeMillis(), deviceId)
        database.dao().putFolder(folder)
        database.dao().put(privateNote)
        database.dao().putStep(step)
        database.dao().putAssets(listOf(asset))
        database.dao().putReadingPosition(position)
        prefs.edit().putString("encryptedNoteIds", "[\"$noteId\"]").putString("encryptedMappings", "{\"$noteId\":\"$folderId\"}").apply()
        api.queueFolder(workspace, folder)
        api.queueNote(workspace, privateNote)
        api.queueStep(workspace, step)
        api.queueAsset(workspace, asset)
        api.queueReadingPosition(workspace, position)

        client.sync(settings())

        val remote = webdav.files.values.joinToString("\n") { String(it, Charsets.UTF_8) }
        assertFalse(remote.contains(secret))
        assertFalse(remote.contains(noteId))
        assertFalse(remote.contains(stepId))
        assertFalse(remote.contains(assetId))
        assertTrue(database.dao().apiOutbox(workspace).isEmpty())
        assertFalse(database.dao().get(noteId)!!.dirty)
        assertFalse(database.dao().getAsset(assetId)!!.dirty)
    }

    @Test
    fun `release transport rejects plaintext http`() {
        val error = runCatching {
            WebdavClient("http://127.0.0.1/dav/", "user", "password", "notebook_backup", allowInsecureHttp = false)
        }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertTrue(error?.message?.contains("HTTPS") == true)
    }

    @Test
    fun `redirect is rejected without forwarding basic credentials`() {
        val redirect = MockWebServer().apply { start() }
        val target = MockWebServer().apply { start() }
        try {
            redirect.enqueue(MockResponse().setResponseCode(302).setHeader("Location", target.url("/capture")))
            val redirected = WebdavClient(redirect.url("/dav/").toString(), "user", "password", "notebook_backup", allowInsecureHttp = true)

            val error = runCatching { redirected.ensureDirectory("notebook_backup") }.exceptionOrNull()

            assertTrue(error?.message?.contains("重定向") == true)
            assertEquals(0, target.requestCount)
        } finally {
            redirect.shutdown(); target.shutdown()
        }
    }

    @Test
    fun `server response body cannot echo secrets into sync errors`() {
        val hostile = MockWebServer().apply { start() }
        val marker = "PASSWORD-MUST-NOT-APPEAR"
        try {
            hostile.enqueue(MockResponse().setResponseCode(500).setBody(marker))
            val remote = WebdavClient(hostile.url("/dav/").toString(), "user", "password", "notebook_backup", allowInsecureHttp = true)

            val error = runCatching { remote.getText("notebook_backup/journal/missing.jsonl") }.exceptionOrNull()

            assertNotNull(error)
            assertFalse(error!!.message.orEmpty().contains(marker))
        } finally {
            hostile.shutdown()
        }
    }

    @Test
    fun `compaction keeps latest state tombstone and bounded revision history`() = runBlocking {
        val oldJournal = listOf(
            """{"seq":1,"ts":"2026-08-04T00:00:00Z","op":"upsert","type":"page","id":"gone","ver":0,"payload":{}}""",
            """{"seq":2,"ts":"2026-08-04T00:00:01Z","op":"delete","type":"page","id":"gone","ver":1,"payload":{}}""",
            """{"seq":3,"ts":"2026-08-04T00:00:02Z","op":"upsert","type":"revision","id":"r1","ver":0,"payload":{"value":"old"}}""",
            """{"seq":4,"ts":"2026-08-04T00:00:03Z","op":"upsert","type":"revision","id":"r1","ver":1,"payload":{"value":"new"}}""",
            """{"seq":5,"ts":"2026-08-04T00:00:04Z","op":"upsert","type":"revision","id":"r2","ver":0,"payload":{}}""",
        )
        webdav.putJournal(deviceId, oldJournal)
        prefs.edit().putString("webdav-seqs:${client.fingerprint(settings())}", """{"$deviceId":5}""").apply()
        database.dao().put(note())

        client.sync(settings())

        val compacted = webdav.journalText(deviceId)!!.lineSequence().filter(String::isNotBlank)
            .map { JsonParser.parseString(it).asJsonObject }.toList()
        val tombstone = compacted.single { it["id"].asString == "gone" }
        assertEquals("delete", tombstone["op"].asString)
        assertEquals(2L, tombstone["seq"].asLong)
        assertEquals(listOf(4L, 5L), compacted.filter { it["type"].asString == "revision" }.map { it["seq"].asLong })
        val head = JsonParser.parseString(webdav.files["notebook_backup/journal/$deviceId.head.json"]!!.toString(StandardCharsets.UTF_8)).asJsonObject
        assertEquals(3, head["stateEntries"].asInt)
        assertEquals(2, head["historyEntries"].asInt)
    }

    @Test
    fun `compaction enforces 256 revision entry cap and 2 MiB revision byte cap`() {
        assertEquals(256, WebdavJournalProtocol.MAX_REVISION_ENTRIES)
        assertEquals(2 * 1024 * 1024, WebdavJournalProtocol.MAX_REVISION_BYTES)

        val entriesByCount = buildList {
            add(WebdavJournalEntry(1L, "2026-08-04T00:00:00Z", "upsert", "page", noteId, 0L, null, JsonObject()))
            for (index in 1..300) {
                add(
                    WebdavJournalEntry(
                        seq = (index + 1).toLong(),
                        ts = "2026-08-04T00:00:00Z",
                        op = "upsert",
                        type = "revision",
                        id = "rev-$index",
                        ver = 0L,
                        hash = null,
                        payload = JsonObject().apply { addProperty("pageId", noteId); addProperty("n", index) },
                    ),
                )
            }
        }
        val compactedCount = WebdavProtocolRules.compact(entriesByCount)
        assertEquals(1, compactedCount.stateEntries)
        assertEquals(256, compactedCount.historyEntries)
        val retainedIds = compactedCount.entries.filter { it.type == "revision" }.map { it.id }
        assertEquals((45..300).map { "rev-$it" }, retainedIds)

        val largeChunk = "r".repeat(20_000)
        val entriesByBytes = (1..150).map { index ->
            WebdavJournalEntry(
                seq = index.toLong(),
                ts = "2026-08-04T00:00:00Z",
                op = "upsert",
                type = "revision",
                id = "big-rev-$index",
                ver = 0L,
                hash = null,
                payload = JsonObject().apply { addProperty("body", largeChunk) },
            )
        }
        val compactedBytes = WebdavProtocolRules.compact(entriesByBytes)
        assertTrue(compactedBytes.historyEntries in 1 until 150)
        val serializedBytes = compactedBytes.entries.sumOf {
            com.google.gson.Gson().toJson(it).toByteArray(StandardCharsets.UTF_8).size + 1
        }
        assertTrue(serializedBytes <= WebdavJournalProtocol.MAX_REVISION_BYTES)
    }

    @Test
    fun `push isolates missing attachment on one note while uploading healthy notes and attachments`() = runBlocking {
        val workspace = WebdavJournalProtocol.DEFAULT_WORKSPACE_ID
        val context = ApplicationProvider.getApplicationContext<Context>()
        val brokenBytes = "missing-local-bytes".toByteArray()
        val brokenAsset = missingAsset(brokenBytes)
        api.queueNote(workspace, database.dao().get(noteId)!!)
        api.queueAsset(workspace, brokenAsset)

        val healthyNoteId = "20000000-0000-4000-8000-000000000099"
        val healthyNote = NoteEntity(
            id = healthyNoteId,
            title = "健康笔记",
            body = "正常同步正文",
            previewText = "正常同步正文",
            createdAt = System.currentTimeMillis(),
            updatedAt = System.currentTimeMillis(),
            folderId = null,
            folderName = "未分类",
            version = 0,
            dirty = true,
        )
        val goodBytes = "healthy-attachment-bytes".toByteArray()
        val goodAssetId = "70000000-0000-4000-8000-000000000099"
        val goodFile = AttachmentStorageContract.file(context, "$healthyNoteId/$goodAssetId-ok.png").apply {
            parentFile?.mkdirs()
            writeBytes(goodBytes)
        }
        val goodHash = WebdavJournalProtocol.sha256(goodBytes)
        val goodAsset = AssetEntity(
            id = goodAssetId,
            noteId = healthyNoteId,
            kind = "image",
            filename = "ok.png",
            mimeType = "image/png",
            relativePath = "$healthyNoteId/$goodAssetId-ok.png",
            localPath = goodFile.absolutePath,
            contentHash = goodHash,
            size = goodBytes.size.toLong(),
            dirty = true,
        )
        database.dao().put(healthyNote)
        database.dao().putAssets(listOf(goodAsset))
        api.queueNote(workspace, healthyNote)
        api.queueAsset(workspace, goodAsset)

        client.sync(settings())

        assertFalse(database.dao().get(healthyNoteId)!!.dirty)
        assertFalse(database.dao().getAsset(goodAssetId)!!.dirty)
        assertNull(database.dao().apiOutboxItem("asset", goodAssetId))
        assertArrayEquals(goodBytes, webdav.files.getValue("notebook_backup/objects/${goodHash.take(2)}/$goodHash"))

        assertTrue(database.dao().getAsset(brokenAsset.id)!!.dirty)
        assertNotNull(database.dao().apiOutboxItem("asset", brokenAsset.id))
        assertEquals(listOf(brokenAsset.id), client.lastPushSkipped.map { it.entityId })
    }

    @Test
    fun `outbox push orders upserts parent first and deletes child first with createdAt tiebreak`() = runBlocking {
        val workspace = WebdavJournalProtocol.DEFAULT_WORKSPACE_ID
        fun row(id: String, type: String, op: String, createdAt: Long) = ApiSyncOutboxEntity(
            id = id,
            workspaceId = workspace,
            entityType = type,
            entityId = id,
            expectedVersion = 0L,
            operation = op,
            payloadJson = "{}",
            createdAt = createdAt,
        )
        val scrambled = listOf(
            row("del-notebook", "notebook", "delete", 1L),
            row("del-page", "page", "delete", 2L),
            row("del-asset", "asset", "delete", 3L),
            row("del-step", "task_step", "delete", 1L),
            row("up-revision", "revision", "upsert", 1L),
            row("up-asset", "asset", "upsert", 2L),
            row("up-doc", "document", "upsert", 1L),
            row("up-page", "page", "upsert", 10L),
            row("up-tag", "tag", "upsert", 20L),
            row("up-section", "section", "upsert", 30L),
            row("up-notebook", "notebook", "upsert", 40L),
        )
        scrambled.forEach { database.dao().putApiOutbox(it) }

        val expectedIds = listOf(
            "up-notebook",
            "up-section",
            "up-tag",
            "up-page",
            "up-doc",
            "up-revision",
            "up-asset",
            "del-step",
            "del-asset",
            "del-page",
            "del-notebook",
        )
        assertEquals(expectedIds, WebdavProtocolRules.sortOutboxForPush(scrambled).map { it.id })
        assertEquals(expectedIds, database.dao().apiOutbox(workspace, 50).map { it.id })
    }

    @Test
    fun `putObject verifies existing bytes and repairs equal length corruption`() = runBlocking {
        val body = "bandwidth-check-" + "y".repeat(3000)
        database.dao().put(note(body = body))
        client.sync(settings())
        val objectPath = webdav.files.keys.single { it.contains("/objects/") }
        val putsAfterSeed = webdav.objectPuts.size
        webdav.gets.clear()
        webdav.heads.clear()

        val edited = database.dao().get(noteId)!!.copy(body = body, dirty = true)
        database.dao().put(edited)
        api.queueNote(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID, edited)
        client.sync(settings())

        assertTrue(webdav.gets.contains(objectPath))
        assertEquals(putsAfterSeed, webdav.objectPuts.size)

        val original = webdav.files.getValue(objectPath).copyOf()
        webdav.files[objectPath] = ByteArray(original.size)
        webdav.gets.clear()
        val editedAgain = database.dao().get(noteId)!!.copy(body = body, dirty = true)
        database.dao().put(editedAgain)
        api.queueNote(WebdavJournalProtocol.DEFAULT_WORKSPACE_ID, editedAgain)
        client.sync(settings())

        assertTrue(webdav.gets.contains(objectPath))
        assertEquals(putsAfterSeed + 1, webdav.objectPuts.size)
        assertArrayEquals(original, webdav.files.getValue(objectPath))
    }

    @Test
    fun `warm pull caches peer head json when PROPFIND strong ETag matches`() = runBlocking {
        webdav.emitEtags = true
        val peer = "30000000-0000-4000-8000-000000000044"
        val line1 = """{"seq":1,"ts":"2026-08-04T00:00:00Z","op":"upsert","type":"tag","id":"tag-1","ver":0,"payload":{"id":"tag-1","name":"first","color":"blue","updatedAt":"2026-08-04T00:00:00Z"}}"""
        webdav.putJournal(peer, listOf(line1))
        val journal1Bytes = webdav.files.getValue("notebook_backup/journal/$peer.jsonl")
        webdav.putHead(peer, journal1Bytes.size, WebdavJournalProtocol.sha256(journal1Bytes), 1L)

        client.sync(settings())
        assertNotNull(database.dao().getTag("tag-1"))

        webdav.gets.clear()
        client.sync(settings())
        assertFalse(webdav.gets.any { it.endsWith("$peer.head.json") })
        assertFalse(webdav.gets.any { it.endsWith("$peer.jsonl") })

        val line2 = """{"seq":2,"ts":"2026-08-04T00:00:05Z","op":"upsert","type":"tag","id":"tag-2","ver":0,"payload":{"id":"tag-2","name":"second","color":"green","updatedAt":"2026-08-04T00:00:05Z"}}"""
        webdav.putJournal(peer, listOf(line1, line2))
        val journal2Bytes = webdav.files.getValue("notebook_backup/journal/$peer.jsonl")
        webdav.putHead(peer, journal2Bytes.size, WebdavJournalProtocol.sha256(journal2Bytes), 2L)

        client.sync(settings())
        assertNotNull(database.dao().getTag("tag-2"))
    }

    @Test
    fun `peer with head json and missing jsonl is reported as blocked JOURNAL_MISSING`() = runBlocking {
        val damagedPeer = "30000000-0000-4000-8000-000000000055"
        val healthyPeer = "30000000-0000-4000-8000-000000000056"
        webdav.putHead(damagedPeer, 128, "a".repeat(64), 4L)
        val tagLine = """{"seq":1,"ts":"2026-08-04T00:00:00Z","op":"upsert","type":"tag","id":"tag-healthy","ver":0,"payload":{"id":"tag-healthy","name":"ok","color":"orange","updatedAt":"2026-08-04T00:00:00Z"}}"""
        webdav.putJournal(healthyPeer, listOf(tagLine))
        val healthyBytes = webdav.files.getValue("notebook_backup/journal/$healthyPeer.jsonl")
        webdav.putHead(healthyPeer, healthyBytes.size, WebdavJournalProtocol.sha256(healthyBytes), 1L)

        client.sync(settings())

        assertNotNull(database.dao().getTag("tag-healthy"))
        val blocked = client.lastBlocked.single { it.deviceId == damagedPeer }
        assertEquals(WebdavBlockCode.JOURNAL_MISSING, blocked.code)
        assertEquals(4L, blocked.headLastSeq)
    }

    @Test
    fun `moving synced public note to private retracts remote cleartext for peers`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val secretMarker = "CLEARTEXT-BEFORE-LOCK"
        val stepId = "60000000-0000-4000-8000-000000000077"
        database.dao().put(note(title = "$secretMarker-title", body = "$secretMarker-body"))
        database.dao().putStep(TodoStepEntity(stepId, noteId, "$secretMarker-step"))
        client.sync(settings())
        assertTrue(webdav.journalText(deviceId)!!.contains(secretMarker))

        val peerDb = Room.inMemoryDatabaseBuilder(context, NotebookDatabase::class.java).allowMainThreadQueries().build()
        val unkeyedPeerDb = Room.inMemoryDatabaseBuilder(context, NotebookDatabase::class.java).allowMainThreadQueries().build()
        try {
            val peerPrefs = context.getSharedPreferences("webdav-peer-${UUID.randomUUID()}", Context.MODE_PRIVATE).apply {
                edit().putString("device", "00000000-0000-4000-8000-000000000002").apply()
            }
            val peerApi = ApiSyncClient(context, peerDb.dao(), allowInsecureHttp = true)
            val peerClient = WebdavSyncClient(context, peerDb.dao(), peerPrefs, peerApi, allowInsecureHttp = true)
            peerClient.sync(settings())
            assertNotNull(peerDb.dao().get(noteId))
            assertNotNull(peerDb.dao().getStep(stepId))

            val unkeyedPrefs = context.getSharedPreferences("webdav-peer-${UUID.randomUUID()}", Context.MODE_PRIVATE).apply {
                edit().putString("device", "00000000-0000-4000-8000-000000000003").apply()
            }
            val unkeyedApi = ApiSyncClient(context, unkeyedPeerDb.dao(), allowInsecureHttp = true)
            val unkeyedClient = WebdavSyncClient(context, unkeyedPeerDb.dao(), unkeyedPrefs, unkeyedApi, allowInsecureHttp = true)
            unkeyedClient.sync(settings())
            assertNotNull(unkeyedPeerDb.dao().get(noteId))

            // Move the synced public note into a private folder and sync WITH a privacy password:
            // Device A replaces cleartext with encrypted records; unkeyed peer retracts cleartext; keyed peer keeps decrypted private note.
            val privateFolderId = "50000000-0000-4000-8000-000000000077"
            database.dao().putFolder(FolderEntity(privateFolderId, "私密库", 0, "encryptedFolder"))
            val moved = database.dao().get(noteId)!!.copy(folderId = privateFolderId, folderName = "私密库", dirty = true)
            database.dao().put(moved)
            prefs.edit()
                .putString("encryptedNoteIds", "[\"$noteId\"]")
                .putString("encryptedMappings", "{\"$noteId\":\"$privateFolderId\"}")
                .apply()

            val keyedSettings = settings().copy(syncPassword = "correct-horse-battery-staple")
            client.sync(keyedSettings)

            assertFalse(webdav.journalText(deviceId)!!.contains(secretMarker))

            unkeyedClient.sync(settings())
            assertNull(unkeyedPeerDb.dao().get(noteId))
            assertNull(unkeyedPeerDb.dao().getStep(stepId))

            peerClient.sync(keyedSettings)
            assertEquals("$secretMarker-title", peerDb.dao().get(noteId)!!.title)
            assertTrue(PrivateNoteIndex(peerPrefs).snapshot().isPrivate(noteId))
        } finally {
            peerDb.close()
            unkeyedPeerDb.close()
        }
    }

    @Test
    fun `moving synced public note to local only private folder publishes public privacyRetraction deletes`() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val secretMarker = "LOCAL-ONLY-RETRACT"
        database.dao().put(note(title = "$secretMarker-title", body = "$secretMarker-body"))
        client.sync(settings())

        val peerDb = Room.inMemoryDatabaseBuilder(context, NotebookDatabase::class.java).allowMainThreadQueries().build()
        try {
            val peerPrefs = context.getSharedPreferences("webdav-peer-${UUID.randomUUID()}", Context.MODE_PRIVATE).apply {
                edit().putString("device", "00000000-0000-4000-8000-000000000004").apply()
            }
            val peerApi = ApiSyncClient(context, peerDb.dao(), allowInsecureHttp = true)
            val peerClient = WebdavSyncClient(context, peerDb.dao(), peerPrefs, peerApi, allowInsecureHttp = true)
            peerClient.sync(settings())
            assertNotNull(peerDb.dao().get(noteId))

            val privateFolderId = "50000000-0000-4000-8000-000000000088"
            database.dao().putFolder(FolderEntity(privateFolderId, "仅本机私密", 0, "encryptedFolder"))
            database.dao().put(database.dao().get(noteId)!!.copy(folderId = privateFolderId, folderName = "仅本机私密", dirty = true))
            prefs.edit()
                .putString("encryptedNoteIds", "[\"$noteId\"]")
                .putString("encryptedMappings", "{\"$noteId\":\"$privateFolderId\"}")
                .apply()

            client.sync(settings())

            val journal = webdav.journalText(deviceId)!!
            assertFalse(journal.contains(secretMarker))
            assertTrue(journal.contains("\"privacyRetraction\":true"))

            peerClient.sync(settings())
            assertNull(peerDb.dao().get(noteId))
        } finally {
            peerDb.close()
        }
    }
}
