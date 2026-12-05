package superagent.android.nativecapability

import android.content.Context
import android.net.Uri
import android.os.Build
import android.util.Base64
import java.io.FileDescriptor
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import android.system.Os
import android.system.OsConstants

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

internal data class DocumentReadPage(
    val content: String,
    val encoding: String,
    val byteOffset: Long,
    val byteLength: Int,
    val totalBytes: Long?,
    val eof: Boolean,
    val nextCursor: String?,
    val pageSha256: String,
    val fullSha256: String?,
    val resumable: Boolean,
    val seekable: Boolean,
)

internal class AgentDocumentContent(context: Context) : AutoCloseable {
    private val resolver = context.applicationContext.contentResolver
    private val lock = Any()
    private var closed = false
    private val continuations = LinkedHashMap<String, Continuation>()
    private val openStreams = mutableSetOf<ForwardHandle>()

    fun readPage(
        uri: Uri,
        encoding: String,
        cursor: String? = null,
        maxBytes: Int = DocumentReadPages.DEFAULT_PAGE_BYTES,
        startOffset: Long? = null,
        granted: () -> Boolean,
    ): DocumentReadPage {
        DocumentReadPages.validate(maxBytes, encoding)
        val token = cursor?.takeUnless(String::isEmpty)
        require(token == null || startOffset == null) { "choose-cursor-or-byte-offset" }
        require(startOffset == null || startOffset >= 0) { "invalid-byte-offset" }
        fun stillGranted() = synchronized(lock) { !closed } && !Thread.currentThread().isInterrupted && granted()
        require(stillGranted()) { "closed-or-revoked" }
        val next = token?.let {
            // No URI or scope is encoded in the opaque, one-use continuation.
            require(it.length == CURSOR_LENGTH) { "invalid-cursor" }
            synchronized(lock) {
                val saved = requireNotNull(continuations[it]) { "expired-cursor" }
                require(saved.uri == uri && saved.encoding == encoding) { "cursor-scope-mismatch" }
                continuations.remove(it)
                saved
            }
        }
        if (next is Continuation.Stream) return advance(next, maxBytes, ::stillGranted)

        val descriptor = resolver.openAssetFileDescriptor(uri, "r") ?: error("unreadable-document")
        var ownedByStream = false
        try {
            val fd = descriptor.fileDescriptor
            val initial = runCatching { stat(fd) }.getOrNull()
            val start = descriptor.startOffset
            val providedLength = descriptor.declaredLength.takeIf { it >= 0 }
            require(start >= 0)
            val regularLength = initial?.takeIf { it.regular }?.let {
                require(it.size >= start) { "invalid-document-window" }
                (providedLength ?: (it.size - start)).also { length ->
                    require(length <= it.size - start) { "invalid-document-window" }
                }
            }

            // Old Android versions expose only second-resolution stat stamps. Their descriptors
            // can still be consumed sequentially rather than trusting a reopen with that stamp.
            if (initial != null && regularLength != null && initial.mtimeNs != null && initial.ctimeNs != null) {
                val window = FileWindow(initial, start, regularLength)
                if (next is Continuation.Random) require(window == next.window) { "document-changed" }
                val offset = (next as? Continuation.Random)?.offset ?: startOffset ?: 0L
                val page = DocumentReadPages.position(regularLength, offset, maxBytes, encoding) { pos, buf, from, count ->
                    require(stillGranted()) { "closed-or-revoked" }
                    Os.pread(fd, buf, from, count, Math.addExact(start, pos))
                }
                require(stillGranted() && window.stat == stat(fd)) { "changed-or-revoked" }
                val nextToken = if (page.eof) null else grantCursor(Continuation.Random(uri, encoding, page.end, window))
                return result(page, encoding, window.length, nextToken, seekable = true)
            }
            require(next == null && startOffset == null) { "document-is-forward-only" }
            val length = regularLength ?: providedLength
            val handle = ForwardHandle(
                descriptor.createInputStream().let { DocumentReadPages.Forward(it, length) },
                fd, initial, length,
            )
            ownedByStream = true
            try {
                synchronized(lock) {
                    require(!closed && openStreams.size < MAX_FORWARD_STREAMS) { "too-many-active-streams" }
                    openStreams += handle
                }
                return advance(Continuation.Stream(uri, encoding, handle), maxBytes, ::stillGranted)
            } catch (failure: Throwable) {
                release(handle)
                throw failure
            }
        } finally {
            if (!ownedByStream) descriptor.close()
        }
    }

    private fun advance(next: Continuation.Stream, maxBytes: Int, granted: () -> Boolean): DocumentReadPage {
        val handle = next.handle
        try {
            require(granted() && handle.sameDescriptorVersion()) { "changed-or-revoked" }
            val slice = handle.reader.next(maxBytes, next.encoding, granted)
            require(granted() && handle.sameDescriptorVersion()) { "changed-or-revoked" }
            if (slice.eof) release(handle)
            val cursor = if (slice.eof) null else grantCursor(next)
            return result(slice, next.encoding, handle.length, cursor, seekable = false)
        } catch (failure: Throwable) {
            release(handle)
            throw failure
        }
    }

    private fun result(slice: DocumentReadPages.Slice, encoding: String, length: Long?, cursor: String?, seekable: Boolean): DocumentReadPage {
        val digest = DocumentBytes.digest(slice.bytes)
        val content = slice.text ?: Base64.encodeToString(slice.bytes, Base64.NO_WRAP)
        return DocumentReadPage(
            content, encoding, slice.offset, slice.bytes.size, length ?: slice.end.takeIf { slice.eof },
            slice.eof, cursor, digest, digest.takeIf { slice.eof && slice.offset == 0L }, cursor != null, seekable,
        )
    }

    private fun grantCursor(next: Continuation): String = synchronized(lock) {
        require(!closed) { "closed-or-revoked" }
        if (continuations.size >= MAX_CURSORS) {
            // Forward cursors own real descriptors, so do not evict them implicitly.
            continuations.entries.firstOrNull { it.value is Continuation.Random }?.key?.let { continuations.remove(it) }
            require(continuations.size < MAX_CURSORS)
        }
        UUID.randomUUID().toString().also { continuations[it] = next }
    }

    private fun release(handle: ForwardHandle) {
        synchronized(lock) {
            openStreams.remove(handle)
            continuations.values.removeAll { it is Continuation.Stream && it.handle === handle }
        }
        handle.close()
    }

    override fun close() {
        val active = synchronized(lock) {
            if (closed) return
            closed = true
            continuations.clear()
            openStreams.toList().also { openStreams.clear() }
        }
        active.forEach(ForwardHandle::closeAsync)
    }

    private data class StatStamp(
        val regular: Boolean,
        val device: Long,
        val inode: Long,
        val size: Long,
        val modified: Long,
        val changed: Long,
        val mtimeNs: Long?,
        val ctimeNs: Long?,
    )

    private data class FileWindow(val stat: StatStamp, val start: Long, val length: Long)

    private class ForwardHandle(
        val reader: DocumentReadPages.Forward,
        private val fd: FileDescriptor,
        private val stamp: StatStamp?,
        val length: Long?,
    ) {
        private val closed = AtomicBoolean(false)
        fun sameDescriptorVersion(): Boolean =
            !closed.get() && (stamp == null || runCatching { stat(fd) == stamp }.getOrDefault(false))

        fun close() {
            if (closed.compareAndSet(false, true)) runCatching { reader.close() }
        }

        /** Mark it unusable now; a provider's native close must not block the UI thread. */
        fun closeAsync() {
            if (closed.compareAndSet(false, true)) {
                STREAM_CLOSER.execute { runCatching { reader.close() } }
            }
        }
    }

    private sealed interface Continuation {
        val uri: Uri
        val encoding: String

        data class Random(
            override val uri: Uri, override val encoding: String, val offset: Long, val window: FileWindow,
        ) : Continuation

        data class Stream(
            override val uri: Uri, override val encoding: String, val handle: ForwardHandle,
        ) : Continuation
    }

    private companion object {
        private const val MAX_CURSORS = 64
        private const val MAX_FORWARD_STREAMS = 2
        private const val CURSOR_LENGTH = 36
        private val STREAM_CLOSER = Executors.newFixedThreadPool(MAX_FORWARD_STREAMS) { task ->
            Thread(task, "superagent-saf-close").apply { isDaemon = true }
        }

        private fun stat(fd: FileDescriptor): StatStamp {
            val stat = Os.fstat(fd)
            return StatStamp(
                OsConstants.S_ISREG(stat.st_mode), stat.st_dev, stat.st_ino, stat.st_size, stat.st_mtime, stat.st_ctime,
                if (Build.VERSION.SDK_INT >= 27) stat.st_mtim.tv_nsec else null,
                if (Build.VERSION.SDK_INT >= 27) stat.st_ctim.tv_nsec else null,
            )
        }
    }
}
