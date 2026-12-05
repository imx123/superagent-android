package superagent.android.nativecapability

import java.io.ByteArrayOutputStream
import java.io.InputStream
import org.junit.Assert.*
import org.junit.Test

class DocumentReadPagesTest {
    @Test
    fun seekableOffsetsCanBeWellPastIntMaxWithoutScanningThePrefix() {
        val offset = Long.MAX_VALUE - 10
        val total = Long.MAX_VALUE - 2
        val reportedPositions = mutableListOf<Long>()
        val slice = DocumentReadPages.position(total, offset, 16, "base64") { position, data, from, len ->
            reportedPositions += position
            val actual = minOf(3, len)
            repeat(actual) { data[from + it] = 0x58 }
            actual
        }
        assertTrue(slice.eof)
        assertEquals(total, slice.end)
        assertEquals(8, slice.bytes.size)
        assertEquals(listOf(offset, offset + 3, offset + 6), reportedPositions)
    }

    @Test
    fun seeksDoNotBreakUtf8ScalarsAndOffsetsInsideAScalarAreRejected() {
        val bytes = "a🌱中文XYZ".toByteArray(Charsets.UTF_8)
        fun read(offset: Long) = DocumentReadPages.position(bytes.size.toLong(), offset, 4, "utf8") {
            position, target, from, count -> bytes.copyInto(target, from, position.toInt(), position.toInt() + count); count
        }
        var offset = 0L
        val combined = StringBuilder()
        do {
            val page = read(offset)
            combined.append(page.text)
            assertTrue(page.bytes.size in 1..4)
            offset = page.end
        } while (!page.eof)
        assertEquals("a🌱中文XYZ", combined.toString())
        assertEquals(bytes.size.toLong(), offset)
        assertTrue(runCatching { read(2) }.isFailure)
    }

    @Test
    fun forwardOnlyStreamReassemblesAllPagesAndKeepsUtf8Lookahead() {
        val text = "x🙈海边".repeat(35_000) + "trail"
        val expected = text.toByteArray(Charsets.UTF_8)
        var largest = 0
        var closed = false
        val input = object : InputStream() {
            private val source = expected.inputStream()
            override fun read(): Int = error("Expected bounded bulk read")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                largest = maxOf(largest, len)
                return source.read(b, off, minOf(127, len))
            }
            override fun close() { closed = true; source.close() }
        }
        val output = StringBuilder()
        var pages = 0
        DocumentReadPages.Forward(input).use { pager ->
            do {
                val page = pager.next(8192, "utf8") { true }
                assertTrue(page.bytes.size <= 8192)
                assertTrue(page.offset >= 0)
                output.append(page.text)
                pages++
            } while (!page.eof)
        }
        assertTrue(pages > 30)
        assertTrue(largest <= 8193)
        assertEquals(text, output.toString())
        assertTrue(closed)
    }

    @Test
    fun binaryPagesPreserveEveryByteAndExactEof() {
        val bytes = ByteArray(128 * 1024) { (it * 149).toByte() }
        val output = ByteArrayOutputStream()
        DocumentReadPages.Forward(bytes.inputStream(), bytes.size.toLong()).use { pager ->
            do {
                val page = pager.next(4096, "base64") { true }
                output.write(page.bytes)
                assertNull(page.text)
                assertEquals(page.end, output.size().toLong())
            } while (!page.eof)
        }
        assertArrayEquals(bytes, output.toByteArray())
    }

    @Test
    fun exactBinaryRangesMayBeOnlyOneByte() {
        val page = DocumentReadPages.position(10, 3, 1, "base64") { offset, target, start, count ->
            assertEquals(3L, offset)
            assertEquals(1, count)
            target[start] = 99
            count
        }
        assertArrayEquals(byteArrayOf(99), page.bytes)
        assertFalse(page.eof)
    }

    @Test
    fun revocationDuringReadDoesNotReturnContentAndEmptySnapshotTerminates() {
        var allowed = true
        DocumentReadPages.Forward(object : InputStream() {
            override fun read(): Int = error("Expected bounded bulk read")
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                b[off] = 0x41
                allowed = false
                return 1
            }
        }).use { pager ->
            assertTrue(runCatching { pager.next(4, "utf8") { allowed } }.isFailure)
        }
        DocumentReadPages.Forward(byteArrayOf().inputStream()).use { pager ->
            val empty = pager.next(4, "utf8") { true }
            assertEquals("", empty.text)
            assertTrue(empty.eof)
            assertTrue(runCatching { pager.next(4, "utf8") { true } }.isFailure)
        }
    }

    @Test
    fun malformedLastUtf8AndTruncatedDeclaredLengthFailClosed() {
        val truncatedScalar = byteArrayOf(0xe4.toByte(), 0xb8.toByte())
        DocumentReadPages.Forward(truncatedScalar.inputStream()).use { pager ->
            assertTrue(runCatching { pager.next(4, "utf8") { true } }.isFailure)
        }
        DocumentReadPages.Forward(byteArrayOf(1).inputStream(), 2).use { pager ->
            assertTrue(runCatching { pager.next(4, "base64") { true } }.isFailure)
        }
        assertTrue(runCatching {
            DocumentReadPages.position(4, 0, 4, "base64") { _, _, _, _ -> 0 }
        }.isFailure)
    }
}
