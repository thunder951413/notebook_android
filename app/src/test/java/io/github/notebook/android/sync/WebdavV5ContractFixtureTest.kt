package io.github.notebook.android.sync

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Kotlin conformance runner for the shared WebDAV v5 segmented causal sync
 * fixtures (`SyncContractFixtures/webdav-v5/`), ensuring byte-for-byte parity
 * across TypeScript (`@notebook/sync-contract`), Rust (`notebook-sync`), and Android.
 */
class WebdavV5ContractFixtureTest {
    companion object {
        val NAMES = listOf(
            "layout-v5.json",
            "head-v5.json",
            "causal-v5.json",
            "pull-plan-v5.json",
        )

        fun fixtureText(name: String): String =
            requireNotNull(WebdavV5ContractFixtureTest::class.java.classLoader!!.getResourceAsStream("sync-contract/webdav-v5/$name")) { name }
                .use { it.readBytes().toString(Charsets.UTF_8) }

        fun fixture(name: String): JsonObject = JsonParser.parseString(fixtureText(name)).asJsonObject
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
        assertEquals("v5 fixture set", NAMES.toSet(), canonical.list()!!.filter { it.endsWith(".json") }.toSet())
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
}
