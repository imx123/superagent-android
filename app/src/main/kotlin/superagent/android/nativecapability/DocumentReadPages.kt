package superagent.android.nativecapability

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets

/** Bounded byte slices. Offsets name bytes even when the output is UTF-8 text. */
internal object DocumentReadPages {
    const val MIN_PAGE_BYTES = 1
    const val DEFAULT_PAGE_BYTES = 8192
    const val MAX_PAGE_BYTES = 16384

    data class Slice(val offset: Long, val bytes: ByteArray, val text: String?, val eof: Boolean) {
        val end: Long get() = Math.addExact(offset, bytes.size.toLong())
    }

    fun validate(maxBytes: Int, encoding: String) {
        require(maxBytes in MIN_PAGE_BYTES..MAX_PAGE_BYTES &&
            (encoding == "base64" || encoding == "utf8" && maxBytes >= 4))
    }

    fun position(
        fileLength: Long,
        offset: Long,
        maxBytes: Int,
        encoding: String,
        read: (position: Long, target: ByteArray, from: Int, length: Int) -> Int,
    ): Slice {
        validate(maxBytes, encoding)
        require(fileLength >= 0 && offset in 0..fileLength)
        val buffer = ByteArray(minOf(maxBytes.toLong(), fileLength - offset).toInt())
        var used = 0
        while (used < buffer.size) {
            val count = read(Math.addExact(offset, used.toLong()), buffer, used, buffer.size - used)
            require(count in 1..(buffer.size - used)) { "short-document" }
            used += count
        }
        return slice(buffer, used, offset, fileLength - offset == used.toLong(), encoding)
    }

    /** One forward-only open descriptor. Carries at most an incomplete scalar and one lookahead byte. */
    class Forward(private val input: InputStream, private val knownLength: Long? = null) : AutoCloseable {
        private var carry = ByteArray(0)
        private var offset = 0L
        private var exhausted = false

        init { require(knownLength == null || knownLength >= 0) }

        fun next(maxBytes: Int, encoding: String, granted: () -> Boolean): Slice {
            validate(maxBytes, encoding)
            require(!exhausted && granted()) { "closed-or-revoked" }
            val capacity = knownLength?.let { minOf(maxBytes + 1L, it - offset).toInt() } ?: maxBytes + 1
            val buffer = ByteArray(capacity)
            carry.copyInto(buffer)
            var used = carry.size
            var reachedEnd = false
            while (used < buffer.size) {
                require(granted()) { "closed-or-revoked" }
                val got = input.read(buffer, used, buffer.size - used)
                if (got == -1) {
                    require(knownLength == null || knownLength - offset == used.toLong()) { "short-document" }
                    reachedEnd = true
                    break
                }
                require(got in 1..(buffer.size - used)) { "unreadable-document" }
                used += got
            }
            if (knownLength != null && knownLength - offset == used.toLong()) reachedEnd = true
            val candidate = minOf(maxBytes, used)
            val page = slice(buffer, candidate, offset, reachedEnd && candidate == used, encoding)
            require(granted()) { "closed-or-revoked" }
            carry = buffer.copyOfRange(page.bytes.size, used)
            offset = page.end
            exhausted = page.eof
            return page
        }

        override fun close() = input.close()
    }

    private fun slice(buffer: ByteArray, count: Int, offset: Long, atEnd: Boolean, encoding: String): Slice {
        if (encoding == "base64") return Slice(offset, buffer.copyOf(count), null, atEnd)
        val input = ByteBuffer.wrap(buffer, 0, count)
        val output = CharBuffer.allocate(count)
        val result = StandardCharsets.UTF_8.newDecoder().decode(input, output, atEnd)
        require(!result.isError && !result.isOverflow) { "invalid-utf8-or-byte-offset" }
        val emitted = input.position()
        require(emitted > 0 || atEnd) { "invalid-utf8-or-byte-offset" }
        output.flip()
        return Slice(offset, buffer.copyOf(emitted), output.toString(), atEnd)
    }
}
