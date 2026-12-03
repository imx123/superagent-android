package superagent.android.memory.downlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wire of the downlink, read against the answers the control plane writes.
 *
 * The checks hold the client to the closed schema of the contract: an answer that carries
 * something the contract does not know is refused instead of being read as a shorter
 * answer, and the request of the bodies carries the version of the view and the ids and
 * nothing else.
 */
class ApprovedMemoryWireTest {

    @Test
    fun aPageOfTheManifestIsRead() {
        val page = ApprovedMemoryWire.decodeManifestPage(
            page(
                entries = listOf(
                    entry("mem_1", "user_global", "global"),
                    entry("mem_2", "node_env", "node:phone"),
                ),
                nextAfter = "mem_2",
            ),
        )

        assertNotNull(page)
        assertEquals("snapshot-one", page!!.snapshot)
        assertEquals(2, page.entries.size)
        assertEquals("mem_1", page.entries[0].memoryId)
        assertEquals(ApprovedMemoryScopeType.USER_GLOBAL, page.entries[0].scopeType)
        assertEquals("global", page.entries[0].scopeId)
        assertEquals("mem_2", page.nextAfter)
    }

    @Test
    fun theLastPageNamesNoFurtherPage() {
        val page = ApprovedMemoryWire.decodeManifestPage(page(entries = listOf(entry("mem_1", "user_global", "global"))))

        assertNotNull(page)
        assertNull(page!!.nextAfter)
    }

    @Test
    fun anAnswerWithAScopeTheContractDoesNotHaveIsRefused() {
        val refused = ApprovedMemoryWire.decodeManifestPage(
            page(entries = listOf(entry("mem_1", "ticket", "ticket:t1"))),
        )

        assertNull(refused)
    }

    @Test
    fun anAnswerWithSomethingThatIsNotAFingerprintIsRefused() {
        val refused = ApprovedMemoryWire.decodeManifestPage(
            "{\"snapshot\":\"snapshot-one\",\"entries\":[" +
                "{\"memoryId\":\"mem_1\",\"fingerprint\":\"not-a-fingerprint\"," +
                "\"scopeType\":\"user_global\",\"scopeId\":\"global\"}]}",
        )

        assertNull(refused)
    }

    @Test
    fun anAnswerWithMoreEntriesThanTheContractAllowsIsRefused() {
        val many = (1..ApprovedMemoryWire.MAX_PAGE_ENTRIES + 1).map { index ->
            entry("mem_$index", "user_global", "global")
        }

        assertNull(ApprovedMemoryWire.decodeManifestPage(page(entries = many)))
    }

    @Test
    fun anAnswerWithoutAVersionOfTheViewIsRefused() {
        assertNull(ApprovedMemoryWire.decodeManifestPage("{\"entries\":[]}"))
        assertNull(ApprovedMemoryWire.decodeManifestPage("{\"snapshot\":\"\",\"entries\":[]}"))
    }

    @Test
    fun theRequestOfTheBodiesCarriesTheVersionAndTheIdsAndNothingElse() {
        val body = ApprovedMemoryWire.encodeBodiesRequest("snapshot-one", listOf("mem_1", "mem_2"))

        assertEquals("{\"snapshot\":\"snapshot-one\",\"memoryIds\":[\"mem_1\",\"mem_2\"]}", body)
        // A device may not smuggle a scope of its own making into the request.
        assertFalse(body.contains("scopeType"))
        assertFalse(body.contains("scopeId"))
    }

    @Test
    fun aBatchOfTheBodiesIsRead() {
        val batch = ApprovedMemoryWire.decodeBodies(
            "{\"snapshot\":\"snapshot-one\",\"records\":[" +
                "{\"memoryId\":\"mem_1\",\"fingerprint\":\"${FINGERPRINT}\",\"scopeType\":\"user_global\"," +
                "\"scopeId\":\"global\",\"content\":\"我早上喝咖啡\"}]}",
        )

        assertNotNull(batch)
        assertEquals("snapshot-one", batch!!.snapshot)
        assertEquals(1, batch.records.size)
        assertEquals("我早上喝咖啡", batch.records[0].content)
    }

    @Test
    fun theDigestOfTheBodyIsTakenOfTheNormalizedTextAndTheScope() {
        // The control plane hashes the normalized content, the scope type and the scope id,
        // separated by one space each, and takes the first thirty-two digits of the hex.
        assertEquals(
            "我早上喝咖啡 user_global global",
            ApprovedMemoryDigest.hashInput(
                "我早上喝咖啡",
                ApprovedMemoryScopeType.USER_GLOBAL,
                "global",
            ),
        )
        // The normalized text folds the whitespace and folds the case.
        assertEquals("这台机器用 pnpm", ApprovedMemoryDigest.normalize("  这台机器用   PNPM \n"))
        val fingerprint = ApprovedMemoryDigest.fingerprintOf(
            "  这台机器用   PNPM \n",
            ApprovedMemoryScopeType.NODE_ENV,
            "node:phone",
        )
        assertEquals(32, fingerprint.length)
        assertTrue(fingerprint.all { it in '0'..'9' || it in 'a'..'f' })
        // The very same text in another scope is another fact.
        assertFalse(
            fingerprint == ApprovedMemoryDigest.fingerprintOf(
                "  这台机器用   PNPM \n",
                ApprovedMemoryScopeType.NODE_ENV,
                "node:desktop",
            ),
        )
    }

    @Test
    fun theDigestOfTheBodyTellsTheBodyOfTheManifestApart() {
        val fingerprint = ApprovedMemoryDigest.fingerprintOf(
            "我早上喝咖啡",
            ApprovedMemoryScopeType.USER_GLOBAL,
            "global",
        )

        assertTrue(
            ApprovedMemoryDigest.matches(
                "我早上喝咖啡",
                fingerprint,
                ApprovedMemoryScopeType.USER_GLOBAL,
                "global",
            ),
        )
        assertFalse(
            ApprovedMemoryDigest.matches(
                "我早上喝绿茶",
                fingerprint,
                ApprovedMemoryScopeType.USER_GLOBAL,
                "global",
            ),
        )
    }

    @Test
    fun theOrderOfTheIdsIsTheOrderOfTheBytes() {
        assertTrue(ApprovedMemoryWire.compareIds("mem_1", "mem_2") < 0)
        assertTrue(ApprovedMemoryWire.compareIds("mem_2", "mem_1") > 0)
        assertEquals(0, ApprovedMemoryWire.compareIds("mem_1", "mem_1"))
        // The order of the characters of a string is not the order of the bytes.
        assertTrue(ApprovedMemoryWire.compareIds("a", "ä") < 0)
    }

    // ---------------------------------------------------------------- helpers

    /** One entry of the manifest, as the control plane writes it. */
    private fun entry(memoryId: String, scopeType: String, scopeId: String): String =
        "{\"memoryId\":\"$memoryId\",\"fingerprint\":\"$FINGERPRINT\"," +
            "\"scopeType\":\"$scopeType\",\"scopeId\":\"$scopeId\"}"

    /** One page of the manifest, as the control plane writes it. */
    private fun page(entries: List<String>, nextAfter: String? = null): String {
        val tail = if (nextAfter == null) "" else ",\"nextAfter\":\"$nextAfter\""
        return "{\"snapshot\":\"snapshot-one\",\"entries\":[${entries.joinToString(separator = ",")}]$tail}"
    }

    companion object {
        /** A fingerprint of thirty-two hexadecimal digits. */
        private const val FINGERPRINT = "0123456789abcdef0123456789abcdef"
    }
}
