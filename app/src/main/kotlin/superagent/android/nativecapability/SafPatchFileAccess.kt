package superagent.android.nativecapability

import android.content.Context
import android.net.Uri
import android.os.Build
import android.system.Os
import android.system.OsConstants
import java.io.FileDescriptor

/** Scoped SAF file descriptor; rejects append-only, pipe, and non-stable provider implementations. */
internal class SafPatchFileAccess(context: Context, private val uri: Uri) : PatchFileAccess {
    private val resolver = context.applicationContext.contentResolver

    override fun <T> open(writable: Boolean, action: (PatchFileHandle) -> T): T {
        // Never ask a provider for "w" or "rwt": those can truncate before a stale edit is detected.
        return requireNotNull(resolver.openFileDescriptor(uri, if (writable) "rw" else "r")).use { descriptor ->
            val fd = descriptor.fileDescriptor
            val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
            check(flags and OsConstants.O_APPEND == 0)
            check(!writable || flags and OsConstants.O_ACCMODE == OsConstants.O_RDWR)
            Os.lseek(fd, 0L, OsConstants.SEEK_CUR) // reject non-seekable, including a zero-length append
            val handle = PositionalHandle(fd)
            handle.version()
            action(handle)
        }
    }

    private class PositionalHandle(private val fd: FileDescriptor) : PatchFileHandle {
        override fun version(): PatchFileVersion {
            val st = Os.fstat(fd)
            check(OsConstants.S_ISREG(st.st_mode) && st.st_size >= 0)
            val precise = Build.VERSION.SDK_INT >= 27
            return PatchFileVersion(st.st_dev, st.st_ino, st.st_size, st.st_mtime, st.st_ctime,
                if (precise) st.st_mtim.tv_nsec else 0, if (precise) st.st_ctim.tv_nsec else 0)
        }

        override fun readExactly(offset: Long, length: Int): ByteArray = ByteArray(length).also { bytes ->
            var count = 0
            while (count < bytes.size) {
                val n = Os.pread(fd, bytes, count, bytes.size - count, offset + count)
                check(n > 0) { "Unexpected end of the selected range" }
                count += n
            }
        }
        override fun writeExactly(offset: Long, bytes: ByteArray, live: () -> Boolean) {
            var count = 0
            while (count < bytes.size) {
                check(live() && !Thread.currentThread().isInterrupted)
                val n = Os.pwrite(fd, bytes, count, bytes.size - count, offset + count)
                check(n > 0) { "Provider didn't complete the write" }
                count += n
            }
        }
        override fun truncate(size: Long) { Os.ftruncate(fd, size) }
        override fun sync() { Os.fsync(fd) }
    }
}
