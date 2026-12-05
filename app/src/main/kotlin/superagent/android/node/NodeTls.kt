package superagent.android.node

import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.X509TrustManager

/**
 * Transport security for the node connection.
 *
 * The connection is always HTTPS. When the operator supplies a SHA-256 fingerprint of the leaf
 * certificate, exactly that certificate is accepted; the validity window is checked, the hostname is
 * still verified by the HTTP stack, and a pinned deployment is never a trust-all deployment.
 */
internal object NodeTls {
    /** A wrong/expired pin, untrusted chain or hostname mismatch is not an ordinary outage. */
    fun trustFailure(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(12).any {
            it is java.security.cert.CertificateException || it is javax.net.ssl.SSLPeerUnverifiedException
        }

    private const val SHA_256_HEX_LENGTH = 64
    private const val SHA_256_PREFIX = "sha256/"
    private const val SHA_256_DASHED_PREFIX = "sha-256/"
    private const val HEX = "0123456789abcdef"
    private const val BASE64_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    /** Normalizes a fingerprint into the raw digest bytes, or null when it is not a SHA-256 digest. */
    fun digestOf(raw: String): ByteArray? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        val body = when {
            trimmed.startsWith(SHA_256_PREFIX, ignoreCase = true) -> trimmed.substring(SHA_256_PREFIX.length)
            trimmed.startsWith(SHA_256_DASHED_PREFIX, ignoreCase = true) ->
                trimmed.substring(SHA_256_DASHED_PREFIX.length)
            else -> trimmed
        }
        val digits = body.filter { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' }
        val separators = body.filter { it == ':' || it.isWhitespace() }
        // The value reads as a hexadecimal digest when it holds nothing but digits and separators.
        if (digits.length == SHA_256_HEX_LENGTH && digits.length + separators.length == body.length) {
            val hex = digits.lowercase()
            val digest = ByteArray(SHA_256_HEX_LENGTH / 2)
            for (index in digest.indices) {
                val high = Character.digit(hex[index * 2], 16)
                val low = Character.digit(hex[index * 2 + 1], 16)
                if (high < 0 || low < 0) return null
                digest[index] = ((high shl 4) or low).toByte()
            }
            return digest
        }
        return decodeBase64(body)?.takeIf { it.size == 32 }
    }

    /** Normalizes a fingerprint into lowercase hex, or null when it is not a SHA-256 digest. */
    fun normalizeFingerprint(raw: String): String? {
        val digest = digestOf(raw) ?: return null
        return toHex(digest)
    }

    /** The SHA-256 fingerprint of a certificate, in lowercase hex. */
    fun fingerprintOf(certificate: X509Certificate): String =
        toHex(MessageDigest.getInstance("SHA-256").digest(certificate.encoded))

    /**
     * The trust manager that accepts exactly the pinned leaf certificate.
     *
     * The pinned certificate is the anchor of the deployment, so the certificates the handshake
     * presented are reported as accepted issuers afterwards. The HTTP stack uses them to build the
     * chain and to verify the hostname.
     */
    fun pinnedTrustManager(expectedFingerprint: String): X509TrustManager {
        val expected = digestOf(expectedFingerprint)
            ?: throw IllegalArgumentException("The TLS fingerprint is not a SHA-256 digest")
        return PinnedLeafTrustManager(expected)
    }

    /** Builds the SSL context for a trust manager. */
    fun sslContext(trustManager: X509TrustManager): SSLContext {
        val context = SSLContext.getInstance("TLS")
        context.init(null, arrayOf(trustManager), null)
        return context
    }

    private fun toHex(digest: ByteArray): String {
        val text = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xff
            text.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
        }
        return text.toString()
    }

    /**
     * Reads a base64 value.
     *
     * The decoder is written here because the platform only offers `java.util.Base64` from Android
     * 26 on, and this app runs on older devices as well.
     */
    private fun decodeBase64(text: String): ByteArray? {
        val clean = text.filterNot { it.isWhitespace() }
        if (clean.isEmpty() || clean.length % 4 != 0) return null
        var padding = 0
        while (padding < 2 && clean[clean.length - 1 - padding] == '=') padding++
        val output = ByteArray(clean.length / 4 * 3 - padding)
        var written = 0
        var index = 0
        while (index < clean.length) {
            var chunk = 0
            var letters = 4
            for (position in 0 until 4) {
                val character = clean[index + position]
                if (character == '=') {
                    letters = position
                    chunk = chunk shl (6 * (4 - position))
                    break
                }
                val value = BASE64_ALPHABET.indexOf(character)
                if (value < 0) return null
                chunk = (chunk shl 6) or value
            }
            if (letters == 4) {
                output[written++] = ((chunk shr 16) and 0xff).toByte()
                output[written++] = ((chunk shr 8) and 0xff).toByte()
                output[written++] = (chunk and 0xff).toByte()
            } else {
                for (position in 0 until letters - 1) {
                    output[written++] = ((chunk shr (16 - 8 * position)) and 0xff).toByte()
                }
            }
            index += 4
        }
        return output
    }

    private class PinnedLeafTrustManager(private val expected: ByteArray) : X509TrustManager {
        @Volatile
        private var anchors: Array<X509Certificate> = emptyArray()

        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            throw CertificateException("Client certificates are not accepted")
        }

        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            val certificates = chain
            if (certificates.isNullOrEmpty()) throw CertificateException("The server sent no certificate")
            val leaf = certificates[0]
            val actual = MessageDigest.getInstance("SHA-256").digest(leaf.encoded)
            if (!MessageDigest.isEqual(expected, actual)) {
                throw CertificateException("The server certificate does not match the pinned fingerprint")
            }
            for (certificate in certificates) certificate.checkValidity()
            for (index in 0 until certificates.size - 1) {
                try {
                    certificates[index].verify(certificates[index + 1].publicKey)
                } catch (failure: Exception) {
                    throw CertificateException("The server certificate chain is not consistent")
                }
            }
            anchors = arrayOf(*certificates)
        }

        override fun getAcceptedIssuers(): Array<X509Certificate> = anchors
    }
}
