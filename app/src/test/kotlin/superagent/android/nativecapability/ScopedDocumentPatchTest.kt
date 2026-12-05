package superagent.android.nativecapability

import org.junit.Assert.*
import org.junit.Test

class ScopedDocumentPatchTest {
    private class SparseSyntheticFile(var size: Long) : PatchFileAccess {
        private var tick = 1L
        private val changed = mutableMapOf<Long, Byte>()
        var wrote = 0
        var droppedAfterWrite = false
        var lostVerification = false
        var refuseWriteOpen = false
        var rejectSync = false
        private fun get(i: Long) = changed[i] ?: 0x11.toByte()
        fun bytes(at: Long, n: Int) = ByteArray(n) { get(at + it) }
        fun outsideChange(at: Long, value: Byte) { changed[at] = value; tick++ }

        override fun <T> open(writable: Boolean, action: (PatchFileHandle) -> T): T {
            check(!writable || !refuseWriteOpen)
            val writableHandle = object : PatchFileHandle {
                override fun version() = PatchFileVersion(7, 240, size, tick, tick)
                override fun readExactly(offset: Long, length: Int): ByteArray {
                    check(offset >= 0 && offset <= size && length <= size - offset)
                    return bytes(offset, length)
                }
                override fun writeExactly(offset: Long, bytes: ByteArray, live: () -> Boolean) {
                    check(writable && live())
                    wrote++
                    bytes.forEachIndexed { index, value ->
                        changed[offset + index] = value
                        size = maxOf(size, offset + index + 1)
                        tick++
                        if (droppedAfterWrite) error("synthetic provider disconnected after first byte")
                    }
                }
                override fun truncate(size: Long) {
                    check(writable && size <= this@SparseSyntheticFile.size)
                    this@SparseSyntheticFile.size = size
                    changed.keys.removeAll { it >= size }
                    tick++
                }
                override fun sync() { check(!rejectSync) }
            }
            return action(writableHandle).also { if (writable && lostVerification) outsideChange(10, 0x7F) }
        }
    }

    private fun patch(file: SparseSyntheticFile, offset: Long, length: Int, bytes: ByteArray) =
        BytePatch.create(offset, length.toLong(), file.size, DocumentBytes.digest(file.bytes(offset, length)), bytes)

    private fun plan(file: SparseSyntheticFile, patch: BytePatch, live: () -> Boolean = { true }) =
        (ScopedDocumentPatch.preview(file, patch, live) as PatchPreviewResult.Proposed).prepared

    @Test fun patchesAtMultiGigabyteOffsetsOnlyTouchTheAuthorizedRange() {
        val size = 12L * 1024 * 1024 * 1024
        val at = 9L * 1024 * 1024 * 1024 + 37
        val f = SparseSyntheticFile(size)
        val proposed = plan(f, patch(f, at, 3, byteArrayOf(1, 2, 3)))
        assertArrayEquals(byteArrayOf(0x11, 0x11, 0x11), proposed.original())
        assertEquals("written", ScopedDocumentPatch.apply(proposed) { true })
        assertEquals("not-authorized", ScopedDocumentPatch.apply(proposed) { true })
        assertEquals(size, f.size)
        assertEquals(1, f.wrote)
        assertArrayEquals(byteArrayOf(0x11, 1, 2, 3, 0x11), f.bytes(at - 1, 5))
        assertArrayEquals(byteArrayOf(0x11), f.bytes(0, 1))
        assertArrayEquals(byteArrayOf(0x11), f.bytes(size - 1, 1))
    }

    @Test fun appendAndExplicitTailReplacementKeepAllPrecedingBytes() {
        val size = 10_000_000_000L
        val f = SparseSyntheticFile(size)
        val append = plan(f, patch(f, size, 0, byteArrayOf(1, 2, 3)))
        assertEquals("written", ScopedDocumentPatch.apply(append) { true })
        assertEquals(size + 3, f.size)
        val shrink = plan(f, patch(f, size, 3, byteArrayOf(4)))
        assertEquals("written", ScopedDocumentPatch.apply(shrink) { true })
        assertEquals(size + 1, f.size)
        assertArrayEquals(byteArrayOf(0x11, 4), f.bytes(size - 1, 2))
    }

    @Test fun rejectsInteriorShiftSparseExtensionOverflowOrOversizeDiff() {
        val f = SparseSyntheticFile(40_000)
        assertTrue(runCatching { patch(f, 20, 3, byteArrayOf(2)) }.isFailure)
        assertTrue(runCatching { patch(f, f.size + 1, 0, byteArrayOf(2)) }.isFailure)
        assertTrue(runCatching {
            BytePatch.create(Long.MAX_VALUE, 0, Long.MAX_VALUE, DocumentBytes.digest(byteArrayOf()), byteArrayOf(2))
        }.isFailure)
        assertTrue(runCatching { patch(f, 0, BytePatch.MAX_EDIT_BYTES + 1, byteArrayOf(2)) }.isFailure)
        assertTrue(runCatching {
            patch(f, f.size, 0, ByteArray(BytePatch.MAX_EDIT_BYTES + 1))
        }.isFailure)
    }

    @Test fun authorizationAndVersionChangesAfterPreviewNeverWrite() {
        val f = SparseSyntheticFile(8_000_000)
        val revoked = plan(f, patch(f, 77, 1, byteArrayOf(3)))
        assertEquals("not-authorized", ScopedDocumentPatch.apply(revoked) { false })
        val stale = plan(f, patch(f, 77, 1, byteArrayOf(3)))
        f.outsideChange(102, 0x71)
        assertEquals("original-changed", ScopedDocumentPatch.apply(stale) { true })
        assertEquals(0, f.wrote)
        val falseHash = BytePatch.create(77, 1, f.size, "1".repeat(64), byteArrayOf(3))
        assertEquals(PatchPreviewResult.Rejected("original-changed"), ScopedDocumentPatch.preview(f, falseHash) { true })
    }

    @Test fun approvedBytesAreNotMutableAndFailedWriteDoesNotRetry() {
        val f = SparseSyntheticFile(9_000_000)
        val replacement = byteArrayOf(1, 2)
        val p = plan(f, patch(f, 77, 2, replacement))
        replacement[0] = 8
        p.original()[0] = 27
        f.droppedAfterWrite = true
        assertEquals("write-unconfirmed-inspect-file", ScopedDocumentPatch.apply(p) { true })
        assertEquals("not-authorized", ScopedDocumentPatch.apply(p) { true })
        assertArrayEquals(byteArrayOf(1, 0x11), f.bytes(77, 2))
        assertEquals(1, f.wrote)
    }

    @Test fun staleProviderReadbackOrUnconfirmedFlushIsNotReportedAsWritten() {
        val first = SparseSyntheticFile(4_000_000)
        first.lostVerification = true
        assertEquals("write-unconfirmed-inspect-file",
            ScopedDocumentPatch.apply(plan(first, patch(first, 777, 1, byteArrayOf(1)))) { true })
        val second = SparseSyntheticFile(4_000_000)
        second.rejectSync = true
        assertEquals("write-unconfirmed-inspect-file",
            ScopedDocumentPatch.apply(plan(second, patch(second, 777, 1, byteArrayOf(1)))) { true })
        val last = SparseSyntheticFile(4_000_000)
        last.refuseWriteOpen = true
        assertEquals("provider-refused",
            ScopedDocumentPatch.apply(plan(last, patch(last, 777, 1, byteArrayOf(1)))) { true })
    }
}
