package superagent.android.nativecapability

import android.content.Context
import android.net.Uri
import android.os.Build
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import java.io.FileDescriptor

/** API 30 exposes the public fcntl flags needed to verify a provider's descriptor. */
internal object SafPatchPlatform {
    const val MIN_WRITE_SDK = Build.VERSION_CODES.R

    fun supportsWrite(sdk: Int): Boolean = sdk >= MIN_WRITE_SDK
    fun supportsWriteOnDevice(): Boolean = supportsWrite(Build.VERSION.SDK_INT)

    /** On Linux even pwrite() can ignore the explicit offset when O_APPEND is set. */
    fun isSafeWriteMode(flags: Int, appendBit: Int, accessMask: Int, readWriteMode: Int): Boolean =
        flags and appendBit == 0 && flags and accessMask == readWriteMode
}

/** Scoped SAF file descriptor; rejects append-only, pipe, and non-stable provider implementations. */
internal class SafPatchFileAccess(context: Context, private val uri: Uri) : PatchFileAccess {
    private val resolver = context.applicationContext.contentResolver

    override fun <T> open(writable: Boolean, action: (PatchFileHandle) -> T): T {
        if (!writable) return openChecked("r", action = action)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) throw IllegalStateException("safe-positional-write-unavailable")
        return openWritable(action)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun <T> openWritable(action: (PatchFileHandle) -> T): T =
        // Never ask for "w" or "rwt": a provider could truncate before a stale edit is detected.
        openChecked("rw", ::checkWritableMode, action)

    @RequiresApi(SafPatchPlatform.MIN_WRITE_SDK)
    private fun checkWritableMode(fd: FileDescriptor) {
        val flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0)
        check(SafPatchPlatform.isSafeWriteMode(flags, OsConstants.O_APPEND, OsConstants.O_ACCMODE, OsConstants.O_RDWR)) {
            "provider-fd-not-safe-for-positional-write"
        }
    }

    private fun <T> openChecked(
        mode: String,
        checkFd: (FileDescriptor) -> Unit = {},
        action: (PatchFileHandle) -> T,
    ): T = requireNotNull(resolver.openFileDescriptor(uri, mode)).use { descriptor ->
        val fd = descriptor.fileDescriptor
        checkFd(fd)
        Os.lseek(fd, 0L, OsConstants.SEEK_CUR) // reject non-seekable, including a zero-length append
        val handle = PositionalHandle(fd, if (mode == "rw") ({ checkFd(fd) }) else null)
        handle.version()
        action(handle)
    }

    private class PositionalHandle(private val fd: FileDescriptor, private val checkWriteMode: (() -> Unit)?) : PatchFileHandle {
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
                checkNotNull(checkWriteMode).invoke()
                val n = Os.pwrite(fd, bytes, count, bytes.size - count, offset + count)
                check(n > 0) { "Provider didn't complete the write" }
                count += n
            }
        }
        override fun truncate(size: Long) {
            checkNotNull(checkWriteMode).invoke()
            Os.ftruncate(fd, size)
        }
        override fun sync() { Os.fsync(fd) }
    }
}
