package superagent.android.memory.downlink

import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/**
 * The digest of the content of a memory.
 *
 * The control plane computes the fingerprint of a memory as
 * `sha256(normalized content ‖ scope type ‖ scope id)`, cut to the first 32 hexadecimal digits,
 * where the normalized content is the content in its compatibility form, with its runs of
 * whitespace folded into one space, without the space at its ends and in lower case. This file
 * computes the very same digest, so this device can check that a body it received really is
 * the body the manifest named.
 *
 * **The digest is a check, not a source.** The control plane stays the authority of the
 * fingerprint: this device only compares the two. A body whose digest does not match the
 * fingerprint of the manifest is never stored, and the round that found it fails without
 * touching the last complete view of the cache.
 */
internal object ApprovedMemoryDigest {

    /**
     * The whitespace of the contract.
     *
     * The folding of the control plane covers the separators of the text and the spaces of the
     * unicode, so a text that uses a narrow no-break space is folded like any other text.
     */
    private val WHITESPACE = Regex("[\\s\\p{Z}\\uFEFF]+")

    /** The normalized form of a body: the same words in the same order, however they were written. */
    fun normalize(text: String): String {
        val folded = WHITESPACE.replace(Normalizer.normalize(text, Normalizer.Form.NFKC), " ")
        return folded.trim(' ').lowercase(Locale.ROOT)
    }

    /** The fingerprint of a body inside a scope. */
    fun fingerprintOf(
        content: String,
        scopeType: ApprovedMemoryScopeType,
        scopeId: String,
    ): String = sha256Hex(hashInput(content, scopeType, scopeId))
        .take(ApprovedMemoryWire.FINGERPRINT_LENGTH)

    /**
     * The exact text the fingerprint is taken of.
     *
     * The text is the normalized content, the scope type and the scope id, separated by one
     * space each. The control plane hashes the very same three values in the very same
     * order, so this text is the contract between the two sides and it is written out here
     * so that a change of it is a change of the contract and not a quiet difference.
     */
    fun hashInput(
        content: String,
        scopeType: ApprovedMemoryScopeType,
        scopeId: String,
    ): String = "${normalize(content)} ${scopeType.wire} ${scopeId}"

    /**
     * True when the digest of the body is the fingerprint the manifest named.
     *
     * The comparison ignores the case of the hexadecimal digits, because the case of a digest
     * carries no meaning.
     */
    fun matches(
        content: String,
        fingerprint: String,
        scopeType: ApprovedMemoryScopeType,
        scopeId: String,
    ): Boolean = fingerprintOf(content, scopeType, scopeId)
        .equals(fingerprint.trim().lowercase(Locale.ROOT), ignoreCase = true)

    /** The SHA-256 of a text, in lower case hexadecimal. */
    fun sha256Hex(text: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        val out = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xff
            out.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
        }
        return out.toString()
    }

    private const val HEX = "0123456789abcdef"
}
