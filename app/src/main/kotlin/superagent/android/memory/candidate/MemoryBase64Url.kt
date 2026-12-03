package superagent.android.memory.candidate

/**
 * The base64url form without padding.
 *
 * The control plane reads the public key of an installation and the signature of a statement
 * in exactly this form: the letters and the digits of the standard alphabet, `-` and `_` for
 * the two other values and no padding at all. The encoder writes that form and the decoder
 * refuses every text that is not written in it, so a text that carries a padding, a character
 * outside the alphabet or bits that no byte stands for is never read as a key or a signature.
 *
 * The implementation is written here instead of taken from the platform, because
 * `java.util.Base64` only exists from Android 26 on and this app runs on Android 24 as well.
 */
internal object MemoryBase64Url {

    /** The alphabet of the form: the standard one with `-` and `_` for the two other values. */
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /**
     * Writes the bytes in the base64url form without padding.
     *
     * The bytes are read in groups of three and every group becomes four characters, so the
     * text is the one a reader of the standard base64 would see with the two other values and
     * without the padding.
     */
    fun encode(bytes: ByteArray): String {
        val text = StringBuilder((bytes.size + 2) / 3 * 4)
        var index = 0
        while (index + 2 < bytes.size) {
            val chunk = ((bytes[index].toInt() and 0xff) shl 16) or
                ((bytes[index + 1].toInt() and 0xff) shl 8) or
                (bytes[index + 2].toInt() and 0xff)
            text.append(ALPHABET[(chunk ushr 18) and 0x3f])
            text.append(ALPHABET[(chunk ushr 12) and 0x3f])
            text.append(ALPHABET[(chunk ushr 6) and 0x3f])
            text.append(ALPHABET[chunk and 0x3f])
            index += 3
        }
        val rest = bytes.size - index
        if (rest == 1) {
            val chunk = (bytes[index].toInt() and 0xff) shl 16
            text.append(ALPHABET[(chunk ushr 18) and 0x3f])
            text.append(ALPHABET[(chunk ushr 12) and 0x3f])
        } else if (rest == 2) {
            val chunk = ((bytes[index].toInt() and 0xff) shl 16) or ((bytes[index + 1].toInt() and 0xff) shl 8)
            text.append(ALPHABET[(chunk ushr 18) and 0x3f])
            text.append(ALPHABET[(chunk ushr 12) and 0x3f])
            text.append(ALPHABET[(chunk ushr 6) and 0x3f])
        }
        return text.toString()
    }

    /**
     * Reads the bytes of a base64url text, or null when the text is not written in that form.
     *
     * A text that carries a padding, a character outside the alphabet or a length that no byte
     * could stand for is refused, so the decoded bytes are always the bytes the writer meant.
     */
    fun decode(text: String): ByteArray? {
        if (text.isEmpty()) return null
        if (text.length % 4 == 1) return null
        val output = ByteArray(text.length / 4 * 3 + (text.length % 4).let { if (it == 0) 0 else it - 1 })
        var written = 0
        var index = 0
        while (index < text.length) {
            val rest = text.length - index
            val chunk = when {
                rest >= 4 -> {
                    val a = value(text[index]) ?: return null
                    val b = value(text[index + 1]) ?: return null
                    val c = value(text[index + 2]) ?: return null
                    val d = value(text[index + 3]) ?: return null
                    (a shl 18) or (b shl 12) or (c shl 6) or d
                }
                rest == 3 -> {
                    val a = value(text[index]) ?: return null
                    val b = value(text[index + 1]) ?: return null
                    val c = value(text[index + 2]) ?: return null
                    (a shl 18) or (b shl 12) or (c shl 6)
                }
                rest == 2 -> {
                    val a = value(text[index]) ?: return null
                    val b = value(text[index + 1]) ?: return null
                    (a shl 18) or (b shl 12)
                }
                else -> return null
            }
            when {
                rest >= 4 -> {
                    output[written++] = ((chunk ushr 16) and 0xff).toByte()
                    output[written++] = ((chunk ushr 8) and 0xff).toByte()
                    output[written++] = (chunk and 0xff).toByte()
                }
                rest == 3 -> {
                    output[written++] = ((chunk ushr 16) and 0xff).toByte()
                    output[written++] = ((chunk ushr 8) and 0xff).toByte()
                }
                rest == 2 -> {
                    output[written++] = ((chunk ushr 16) and 0xff).toByte()
                }
                else -> return null
            }
            index += 4
        }
        return output
    }

    /** The value of one character of the alphabet, or null when it is not in the alphabet. */
    private fun value(character: Char): Int? {
        val code = character.code
        if (code in 'A'.code..'Z'.code) return code - 'A'.code
        if (code in 'a'.code..'z'.code) return code - 'a'.code + 26
        if (code in '0'.code..'9'.code) return code - '0'.code + 52
        if (character == '-') return 62
        if (character == '_') return 63
        return null
    }
}
