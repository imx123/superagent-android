package superagent.android.node

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The fingerprint of the pinned certificate.
 *
 * The node accepts the fingerprint in the shapes an operator is likely to copy from a certificate.
 */
class NodeTlsTest {
    private val hex = "0".repeat(64)
    private val hexWithColons = hex.chunked(2).joinToString(separator = ":")
    private val base64 = "A".repeat(43) + "="

    private fun digestOf(value: String): ByteArray = requireNotNull(NodeTls.digestOf(value))

    @Test
    fun aHexadecimalFingerprintIsRead() {
        val digest = digestOf(hex)

        assertEquals(32, digest.size)
        assertEquals(0, digest[0].toInt())
        assertEquals(0, digest[31].toInt())
    }

    @Test
    fun aPrefixedFingerprintIsRead() {
        assertArrayEquals(digestOf(hex), digestOf("sha256/$hex"))
        assertArrayEquals(digestOf(hex), digestOf("SHA-256/$hex"))
    }

    @Test
    fun aFingerprintWithSeparatorsIsRead() {
        assertArrayEquals(digestOf(hex), digestOf(hexWithColons))
    }

    @Test
    fun aBase64FingerprintIsRead() {
        assertArrayEquals(digestOf(hex), digestOf(base64))
    }

    @Test
    fun aValueThatIsNoFingerprintIsRefused() {
        assertNull(NodeTls.digestOf(""))
        assertNull(NodeTls.digestOf("not a fingerprint"))
        assertNull(NodeTls.digestOf("A".repeat(11)))
    }

    @Test
    fun aFingerprintIsNormalizedIntoLowercaseHex() {
        val upper = "AB".repeat(32)

        assertEquals(upper.lowercase(), NodeTls.normalizeFingerprint(upper))
        assertNull(NodeTls.normalizeFingerprint("short"))
    }
}
