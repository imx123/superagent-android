package superagent.android.memory.downlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The local search of the approved memories.
 *
 * The index is built from the committed view of the cache, so a record that was taken away
 * is gone from the index in the same step that took it away from the cache, and a reader
 * only ever sees the records its own scopes allow.
 */
class ApprovedMemoryIndexTest {

    @Test
    fun aWordOfTheQueryFindsTheRecord() {
        val index = ApprovedMemoryIndex.build(
            listOf(
                record("mem_1", "这台机器用 pnpm 安装依赖", ApprovedMemoryScopeType.NODE_ENV, "node:phone"),
                record("mem_2", "我早上喝咖啡", ApprovedMemoryScopeType.USER_GLOBAL, "global"),
            ),
        )

        val hits = index.search("pnpm", ApprovedMemoryAccess.account(), 10)

        assertEquals(1, hits.size)
        assertEquals("mem_1", hits[0].memoryId)
        assertEquals(ApprovedMemoryScopeType.NODE_ENV, hits[0].scopeType)
        assertTrue(hits[0].excerpt.contains("pnpm"))
    }

    @Test
    fun twoChineseCharactersFindTheTextThatHoldsThem() {
        val index = ApprovedMemoryIndex.build(
            listOf(record("mem_1", "这个项目统一使用 pnpm 安装依赖", ApprovedMemoryScopeType.PROJECT, "project:p1")),
        )

        val hits = index.search("安装", ApprovedMemoryAccess.account(), 10)

        assertEquals(1, hits.size)
        assertEquals("mem_1", hits[0].memoryId)
    }

    @Test
    fun theScopesOfTheReaderAreAppliedBeforeTheLimit() {
        val index = ApprovedMemoryIndex.build(
            listOf(
                record("mem_project", "这个项目的事实", ApprovedMemoryScopeType.PROJECT, "project:other"),
                record("mem_machine", "别的机器的事实", ApprovedMemoryScopeType.NODE_ENV, "node:desktop"),
            ),
        )

        val access = ApprovedMemoryAccess.localTask("phone")
        val hits = index.search("事实", access, 10)

        // Neither the project of another work nor the machine of another device is read.
        assertTrue(hits.isEmpty())
    }

    @Test
    fun aRecordThatWasTakenAwayIsGoneFromTheIndex() {
        val before = ApprovedMemoryIndex.build(
            listOf(record("mem_1", "我早上喝咖啡", ApprovedMemoryScopeType.USER_GLOBAL, "global")),
        )
        assertEquals(1, before.search("咖啡", ApprovedMemoryAccess.account(), 10).size)

        val after = ApprovedMemoryIndex.build(emptyList())

        assertTrue(after.search("咖啡", ApprovedMemoryAccess.account(), 10).isEmpty())
        assertEquals(0, after.size)
    }

    @Test
    fun theResultCarriesAnExcerptAndNeverTheWholeText() {
        val long = "第一句。第二句。第三句。第四句。第五句。第六句。第七句。第八句。第九句。第十句。".repeat(5)
        val index = ApprovedMemoryIndex.build(
            listOf(record("mem_1", long, ApprovedMemoryScopeType.USER_GLOBAL, "global")),
        )

        val hits = index.search("第七句", ApprovedMemoryAccess.account(), 10)

        assertEquals(1, hits.size)
        assertTrue(hits[0].excerpt.length < long.length)
        assertTrue(hits[0].excerpt.contains("第七句"))
    }

    @Test
    fun theLimitOfTheResultIsHeld() {
        val index = ApprovedMemoryIndex.build(
            (1..5).map { number ->
                record("mem_$number", "同样的话 $number", ApprovedMemoryScopeType.USER_GLOBAL, "global")
            },
        )

        assertEquals(2, index.search("同样", ApprovedMemoryAccess.account(), 2).size)
        assertTrue(index.search("同样", ApprovedMemoryAccess.account(), 0).isEmpty())
    }

    @Test
    fun aQueryWithoutWordsFindsNothing() {
        val index = ApprovedMemoryIndex.build(
            listOf(record("mem_1", "我早上喝咖啡", ApprovedMemoryScopeType.USER_GLOBAL, "global")),
        )

        assertTrue(index.search("   ", ApprovedMemoryAccess.account(), 10).isEmpty())
        assertFalse(index.search("!!!", ApprovedMemoryAccess.account(), 10).any { it.memoryId == "mem_1" })
    }

    // ---------------------------------------------------------------- helpers

    /** One record of the cache. */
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
