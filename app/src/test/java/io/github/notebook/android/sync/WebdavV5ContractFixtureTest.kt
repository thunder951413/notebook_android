package io.github.notebook.android.sync

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets

/**
 * Kotlin conformance & Phase C bidirectional rehearsal runner for WebDAV v5
 * (`SyncContractFixtures/webdav-v5/` + Desktop <-> Android segmented dual-write),
 * ensuring byte-for-byte parity across TypeScript, Rust, and Android.
 */
class WebdavV5ContractFixtureTest {
    companion object {
        val NAMES = listOf(
            "layout-v5.json",
            "head-v5.json",
            "causal-v5.json",
            "pull-plan-v5.json",
            "fraction-v5.jsonl",
            "small-fraction-v5.jsonl",
            "legacy-android-v5.jsonl",
        )

        private const val DESKTOP_DEV = "11111111-2222-4333-8444-555555555555"
        private const val ANDROID_DEV = "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"

        fun fixtureText(name: String): String =
            requireNotNull(WebdavV5ContractFixtureTest::class.java.classLoader!!.getResourceAsStream("sync-contract/webdav-v5/$name")) { name }
                .use { it.readBytes().toString(Charsets.UTF_8) }

        fun fixture(name: String): JsonObject = JsonParser.parseString(fixtureText(name)).asJsonObject
    }

    private class InMemoryV5Store(override val rootPath: String = "notebook_backup") : WebdavV5RemoteStore {
        val files = LinkedHashMap<String, ByteArray>()
        val writeOrder = mutableListOf<String>()

        override fun listNames(path: String): List<String> {
            val prefix = "${path.trimEnd('/')}/"
            return files.keys
                .filter { it.startsWith(prefix) }
                .map { it.removePrefix(prefix).substringBefore('/') }
                .filter { it.isNotEmpty() }
                .distinct()
        }

        override fun getText(path: String, maxBytes: Int): String? =
            getBytes(path, maxBytes)?.toString(StandardCharsets.UTF_8)

        override fun getBytes(path: String, maxBytes: Int): ByteArray? {
            val bytes = files[path] ?: return null
            if (bytes.size > maxBytes) throw IOException("远端文件超过上限")
            return bytes.copyOf()
        }

        override fun putBytesWithParent(path: String, bytes: ByteArray) {
            files[path] = bytes.copyOf()
            writeOrder.add(path)
        }
    }

    private fun v4Row(
        seq: Long,
        type: String,
        id: String,
        op: String = "upsert",
        ver: Long = 0L,
        title: String = "",
        hash: String? = null,
    ): JsonObject = JsonObject().apply {
        addProperty("seq", seq)
        addProperty("ts", "2026-12-06T00:00:00.000Z")
        addProperty("op", op)
        addProperty("type", type)
        addProperty("id", id)
        addProperty("ver", ver)
        if (hash != null) addProperty("hash", hash)
        add("payload", JsonObject().apply { addProperty("title", title) })
    }

    private fun JsonObject.cases(key: String = "cases"): List<JsonObject> =
        getAsJsonArray(key).map { it.asJsonObject }

    private fun JsonObject.label(): String = (get("name") ?: get("root"))?.toString().orEmpty()
    private fun JsonArray.longs(): List<Long> = map { it.asLong }
    private fun JsonElement?.nullableString(): String? =
        if (this == null || isJsonNull) null else asString

    @Test
    fun `bundled v5 fixtures match desktop SyncContractFixtures copy`() {
        val canonical = listOf("../../SyncContractFixtures/webdav-v5", "../SyncContractFixtures/webdav-v5")
            .map(::File)
            .firstOrNull { it.isDirectory } ?: return
        for (name in NAMES) {
            assertEquals("$name drifted from ${canonical.path}", File(canonical, name).readText(), fixtureText(name))
        }
        assertEquals("v5 fixture set", NAMES.toSet(), canonical.list()!!.filter { it.endsWith(".json") || it.endsWith(".jsonl") }.toSet())
    }

    @Test
    fun `layout-v5`() {
        for (case in fixture("layout-v5.json").cases()) {
            val root = case["root"].asString
            val deviceId = case["deviceId"].asString
            val generation = case["generation"].asLong
            val firstSeq = case["firstSeq"].asLong
            val lastSeq = case["lastSeq"].asLong
            val snapshotLastSeq = case["snapshotLastSeq"].asLong
            val segmentSha = case["segmentSha256"].asString
            val snapshotSha = case["snapshotSha256"].asString
            val objectSha = case["objectSha256"].asString
            val quarantineFile = case["quarantineFile"].asString
            val expected = case["expected"].asJsonObject

            assertEquals(expected["protocolPath"].asString, WebdavV5Protocol.protocolManifestPath(root))
            assertEquals(expected["headPath"].asString, WebdavV5Protocol.deviceHeadPath(root, deviceId))
            assertEquals(
                expected["segmentPath"].asString,
                WebdavV5Protocol.segmentPath(root, deviceId, generation, firstSeq, lastSeq, segmentSha),
            )
            assertEquals(
                expected["snapshotPath"].asString,
                WebdavV5Protocol.snapshotPath(root, deviceId, generation, snapshotLastSeq, snapshotSha),
            )
            assertEquals(expected["objectPath"].asString, WebdavV5Protocol.objectPath(root, objectSha))
            assertEquals(expected["quarantinePath"].asString, WebdavV5Protocol.quarantinePath(root, quarantineFile))
        }
    }

    @Test
    fun `head-v5`() {
        val doc = fixture("head-v5.json")
        val deviceId = doc["deviceId"].asString
        for (case in doc.cases()) {
            val result = runCatching { WebdavV5Protocol.parseDeviceHead(case["text"].asString, deviceId) }
            if (!case["ok"].asBoolean) {
                assertTrue("${case.label()} should be rejected", result.isFailure)
                continue
            }
            val head = result.getOrThrow()
            assertEquals(case.label(), case["expectedLastSeq"].asLong, head.lastSeq)
            assertEquals(case.label(), case["expectedSegmentCount"].asInt, head.segments.size)
        }
    }

    @Test
    fun `causal-v5`() {
        val doc = fixture("causal-v5.json")
        val deviceId = doc["deviceId"].asString

        for (case in doc.cases("entryHashCases")) {
            fun hashVariant(variant: JsonObject): String = WebdavV5Protocol.computeEntryHash(
                operationId = variant["operationId"].asString,
                deviceId = variant["deviceId"].asString,
                type = variant["type"].asString,
                id = variant["id"].asString,
                op = variant["op"].asString,
                parent = WebdavV5Protocol.parseParentRef(variant["parent"]),
                payload = variant["payload"].asJsonObject,
                objectHash = variant["objectHash"].nullableString(),
            )
            val expected = case["expectedHash"].asString
            assertEquals("${case.label()} (variantA)", expected, hashVariant(case["variantA"].asJsonObject))
            assertEquals("${case.label()} (variantB)", expected, hashVariant(case["variantB"].asJsonObject))
        }

        for (case in doc.cases("segmentCases")) {
            val result = runCatching {
                WebdavV5Protocol.parseSegment(
                    text = case["text"].asString,
                    expectedDeviceId = deviceId,
                    expectedFirstSeq = case["firstSeq"].asLong,
                    expectedLastSeq = case["lastSeq"].asLong,
                )
            }
            if (!case["ok"].asBoolean) {
                assertTrue("${case.label()} should be rejected", result.isFailure)
                continue
            }
            val entries = result.getOrThrow()
            assertEquals(case.label(), case.getAsJsonArray("expectedSeqs").longs(), entries.map { it.seq })
        }

        for (case in doc.cases("causalCases")) {
            val relation = WebdavV5Protocol.classifyCausalRelation(
                localHeadEntryHash = case["localHeadHash"].nullableString(),
                incomingEntryHash = case["incomingHash"].asString,
                incomingParentHash = case["incomingParentHash"].nullableString(),
                knownAncestors = case.getAsJsonArray("knownAncestors").map { it.asString }.toSet(),
            )
            assertEquals(case.label(), case["expected"].asString, relation.wireName)
        }
    }

    @Test
    fun `pull-plan-v5 and snapshot thresholds and migration gates`() {
        val doc = fixture("pull-plan-v5.json")
        val headObj = doc["head"].asJsonObject
        val head = WebdavV5Protocol.parseDeviceHead(headObj.toString(), headObj["deviceId"].asString)

        for (case in doc.cases("pullCases")) {
            val plan = WebdavV5Protocol.planDevicePull(
                head = head,
                knownSeq = case["knownSeq"].asLong,
                cachedEtag = case["cachedEtag"].nullableString(),
                listedEtag = case["listedEtag"].nullableString(),
            )
            val expected = case["expected"].asJsonObject
            assertEquals(case.label(), expected["skipHeadFetch"].asBoolean, plan.skipHeadFetch)
            assertEquals(case.label(), expected["resetCursor"].asBoolean, plan.resetCursor)
            val expectedSnapSeq = expected["downloadSnapshotLastSeq"]?.takeUnless { it.isJsonNull }?.asLong
            assertEquals(case.label(), expectedSnapSeq, plan.downloadSnapshot?.lastSeq)
            assertEquals(
                case.label(),
                expected.getAsJsonArray("downloadSegmentFirstSeqs").longs(),
                plan.downloadSegments.map { it.firstSeq },
            )
        }

        for (case in doc.cases("snapshotTriggerCases")) {
            val count = case["segmentCount"].asInt
            val byteSize = case["segmentByteSize"].asLong
            val segments = (0 until count).map { idx ->
                WebdavV5Protocol.SegmentRefV5(
                    firstSeq = idx * 10L + 1L,
                    lastSeq = (idx + 1) * 10L,
                    path = "devices/${head.deviceId}/segments/1-${idx * 10 + 1}-${(idx + 1) * 10}-${"a".repeat(64)}.jsonl",
                    sha256 = "a".repeat(64),
                    byteSize = byteSize,
                )
            }
            val syntheticHead = WebdavV5Protocol.DeviceHeadV5(
                schemaVersion = 5L,
                deviceId = head.deviceId,
                generation = 1L,
                lastSeq = segments.lastOrNull()?.lastSeq ?: 0L,
                updatedAt = "2026-12-05T08:00:00.000Z",
                snapshot = null,
                segments = segments,
            )
            assertEquals(
                case.label(),
                case["expected"].asBoolean,
                WebdavV5Protocol.shouldCreateSnapshot(syntheticHead, case["serializedHeadBytes"].asInt),
            )
        }

        for (case in doc.cases("migrationGateCases")) {
            val manifest = WebdavV5Protocol.parseProtocolManifest(case["manifest"].asJsonObject.toString())
            assertEquals(
                case.label(),
                case["expectedCanWrite"].asBoolean,
                WebdavV5Protocol.canClientWriteRepository(manifest, case["clientSupportsV5Write"].asBoolean),
            )
        }
    }

    @Test
    fun `gzip snapshot round-trip preserves UTF-8 JSONL entries`() {
        val doc = fixture("causal-v5.json")
        val segmentText = doc.cases("segmentCases").first { it["ok"].asBoolean }["text"].asString
        val compressed = WebdavV5Protocol.encodeSnapshotGzip(segmentText)
        assertTrue(compressed.size > 16)
        val restored = WebdavV5Protocol.decodeSnapshotGzip(compressed)
        assertEquals(segmentText, restored)
        val entries = WebdavV5Protocol.parseSegment(restored, doc["deviceId"].asString, 1601L, 1630L)
        assertEquals(listOf(1601L, 1602L), entries.map { it.seq })
    }

    @Test
    fun `phase C bidirectional rehearsal between desktop and android dual-write peers`() {
        val store = InMemoryV5Store("notebook_backup")
        val objHash = "97523230b218b0c85f4d1fed0469d11889a0d38741aceeceebf5f9d850f84fdb"

        // 1. Desktop publishes two batches in dual-write mode
        val desktopBatch1 = listOf(
            v4Row(1L, "page", "p-1", ver = 0L, title = "桌面初稿"),
            v4Row(2L, "document", "p-1", ver = 0L, title = "正文块", hash = objHash),
        )
        val head1 = WebdavV5Protocol.publishDualWriteSegment(store, DESKTOP_DEV, desktopBatch1)
        assertEquals(1L, head1.generation)
        assertEquals(2L, head1.lastSeq)
        assertEquals(1, head1.segments.size)
        // Atomic commit order: segment written BEFORE head.json, then transition protocol.json seeded
        val segWriteIdx = store.writeOrder.indexOfFirst { it.contains("/segments/") }
        val headWriteIdx = store.writeOrder.indexOf("notebook_backup/devices/$DESKTOP_DEV/head.json")
        assertTrue("segment must be written before head.json", segWriteIdx in 0 until headWriteIdx)

        val desktopBatch2 = listOf(
            v4Row(3L, "page", "p-1", ver = 1L, title = "桌面二稿"),
            v4Row(4L, "page", "p-del", op = "delete", ver = 2L),
        )
        val head2 = WebdavV5Protocol.publishDualWriteSegment(store, DESKTOP_DEV, desktopBatch2)
        assertEquals(4L, head2.lastSeq)
        assertEquals(2, head2.segments.size)

        // Verify causal parent chaining across segment batches
        val seg2Text = store.getText("notebook_backup/${head2.segments[1].path}", WebdavV5Protocol.MAX_SEGMENT_BYTES)!!
        val seg2Entries = WebdavV5Protocol.parseSegment(seg2Text, DESKTOP_DEV, 3L, 4L)
        val seg1Text = store.getText("notebook_backup/${head2.segments[0].path}", WebdavV5Protocol.MAX_SEGMENT_BYTES)!!
        val seg1Entries = WebdavV5Protocol.parseSegment(seg1Text, DESKTOP_DEV, 1L, 2L)
        assertEquals(seg1Entries[0].entryHash, seg2Entries[0].parent?.entryHash)

        // 2. Android in Phase C read-only mode pulls unread Desktop v5 segments incrementally
        val pullFromZero = WebdavV5Protocol.pullV5Peers(store, knownSeqs = emptyMap(), v4MaxSeqs = emptyMap())
        assertEquals(listOf(DESKTOP_DEV), pullFromZero.v5DeviceIds)
        assertEquals(1, pullFromZero.peers.size)
        val pulledRows = pullFromZero.peers.single().entries
        assertEquals(listOf(1L, 2L, 3L, 4L), pulledRows.map { it.seq })
        assertEquals(1L, pulledRows[2].ver)
        assertEquals("桌面二稿", pulledRows[2].payload["title"].asString)
        assertFalse("\$v4Ver internal marker must be stripped on materialization", pulledRows[2].payload.has("\$v4Ver"))
        assertEquals(objHash, pulledRows[1].hash)

        // Incremental pull from cursor=2 downloads only segment 2 (seqs 3..4)
        val pullIncremental = WebdavV5Protocol.pullV5Peers(
            store,
            knownSeqs = mapOf(DESKTOP_DEV to 2L),
            v4MaxSeqs = emptyMap(),
        )
        assertEquals(listOf(3L, 4L), pullIncremental.peers.single().entries.map { it.seq })

        // Transition dedup: if v4 journal already covered up to seq 4, v5 pull skips duplicate work
        val pullDeduped = WebdavV5Protocol.pullV5Peers(
            store,
            knownSeqs = emptyMap(),
            v4MaxSeqs = mapOf(DESKTOP_DEV to 4L),
        )
        assertTrue(pullDeduped.peers.isEmpty())

        // 3. Android switches to dual-write and publishes its own edits; Desktop/Android status inspector sees both
        WebdavV5Protocol.publishDualWriteSegment(
            store,
            ANDROID_DEV,
            listOf(v4Row(1L, "page", "p-mobile", ver = 0L, title = "移动端随手记")),
        )
        store.putBytesWithParent("notebook_backup/journal/$ANDROID_DEV.jsonl", ByteArray(10))
        val status = WebdavV5Protocol.inspectRepository(store, WebdavV5RolloutMode.DUAL_WRITE)
        assertEquals(WebdavV5RolloutMode.DUAL_WRITE, status.mode)
        assertEquals(5L, status.manifestReadProtocol)
        assertEquals(4L, status.manifestWriteProtocol)
        assertEquals(1, status.v4DeviceCount)
        assertEquals(2, status.v5DeviceCount)
        assertTrue(status.canWriteV4)
    }

    @Test
    fun `snapshot auto-compaction migration parity audit and generation bump on reset`() {
        val store = InMemoryV5Store("notebook_backup")
        val allV4Rows = mutableListOf<JsonObject>()

        // Publish 64 small segments to trigger §7 SNAPSHOT_SEGMENT_COUNT_THRESHOLD (64)
        for (seq in 1L..64L) {
            val row = v4Row(
                seq = seq,
                type = if (seq == 64L) "revision" else "page",
                id = if (seq == 64L) "rev-1" else "p-${(seq - 1) % 5 + 1}",
                ver = seq - 1L,
                title = "版本-$seq",
            )
            allV4Rows.add(row)
            WebdavV5Protocol.publishDualWriteSegment(store, ANDROID_DEV, listOf(row))
        }

        val compactedHeadText = store.getText(WebdavV5Protocol.deviceHeadPath("notebook_backup", ANDROID_DEV), WebdavV5Protocol.MAX_HEAD_BYTES)!!
        val compactedHead = WebdavV5Protocol.parseDeviceHead(compactedHeadText, ANDROID_DEV)
        assertEquals(64L, compactedHead.lastSeq)
        assertTrue("segments must be compacted into gzip snapshot at 64 segments", compactedHead.snapshot != null)
        assertTrue("active segments list cleared after snapshot compaction", compactedHead.segments.isEmpty())

        // Fresh peer restores latest state from `.jsonl.gz` snapshot cleanly
        val restored = WebdavV5Protocol.pullV5Peers(store, knownSeqs = emptyMap(), v4MaxSeqs = emptyMap())
        val restoredEntries = restored.peers.single().entries
        // 5 unique pages (p-1..p-5) + 1 revision (rev-1) = 6 compacted entries
        assertEquals(6, restoredEntries.size)
        assertEquals(64L, restoredEntries.maxOf { it.seq })

        // Verify §11 migration baseline parity between compacted v4 and compacted v5
        val compactedV4 = WebdavProtocolRules.compact(allV4Rows.map { row ->
            WebdavJournalEntry(
                seq = row["seq"].asLong,
                ts = row["ts"].asString,
                op = row["op"].asString,
                type = row["type"].asString,
                id = row["id"].asString,
                ver = row["ver"].asLong,
                hash = null,
                payload = row["payload"].asJsonObject,
            )
        }).entries
        val snapBytes = store.getBytes("notebook_backup/${compactedHead.snapshot!!.path}", WebdavV5Protocol.MAX_SNAPSHOT_COMPRESSED_BYTES)!!
        val snapEntries = WebdavV5Protocol.parseSegment(
            WebdavV5Protocol.decodeSnapshotGzip(snapBytes),
            ANDROID_DEV,
            1L,
            64L,
        )
        val audit = WebdavV5Protocol.verifyV4ToV5MigrationBaseline(
            v4Journals = mapOf(ANDROID_DEV to compactedV4),
            v5EntriesByDevice = mapOf(ANDROID_DEV to snapEntries),
        )
        assertTrue("migration audit mismatches: ${audit.mismatches}", audit.ok)
        assertEquals(5, audit.stateEntityCount)
        assertEquals(0, audit.tombstoneCount)
        assertEquals(1, audit.revisionCount)
        assertEquals(audit.v4Fingerprint, audit.v5BaselineSha256)

        // Simulate sequence reset/rebuild restarting at seq=1 -> bumps generation to 2
        val resetHead = WebdavV5Protocol.publishDualWriteSegment(
            store,
            ANDROID_DEV,
            listOf(v4Row(1L, "page", "p-fresh", ver = 0L, title = "重建基线")),
        )
        assertEquals(2L, resetHead.generation)
        assertEquals(1L, resetHead.lastSeq)
        assertNull(resetHead.snapshot)

        // Peer with stale cursor=64 detects resetCursor=true and re-reads generation 2
        val afterReset = WebdavV5Protocol.pullV5Peers(store, knownSeqs = mapOf(ANDROID_DEV to 64L), v4MaxSeqs = emptyMap())
        assertTrue(afterReset.peers.single().resetCursor)
        assertEquals(listOf("p-fresh"), afterReset.peers.single().entries.map { it.id })
    }

    @Test
    fun `writeProtocol 5 anti-fork gate blocks read-only clients and allows dual-write clients`() {
        val store = InMemoryV5Store("notebook_backup")
        val manifest = WebdavV5Protocol.ProtocolManifestV5(
            readProtocol = 5L,
            writeProtocol = 5L,
            migrationId = "mig-2026-12-06",
            updatedAt = "2026-12-06T00:00:00.000Z",
        )
        store.putBytesWithParent(
            WebdavV5Protocol.protocolManifestPath("notebook_backup"),
            WebdavV5Protocol.serializeProtocolManifest(manifest).toByteArray(StandardCharsets.UTF_8),
        )

        assertTrue(runCatching { WebdavV5Protocol.enforceWriteGate(store, WebdavV5RolloutMode.OFF) }.isFailure)
        val blockedResult = runCatching {
            WebdavV5Protocol.enforceWriteGate(store, WebdavV5RolloutMode.READ_ONLY)
        }
        assertTrue("read-only mode must be blocked when writeProtocol=5", blockedResult.isFailure)
        assertTrue(blockedResult.exceptionOrNull()!!.message!!.contains("writeProtocol=5"))

        // Dual-write mode supports v5 writes and passes the gate
        WebdavV5Protocol.enforceWriteGate(store, WebdavV5RolloutMode.DUAL_WRITE)

        val status = WebdavV5Protocol.inspectRepository(store, WebdavV5RolloutMode.READ_ONLY)
        assertFalse(status.canWriteV4)
        assertEquals("mig-2026-12-06", status.migrationId)
    }

    @Test
    fun missingSegmentPreservesHeadAndRetryRestoresEveryPage() {
        val store = InMemoryV5Store()
        for (i in 1L..63L) WebdavV5Protocol.publishDualWriteSegment(store, ANDROID_DEV, listOf(v4Row(i, "page", "p-$i")))
        val path = store.files.keys.first { it.contains("/segments/") }
        val headPath = WebdavV5Protocol.deviceHeadPath(store.rootPath, ANDROID_DEV)
        val old = store.files.getValue(headPath).copyOf()
        val saved = store.files.remove(path)!!
        val result = runCatching { WebdavV5Protocol.publishDualWriteSegment(store, ANDROID_DEV, listOf(v4Row(64L,"page","p-64"))) }
        store.files[path] = saved
        assertTrue(result.isFailure)
        assertTrue(old.contentEquals(store.files.getValue(headPath)))
        WebdavV5Protocol.publishDualWriteSegment(store, ANDROID_DEV, listOf(v4Row(64L,"page","p-64")))
        val restored = WebdavV5Protocol.pullV5Peers(store, emptyMap(), emptyMap()).peers.single().entries
        assertEquals(64, restored.size)
    }

    @Test
    fun readingPositionsUseCrossPlatformHashesAndAcceptLegacyAndroid() {
        WebdavV5Protocol.parseSegment(fixtureText("legacy-android-v5.jsonl"), ANDROID_DEV, 1L, 1L)
        for (fraction in listOf(0.25, 0.0001)) {
            val entry = v4Row(1L,"reading_position","p-1")
            entry.getAsJsonObject("payload").addProperty("viewportOffsetFraction",fraction)
            val text = WebdavV5Protocol.buildSegmentFromV4Entries(ANDROID_DEV,1L,listOf(entry))!!.jsonlText
            WebdavV5Protocol.parseSegment(text, ANDROID_DEV, 1L, 1L)
            assertEquals(fixtureText(if (fraction == 0.25) "fraction-v5.jsonl" else "small-fraction-v5.jsonl"), text)
            WebdavV5Protocol.parseSegment(text.replace("1.0E-4", "0.0001"), ANDROID_DEV, 1L, 1L)
        }
    }
}
