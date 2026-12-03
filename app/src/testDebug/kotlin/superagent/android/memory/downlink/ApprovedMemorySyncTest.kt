package superagent.android.memory.downlink

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The round of the downlink, driven against a control plane of a test.
 *
 * The checks hold the round to what the contract of ADR-A03 says:
 *
 * - a whole round stores every record of the manifest, with the id and the fingerprint the
 *   manifest named;
 * - a record whose fingerprint did not change is not asked for again;
 * - a record the control plane took away is gone from the cache and from the index;
 * - an empty manifest purges the cache instead of leaving an empty view behind;
 * - a view that changed in the middle of the round makes the client read the whole
 *   manifest again;
 * - a round that breaks halfway keeps the last whole view of the cache;
 * - a body whose digest does not match, a body of another scope and a record that was
 *   never asked for are never written;
 * - the cache survives the restart of the process and it never leaves the partition of its
 *   account.
 */
class ApprovedMemorySyncTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    @Test
    fun aWholeRoundStoresEveryRecordOfTheManifest() {
        val plane = FakeApprovedMemoryTransport()
        plane.put("mem_1", "这台机器用 pnpm", ApprovedMemoryScopeType.NODE_ENV, "node:phone")
        plane.put("mem_2", "我早上喝咖啡", ApprovedMemoryScopeType.USER_GLOBAL, "global")
        val store = store("whole-round")
        val sync = ApprovedMemorySync("phone", store, plane)

        try {
            val result = sync.syncNow()

            assertTrue(result.ok)
            assertEquals(2, result.records)
            assertEquals(2, result.downloaded)
            assertEquals(0, result.removed)
            val records = store.records()
            assertEquals(listOf("mem_1", "mem_2"), records.map { it.memoryId })
            assertEquals("这台机器用 pnpm", records[0].content)
            // The record keeps the id and the fingerprint of the manifest.
            assertEquals(plane.fingerprintOf("mem_1"), records[0].fingerprint)
            assertEquals("node:phone", records[0].scopeId)
            assertEquals("global", records[1].scopeId)
        } finally {
            sync.close()
        }
    }

    @Test
    fun aRecordWhoseFingerprintDidNotChangeIsNotDownloadedAgain() {
        val plane = FakeApprovedMemoryTransport()
        plane.put("mem_1", "这台机器用 pnpm", ApprovedMemoryScopeType.NODE_ENV, "node:phone")
        val store = store("unchanged")
        val sync = ApprovedMemorySync("phone", store, plane)

        try {
            assertTrue(sync.syncNow().ok)
            val bodiesBefore = plane.bodyCalls

            val result = sync.syncNow()

            assertTrue(result.ok)
            assertEquals(1, result.records)
            // The body was already here and its fingerprint did not change.
            assertEquals(0, plane.bodyCalls - bodiesBefore)
        } finally {
            sync.close()
        }
    }

    @Test
    fun aRecordThatIsNotInTheManifestAnyMoreIsGoneFromTheCacheAndFromTheIndex() {
        val plane = FakeApprovedMemoryTransport()
        plane.put("mem_1", "这台机器用 pnpm", ApprovedMemoryScopeType.NODE_ENV, "node:phone")
        plane.put("mem_2", "我早上喝咖啡", ApprovedMemoryScopeType.USER_GLOBAL, "global")
        val store = store("withdrawn")
        val sync = ApprovedMemorySync("phone", store, plane)

        try {
            assertTrue(sync.syncNow().ok)
            assertEquals(2, store.records().size)

            // The person deleted one memory for good.
            plane.remove("mem_2")
            val result = sync.syncNow()

            assertTrue(result.ok)
            assertEquals(1, result.records)
            assertEquals(1, result.removed)
            assertEquals(listOf("mem_1"), store.records().map { it.memoryId })
            // The index of the cache follows the deletion in the same step.
            val hits = store.index().search("咖啡", ApprovedMemoryAccess.account(), 10)
            assertTrue(hits.isEmpty())
            // And nothing of it is left on the disk.
            val body = File(store.directory, ApprovedMemoryStore.VIEW_FILE_NAME).readText(Charsets.UTF_8)
            assertFalse(body.contains("我早上喝咖啡"))
            assertFalse(body.contains("mem_2"))
        } finally {
            sync.close()
        }
    }

    @Test
    fun anEmptyManifestPurgesTheCacheOfTheAccount() {
        val plane = FakeApprovedMemoryTransport()
        plane.put("mem_1", "这台机器用 pnpm", ApprovedMemoryScopeType.NODE_ENV, "node:phone")
        val store = store("purged")
        val sync = ApprovedMemorySync("phone", store, plane)

        try {
            assertTrue(sync.syncNow().ok)
            assertTrue(File(store.directory, ApprovedMemoryStore.VIEW_FILE_NAME).exists())

            plane.clear()
            val result = sync.syncNow()

            assertTrue(result.ok)
            assertEquals(0, result.records)
            assertEquals(1, result.removed)
            // The whole list is empty, so the local copy of the account is gone from the disk.
            assertFalse(File(store.directory, ApprovedMemoryStore.VIEW_FILE_NAME).exists())
            assertTrue(store.records().isEmpty())
        } finally {
            sync.close()
        }
    }

    @Test
    fun aViewThatChangedInTheMiddleOfTheRoundMakesTheClientReadTheWholeManifestAgain() {
        val plane = FakeApprovedMemoryTransport()
        plane.put("mem_1", "这台机器用 pnpm", ApprovedMemoryScopeType.NODE_ENV, "node:phone")
        val store = store("changed")
        val sync = ApprovedMemorySync("phone", store, plane)

        try {
            plane.changeTheViewOnTheNextBodyCall = true
            val result = sync.syncNow()

            assertTrue(result.ok)
            // The manifest was read twice: the round started again with the whole list.
            assertEquals(2, plane.manifestCalls)
            assertEquals(1, store.records().size)
        } finally {
            sync.close()
        }
    }

    @Test
    fun aManifestThatBreaksInTheMiddleKeepsTheLastWholeViewOfTheCache() {
        val plane = FakeApprovedMemoryTransport()
        plane.pageSize = 1
        plane.put("mem_1", "第一件事", ApprovedMemoryScopeType.NODE_ENV, "node:phone")
        plane.put("mem_2", "第二件事", ApprovedMemoryScopeType.NODE_ENV, "node:phone")
        val store = store("half-page")
        val sync = ApprovedMemorySync("phone", store, plane)

        try {
            assertTrue(sync.syncNow().ok)
            assertEquals(2, store.records().size)

            // The second page of the next round never arrives.
            plane.failingManifestPage = plane.manifestCalls + 2
            val result = sync.syncNow()

            assertFalse(result.ok)
            assertEquals(ApprovedMemorySync.CODE_UNREACHABLE, result.code)
            // The cache still holds the last whole view and nothing else.
            assertEquals(2, store.records().size)
            assertEquals(listOf("mem_1", "mem_2"), store.records().map { it.memoryId })
        } finally {
            sync.close()
        }
    }

    @Test
    fun aBodyWhoseDigestDoesNotMatchIsNeverWritten() {
        val plane = FakeApprovedMemoryTransport()
        plane.put("mem_1", "这台机器用 pnpm", ApprovedMemoryScopeType.NODE_ENV, "node:phone")
        val store = store("tampered")
        val sync = ApprovedMemorySync("phone", store, plane)

        try {
            plane.bodyAnswer = { _ ->
                ApprovedMemoryAnswer.Ok(
                    ApprovedMemoryBodyBatch(
                        snapshot = plane.snapshot,
                        records = listOf(
                            ApprovedMemoryBodyRecord(
                                memoryId = "mem_1",
                                fingerprint = plane.fingerprintOf("mem_1"),
                                scopeType = ApprovedMemoryScopeType.NODE_ENV,
                                scopeId = "node:phone",
                                content = "被换过的正文",
                            ),
                        ),
                    ),
                )
            }
            val result = sync.syncNow()

            assertFalse(result.ok)
            assertEquals(ApprovedMemorySync.CODE_PROTOCOL, result.code)
            assertTrue(store.records().isEmpty())
        } finally {
            sync.close()
        }
    }

    @Test
    fun aRecordThatWasNeverAskedForIsNeverWritten() {
        val plane = FakeApprovedMemoryTransport()
        plane.put("mem_1", "这台机器用 pnpm", ApprovedMemoryScopeType.NODE_ENV, "node:phone")
        val store = store("unknown-record")
        val sync = ApprovedMemorySync("phone", store, plane)

        try {
            plane.bodyAnswer = { _ ->
                ApprovedMemoryAnswer.Ok(
                    ApprovedMemoryBodyBatch(
                        snapshot = plane.snapshot,
                        records = listOf(
                            ApprovedMemoryBodyRecord(
                                memoryId = "mem_other",
                                fingerprint = "0".repeat(32),
                                scopeType = ApprovedMemoryScopeType.NODE_ENV,
                                scopeId = "node:phone",
                                content = "别人的正文",
                            ),
                        ),
                    ),
                )
            }
            val result = sync.syncNow()

            assertFalse(result.ok)
            assertEquals(ApprovedMemorySync.CODE_PROTOCOL, result.code)
            assertTrue(store.records().isEmpty())
        } finally {
            sync.close()
        }
    }

    @Test
    fun aManifestThatNamesTheSameRecordTwiceIsRefused() {
        val plane = FakeApprovedMemoryTransport()
        plane.put("mem_1", "这台机器用 pnpm", ApprovedMemoryScopeType.NODE_ENV, "node:phone")
        val store = store("duplicate")
        val sync = ApprovedMemorySync("phone", store, plane)

        try {
            plane.manifestAnswer = { _, _ ->
                val entry = ApprovedMemoryManifestEntry(
                    memoryId = "mem_1",
                    fingerprint = plane.fingerprintOf("mem_1"),
                    scopeType = ApprovedMemoryScopeType.NODE_ENV,
                    scopeId = "node:phone",
                )
                ApprovedMemoryAnswer.Ok(
                    ApprovedMemoryManifestPage(plane.snapshot, listOf(entry, entry), null),
                )
            }
            val result = sync.syncNow()

            assertFalse(result.ok)
            assertEquals(ApprovedMemorySync.CODE_PROTOCOL, result.code)
            assertTrue(store.records().isEmpty())
        } finally {
            sync.close()
        }
    }

    @Test
    fun theCacheSurvivesTheRestartOfTheProcess() {
        val plane = FakeApprovedMemoryTransport()
        plane.put("mem_1", "这台机器用 pnpm", ApprovedMemoryScopeType.NODE_ENV, "node:phone")
        val directory = folder.newFolder("restarted")
        val sync = ApprovedMemorySync("phone", ApprovedMemoryStore(directory), plane)

        try {
            assertTrue(sync.syncNow().ok)
        } finally {
            sync.close()
        }

        // The process comes back and opens the very same partition.
        val reopened = ApprovedMemoryStore(directory)
        val records = reopened.records()
        assertEquals(1, records.size)
        assertEquals("mem_1", records[0].memoryId)
        assertEquals("这台机器用 pnpm", records[0].content)
        assertEquals(plane.fingerprintOf("mem_1"), records[0].fingerprint)
    }

    @Test
    fun theLocalTaskReadsTheFactsOfTheUserAndOfThisDeviceOnly() {
        val plane = FakeApprovedMemoryTransport()
        plane.put("mem_global", "我早上喝咖啡", ApprovedMemoryScopeType.USER_GLOBAL, "global")
        plane.put("mem_device", "这台机器用 pnpm", ApprovedMemoryScopeType.NODE_ENV, "node:phone")
        plane.put("mem_other", "别的项目的事实", ApprovedMemoryScopeType.PROJECT, "project:other")
        val store = store("scopes")
        val sync = ApprovedMemorySync("phone", store, plane)

        try {
            assertTrue(sync.syncNow().ok)
            val account = ApprovedMemoryAccess.account()
            val local = ApprovedMemoryAccess.localTask("phone")

            // The screen of the user reads what the control plane gave this device.
            assertTrue(store.index().search("事实", account, 10).any { it.memoryId == "mem_other" })
            // The daily task of this device does not read the fact of another project.
            assertTrue(store.index().search("事实", local, 10).none { it.memoryId == "mem_other" })
            // It reads the facts of the user and the facts of this device.
            assertTrue(store.index().search("咖啡", local, 10).any { it.memoryId == "mem_global" })
            assertTrue(store.index().search("pnpm", local, 10).any { it.memoryId == "mem_device" })
        } finally {
            sync.close()
        }
    }

    // ---------------------------------------------------------------- helpers

    /** A cache of its own, so the tests never share a partition. */
    private fun store(name: String): ApprovedMemoryStore = ApprovedMemoryStore(folder.newFolder(name))
}
