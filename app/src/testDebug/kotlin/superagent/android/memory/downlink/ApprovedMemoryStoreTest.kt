package superagent.android.memory.downlink

import java.io.File
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The durable cache of the approved memories, checked on the disk.
 *
 * The checks read the real files of the cache, so the whole view of an account, the purge
 * of an empty list, the partition of two accounts and the rule that only one writer writes
 * a partition are checked on the disk and not in a variable.
 */
class ApprovedMemoryStoreTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    @Test
    fun theWholeViewIsWrittenInOneStepAndReadBack() {
        val store = ApprovedMemoryStore(folder.newFolder("written"))
        val token = store.claim()

        val committed = store.commit(
            "snapshot-one",
            listOf(
                record("mem_1", "这台机器用 pnpm", ApprovedMemoryScopeType.NODE_ENV, "node:phone"),
                record("mem_2", "我早上喝咖啡", ApprovedMemoryScopeType.USER_GLOBAL, "global"),
            ),
            token,
        )

        assertTrue(committed)
        val view = store.view()
        assertEquals("snapshot-one", view.snapshot)
        assertEquals(listOf("mem_1", "mem_2"), view.records.map { it.memoryId })
        assertEquals("这台机器用 pnpm", view.records[0].content)
        // The staging file of the write is gone, so nothing of the write waits on the disk.
        assertFalse(File(store.directory, ApprovedMemoryStore.VIEW_FILE_NAME + ".staging").exists())
    }

    @Test
    fun anEmptyViewPurgesTheFileOfTheCache() {
        val store = ApprovedMemoryStore(folder.newFolder("purged"))
        val token = store.claim()
        store.commit("snapshot-one", listOf(record("mem_1", "一件事", ApprovedMemoryScopeType.USER_GLOBAL, "global")), token)
        val file = File(store.directory, ApprovedMemoryStore.VIEW_FILE_NAME)
        assertTrue(file.exists())

        assertTrue(store.commit("snapshot-two", emptyList(), token))

        // The complete list without a record takes the local copy of the account away.
        assertFalse(file.exists())
        assertTrue(store.records().isEmpty())
    }

    @Test
    fun aRecordThatWasTakenAwayLeavesNothingBehind() {
        val store = ApprovedMemoryStore(folder.newFolder("withdrawn"))
        val token = store.claim()
        store.commit("snapshot-one", listOf(record("mem_1", "秘密的一句话", ApprovedMemoryScopeType.USER_GLOBAL, "global")), token)

        store.commit("snapshot-two", emptyList(), token)

        val body = File(store.directory, ApprovedMemoryStore.VIEW_FILE_NAME).let {
            if (it.exists()) it.readText(StandardCharsets.UTF_8) else ""
        }
        assertFalse(body.contains("秘密的一句话"))
        assertFalse(body.contains("mem_1"))
    }

    @Test
    fun twoAccountsOfTwoDeploymentsNeverShareACache() {
        val first = ApprovedMemoryStore.partition("https://one.example.test", "phone")
        val second = ApprovedMemoryStore.partition("https://one.example.test", "phone-two")
        val third = ApprovedMemoryStore.partition("https://two.example.test", "phone")

        assertNotEquals(first, second)
        assertNotEquals(first, third)
        assertEquals(first, ApprovedMemoryStore.partition("https://one.example.test", "phone"))
    }

    @Test
    fun anOlderWriterCannotWriteOverTheNewerView() {
        val directory = folder.newFolder("one-writer")
        val older = ApprovedMemoryStore(directory)
        val olderToken = older.claim()
        val newer = ApprovedMemoryStore(directory)
        val newerToken = newer.claim()

        // The newer writer took the partition away, so the older one may not write.
        assertFalse(older.holds(olderToken))
        assertFalse(older.commit("snapshot-old", listOf(record("mem_old", "旧的话", ApprovedMemoryScopeType.USER_GLOBAL, "global")), olderToken))
        assertTrue(newer.commit("snapshot-new", listOf(record("mem_new", "新的话", ApprovedMemoryScopeType.USER_GLOBAL, "global")), newerToken))

        val records = newer.records()
        assertEquals(1, records.size)
        assertEquals("mem_new", records[0].memoryId)
    }

    @Test
    fun aFileThatCannotBeReadIsAnEmptyView() {
        val directory = folder.newFolder("damaged")
        File(directory, ApprovedMemoryStore.VIEW_FILE_NAME).writeText("{ this is not a view", StandardCharsets.UTF_8)

        val store = ApprovedMemoryStore(directory)

        assertTrue(store.records().isEmpty())
        // The cache still works: a whole round writes a whole view over it.
        val token = store.claim()
        assertTrue(store.commit("snapshot-one", listOf(record("mem_1", "一件事", ApprovedMemoryScopeType.USER_GLOBAL, "global")), token))
        assertEquals(1, store.records().size)
    }

    @Test
    fun theCacheHoldsNothingButTheApprovedRecords() {
        val store = ApprovedMemoryStore(folder.newFolder("only-approved"))
        val token = store.claim()
        store.commit("snapshot-one", listOf(record("mem_1", "一件已审核的事", ApprovedMemoryScopeType.USER_GLOBAL, "global")), token)

        val body = File(store.directory, ApprovedMemoryStore.VIEW_FILE_NAME).readText(StandardCharsets.UTF_8)

        // The view carries the record and nothing else: no state of the review, no source of
        // the trust and no candidate.
        assertTrue(body.contains("mem_1"))
        assertFalse(body.contains("candidate"))
        assertFalse(body.contains("provisional"))
        assertFalse(body.contains("sourceTrust"))
        assertFalse(body.contains("status"))
    }

    // ---------------------------------------------------------------- helpers

    /** One record of the cache, with the fingerprint the control plane named for it. */
    private fun record(
        memoryId: String,
        content: String,
        scopeType: ApprovedMemoryScopeType,
        scopeId: String,
    ): ApprovedMemoryRecord = ApprovedMemoryRecord(
        memoryId = memoryId,
        fingerprint = ApprovedMemoryDigest.fingerprintOf(content, scopeType, scopeId),
        scopeType = scopeType,
        scopeId = scopeId,
        content = content,
    )
}
