package superagent.android.local.intent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.memory.candidate.MemoryStatementCanonical

/**
 * The bytes one work intent is signed over.
 *
 * The control plane builds the same tuple again with `JSON.stringify` and checks the signature
 * over exactly those bytes, so a single difference in the escaping would make every signature of
 * this device fail for a reason nobody could see. The expected texts below are the texts
 * `JSON.stringify` writes.
 */
class WorkIntentCanonicalTest {

    @Test
    fun theTupleIsTheTupleOfTheControlPlane() {
        val input = WorkIntentCanonical.input(
            nodeId = "node-a",
            installationId = "install-one",
            keyId = "key-one",
            intentId = "11111111-1111-4111-8111-111111111111",
            text = "请把周五的评审挪到下午三点",
            createdAt = "2026-12-04T10:00:00.000Z",
        )
        assertEquals(
            """[1,"superagent.control.work-intent.v1","node-a","install-one","key-one",""" +
                """"11111111-1111-4111-8111-111111111111","请把周五的评审挪到下午三点","2026-12-04T10:00:00.000Z"]""",
            input,
        )
    }

    @Test
    fun everyStringIsEscapedTheWayJsonStringifyEscapesIt() {
        val text = "请把\"周五\"\n的评审\t挪到下午"
        val input = WorkIntentCanonical.input(
            nodeId = "node-a",
            installationId = "install-one",
            keyId = "key-one",
            intentId = "11111111-1111-4111-8111-111111111111",
            text = text,
            createdAt = "2026-12-04T10:00:00.000Z",
        )
        assertEquals(
            """[1,"superagent.control.work-intent.v1","node-a","install-one","key-one",""" +
                """"11111111-1111-4111-8111-111111111111","请把\"周五\"\n的评审\t挪到下午",""" +
                """"2026-12-04T10:00:00.000Z"]""",
            input,
        )
        // A character outside the ascii range is written as it is, and so is a pair of surrogates that stands for one
        // character.
        assertTrue(WorkIntentCanonical.input("n", "i", "k", "u", "😀", "t").contains("\"😀\""))
        // A character below the space that the format does not name gets the long form with four hexadecimal digits.
        val control = "a" + 1.toChar() + "b"
        assertTrue(WorkIntentCanonical.input("n", "i", "k", "u", control, "t").contains("\"a\\u0001b\""))
        // A surrogate that stands for nothing on its own is escaped.
        assertTrue(WorkIntentCanonical.input("n", "i", "k", "u", "\uD800", "t").contains("\"\\ud800\""))
        // A backslash is escaped, so a separator can never be smuggled into a part.
        assertTrue(WorkIntentCanonical.input("n", "i", "k", "u", "a\\\",b", "t").contains("\"a\\\\\\\",b\""))
    }

    @Test
    fun theDomainIsNotTheDomainOfAMemoryStatement() {
        // A signature a person made to remember something is not a signature to hand words to the control plane.
        assertNotEquals(MemoryStatementCanonical.DOMAIN, WorkIntentCanonical.DOMAIN)
        assertEquals("superagent.control.work-intent.v1", WorkIntentCanonical.DOMAIN)
    }

    @Test
    fun everyFactOfTheIntentIsPartOfTheBytes() {
        val base = WorkIntentCanonical.input("node-a", "install-one", "key-one", "uuid", "话", "2026-12-04T10:00:00.000Z")
        // The node, the installation, the key, the UUID, the words and the instant: a signature of one of them is not a
        // signature of another one.
        assertNotEquals(base, WorkIntentCanonical.input("node-b", "install-one", "key-one", "uuid", "话", "2026-12-04T10:00:00.000Z"))
        assertNotEquals(base, WorkIntentCanonical.input("node-a", "install-two", "key-one", "uuid", "话", "2026-12-04T10:00:00.000Z"))
        assertNotEquals(base, WorkIntentCanonical.input("node-a", "install-one", "key-two", "uuid", "话", "2026-12-04T10:00:00.000Z"))
        assertNotEquals(base, WorkIntentCanonical.input("node-a", "install-one", "key-one", "other", "话", "2026-12-04T10:00:00.000Z"))
        assertNotEquals(base, WorkIntentCanonical.input("node-a", "install-one", "key-one", "uuid", "别的话", "2026-12-04T10:00:00.000Z"))
        assertNotEquals(base, WorkIntentCanonical.input("node-a", "install-one", "key-one", "uuid", "话", "2026-12-05T10:00:00.000Z"))
    }
}
