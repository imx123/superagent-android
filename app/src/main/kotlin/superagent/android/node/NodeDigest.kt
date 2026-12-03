package superagent.android.node

import java.security.MessageDigest

/** Small hashing helper. Only SHA-256 over bytes is needed by the node transport. */
internal object NodeDigest {
    fun sha256Hex(value: String): String = sha256Hex(value.toByteArray(Charsets.UTF_8))

    fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val text = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xff
            text.append(HEX[value ushr 4]).append(HEX[value and 0x0f])
        }
        return text.toString()
    }

    private const val HEX = "0123456789abcdef"
}
