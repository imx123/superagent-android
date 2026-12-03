package superagent.android.memory.candidate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The bytes one statement is signed over, checked against the form of the control plane.
 *
 * The control plane builds the tuple again and checks the signature over exactly those bytes,
 * so a single difference in the escaping - a form feed written with its short form instead of
 * the long one, a lone surrogate written raw instead of escaped - would make every signature of
 * this device fail for a reason nobody could see. The expectations below are the text of the
 * control plane, written out by hand.
 *
 * The control characters of the text are written as their code points, so the source of this
 * test holds no invisible character.
 */
class MemoryStatementCanonicalTest {

    @Test
    fun theBytesAreTheTupleTheControlPlaneBuilds() {
        val input = MemoryStatementCanonical.input(
            nodeId = "node-a",
            installationId = "install-one",
            keyId = "key-one",
            intentId = "mem-one",
            scopeType = "user_global",
            scopeId = "global",
            content = "我喜欢用中文写代码。",
        )

        assertEquals(
            "[1,\"superagent.memory.user-statement.v1\",\"node-a\",\"install-one\",\"key-one\"," +
                "\"mem-one\",\"user_global\",\"global\",\"我喜欢用中文写代码。\"]",
            input,
        )
    }

    @Test
    fun theQuotationAndTheBackslashAreEscaped() {
        val input = MemoryStatementCanonical.input(
            nodeId = "node-a",
            installationId = "install-one",
            keyId = "key-one",
            intentId = "mem-one",
            scopeType = "user_global",
            scopeId = "global",
            content = "他说\"好\"\\真的",
        )

        assertEquals(
            "[1,\"superagent.memory.user-statement.v1\",\"node-a\",\"install-one\",\"key-one\"," +
                "\"mem-one\",\"user_global\",\"global\",\"他说\\\"好\\\"\\\\真的\"]",
            input,
        )
    }

    @Test
    fun theShortFormsOfTheControlCharactersAreUsed() {
        val content = String(
            charArrayOf(0x08.toChar(), 0x0c.toChar(), 0x09.toChar(), 0x0a.toChar(), 0x0d.toChar()),
        )
        val input = MemoryStatementCanonical.input(
            nodeId = "node-a",
            installationId = "install-one",
            keyId = "key-one",
            intentId = "mem-one",
            scopeType = "user_global",
            scopeId = "global",
            content = content,
        )

        assertEquals(
            "[1,\"superagent.memory.user-statement.v1\",\"node-a\",\"install-one\",\"key-one\"," +
                "\"mem-one\",\"user_global\",\"global\",\"\\b\\f\\t\\n\\r\"]",
            input,
        )
    }

    @Test
    fun theOtherControlCharactersAreWrittenAsSixBytes() {
        val content = String(charArrayOf('a', 0x01.toChar(), 'b'))
        val input = MemoryStatementCanonical.input(
            nodeId = "node-a",
            installationId = "install-one",
            keyId = "key-one",
            intentId = "mem-one",
            scopeType = "user_global",
            scopeId = "global",
            content = content,
        )

        assertEquals(
            "[1,\"superagent.memory.user-statement.v1\",\"node-a\",\"install-one\",\"key-one\"," +
                "\"mem-one\",\"user_global\",\"global\",\"a\\u0001b\"]",
            input,
        )
    }

    @Test
    fun aSurrogateThatStandsForNothingIsEscapedAndAPairIsNot() {
        val lone = String(charArrayOf('a', 'b', 0xd800.toChar(), 'c'))
        val pair = String(charArrayOf('a', 0xd83d.toChar(), 0xde00.toChar(), 'c'))

        val loneInput = MemoryStatementCanonical.input(
            nodeId = "node-a",
            installationId = "install-one",
            keyId = "key-one",
            intentId = "mem-one",
            scopeType = "user_global",
            scopeId = "global",
            content = lone,
        )
        val pairInput = MemoryStatementCanonical.input(
            nodeId = "node-a",
            installationId = "install-one",
            keyId = "key-one",
            intentId = "mem-one",
            scopeType = "user_global",
            scopeId = "global",
            content = pair,
        )

        assertEquals(
            "[1,\"superagent.memory.user-statement.v1\",\"node-a\",\"install-one\",\"key-one\"," +
                "\"mem-one\",\"user_global\",\"global\",\"ab\\ud800c\"]",
            loneInput,
        )
        // A pair of surrogates stands for one character, so it is written as it is.
        assertEquals(
            "[1,\"superagent.memory.user-statement.v1\",\"node-a\",\"install-one\",\"key-one\"," +
                "\"mem-one\",\"user_global\",\"global\",\"a😀c\"]",
            pairInput,
        )
    }

    @Test
    fun theNodeIsPartOfTheBytes() {
        val first = MemoryStatementCanonical.input(
            nodeId = "node-a",
            installationId = "install-one",
            keyId = "key-one",
            intentId = "mem-one",
            scopeType = "node_env",
            scopeId = "node:node-a",
            content = "这台机器的磁盘满了。",
        )
        val second = MemoryStatementCanonical.input(
            nodeId = "node-b",
            installationId = "install-one",
            keyId = "key-one",
            intentId = "mem-one",
            scopeType = "node_env",
            scopeId = "node:node-b",
            content = "这台机器的磁盘满了。",
        )

        // A signature of one node is not a signature of another one.
        assertNotEquals(first, second)
    }

    @Test
    fun theBase64UrlFormHasNoPaddingAndRefusesEveryOtherForm() {
        val encoded = MemoryBase64Url.encode(byteArrayOf(9, 8, 7))

        assertEquals("CQgH", encoded)
        assertEquals(4, encoded.length)
        // A text with a padding is not the form the control plane reads.
        assertNull(MemoryBase64Url.decode("IQgH="))
        assertNull(MemoryBase64Url.decode("IQ+g"))
        assertNull(MemoryBase64Url.decode("IQgHI"))
    }

    @Test
    fun theBase64UrlFormCarriesEveryByteBack() {
        val bytes = ByteArray(256) { index -> index.toByte() }

        val encoded = MemoryBase64Url.encode(bytes)
        val decoded = MemoryBase64Url.decode(encoded)

        assertEquals(bytes.toList(), decoded?.toList())
    }
}
