package superagent.android.nativecapability

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import android.system.Os
import android.system.OsConstants
import java.io.FileInputStream
import java.io.FileOutputStream

internal object DocumentBytes {
    const val LIMIT = 16384
    fun digest(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    fun id(address: String): String = digest(address.toByteArray(Charsets.UTF_8))
    fun bounded(input: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        while(true) {
            val n = input.read(buffer)
            if(n < 0) break
            require(n > 0 && out.size() + n <= LIMIT) { "too-large-or-unreadable" }
            out.write(buffer,0,n)
        }
        return out.toByteArray()
    }
    fun utf8(bytes: ByteArray): String? = runCatching {
        StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()
}

internal class AgentDocumentContent(context: Context) {
    private val resolver = context.applicationContext.contentResolver
    fun read(uri: Uri): ByteArray = resolver.openInputStream(uri)?.use(DocumentBytes::bounded) ?: error("unreadable")

    // rwt/w truncate upon open. Open NON-truncating rw, re-read the approved prior content on exactly
    // this FD, then perform the bounded overwrite. Unsupported/nonseekable providers refuse.
    fun replace(uri: Uri, expectedDigest: String, bytes: ByteArray, granted: () -> Boolean): String {
        if(bytes.size > DocumentBytes.LIMIT || !granted()) return "denied"
        var started = false
        return try {
            resolver.openFileDescriptor(uri,"rw")?.use { p ->
                val fd = p.fileDescriptor
                val stat = Os.fstat(fd)
                if (!OsConstants.S_ISREG(stat.st_mode) || stat.st_size > DocumentBytes.LIMIT) return "not-seekable-or-too-large"
                Os.lseek(fd,0,OsConstants.SEEK_SET)
                val old = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(fd)).use(DocumentBytes::bounded)
                if(DocumentBytes.digest(old) != expectedDigest) return "original-changed"
                Os.lseek(fd,0,OsConstants.SEEK_SET)
                if(!granted()) return "denied"
                started = true
                ParcelFileDescriptor.AutoCloseOutputStream(ParcelFileDescriptor.dup(fd)).use { it.write(bytes); it.flush() }
                Os.ftruncate(fd,bytes.size.toLong())
                Os.lseek(fd,0,OsConstants.SEEK_SET)
                val after = ParcelFileDescriptor.AutoCloseInputStream(ParcelFileDescriptor.dup(fd)).use(DocumentBytes::bounded)
                if(!after.contentEquals(bytes)) return "write-unconfirmed-inspect-file"
            } ?: return "provider-refused"
            // Some providers commit on close. Verify through a fresh read, never auto retry.
            if(!granted() || !read(uri).contentEquals(bytes)) "write-unconfirmed-inspect-file" else "written"
        } catch(e: Exception) {
            if(started) "write-unconfirmed-inspect-file" else "provider-refused"
        }
    }
}
