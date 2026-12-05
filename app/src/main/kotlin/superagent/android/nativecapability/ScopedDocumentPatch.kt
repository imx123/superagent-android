package superagent.android.nativecapability

/** The only write shapes supported by this editor. An interior length change would move unrelated bytes. */
internal class BytePatch private constructor(
    val offset: Long,
    val beforeLength: Int,
    val expectedSize: Long,
    val beforeSha256: String,
    bytes: ByteArray,
) {
    private val payload = bytes.copyOf()
    fun replacement() = payload.copyOf()
    val resultingSize: Long = if (offset + beforeLength == expectedSize) offset + payload.size else expectedSize

    companion object {
        const val MAX_EDIT_BYTES = 16384
        private val sha256 = Regex("[a-f0-9]{64}")

        fun create(offset: Long, beforeLength: Long, expectedSize: Long, beforeSha256: String, bytes: ByteArray): BytePatch {
            require(expectedSize >= 0 && offset in 0..expectedSize)
            require(beforeLength in 0L..MAX_EDIT_BYTES.toLong() && beforeLength <= expectedSize - offset)
            require(bytes.size <= MAX_EDIT_BYTES && beforeSha256.matches(sha256))
            require(beforeLength == bytes.size.toLong() || offset + beforeLength == expectedSize) {
                "An interior edit must not change the length"
            }
            require(offset <= Long.MAX_VALUE - bytes.size) { "Position overflow" }
            return BytePatch(offset, beforeLength.toInt(), expectedSize, beforeSha256, bytes)
        }
    }
}

internal data class PatchFileVersion(
    val dev: Long, val inode: Long, val size: Long, val mtime: Long, val ctime: Long,
    val mtimeNanos: Long = 0, val ctimeNanos: Long = 0,
) {
    fun sameFile(other: PatchFileVersion) = dev == other.dev && inode == other.inode
}

/** Read by position only. Implementations must never create/truncate the file when opened. */
internal interface PatchFileHandle {
    fun version(): PatchFileVersion
    fun readExactly(offset: Long, length: Int): ByteArray
    fun writeExactly(offset: Long, bytes: ByteArray, live: () -> Boolean)
    fun truncate(size: Long)
    fun sync()
}
internal interface PatchFileAccess {
    fun <T> open(writable: Boolean, action: (PatchFileHandle) -> T): T
}

internal sealed interface PatchPreviewResult {
    data class Rejected(val reason: String) : PatchPreviewResult
    data class Proposed(val prepared: PreparedBytePatch) : PatchPreviewResult
}

/** Capture the exact original range inside a verified file version; never contains the rest of the file. */
internal class PreparedBytePatch internal constructor(
    internal val access: PatchFileAccess,
    internal val version: PatchFileVersion,
    internal val patch: BytePatch,
    before: ByteArray,
) {
    private val original = before.copyOf()
    fun original() = original.copyOf()
    private val once = java.util.concurrent.atomic.AtomicBoolean()
    internal fun consume() = once.compareAndSet(false, true)
}

internal object ScopedDocumentPatch {
    fun preview(file: PatchFileAccess, patch: BytePatch, live: () -> Boolean): PatchPreviewResult {
        if (!live()) return PatchPreviewResult.Rejected("not-authorized")
        return try {
            file.open(writable = false) { fd ->
                val version = fd.version()
                if (version.size != patch.expectedSize) return@open PatchPreviewResult.Rejected("original-changed")
                val before = fd.readExactly(patch.offset, patch.beforeLength)
                if (DocumentBytes.digest(before) != patch.beforeSha256 || fd.version() != version)
                    return@open PatchPreviewResult.Rejected("original-changed")
                if (!live()) return@open PatchPreviewResult.Rejected("not-authorized")
                if (before.contentEquals(patch.replacement())) return@open PatchPreviewResult.Rejected("unchanged")
                PatchPreviewResult.Proposed(PreparedBytePatch(file, version, patch, before))
            }
        } catch (_: Exception) {
            PatchPreviewResult.Rejected("provider-refused")
        }
    }

    /** Only the one-shot host confirmation can call this path. No retry or rollback after mutation starts. */
    fun apply(prepared: PreparedBytePatch, live: () -> Boolean): String {
        if (!prepared.consume() || !live()) return "not-authorized"
        val patch = prepared.patch
        val replacement = patch.replacement()
        var started = false
        return try {
            val written = prepared.access.open(writable = true) { fd ->
                if (!live()) return@open null
                if (fd.version() != prepared.version ||
                    !fd.readExactly(patch.offset, patch.beforeLength).contentEquals(prepared.original()) ||
                    fd.version() != prepared.version
                ) return@open null
                if (!live()) return@open null

                started = true
                if (replacement.isNotEmpty()) fd.writeExactly(patch.offset, replacement, live)
                // Only an explicitly approved EOF-tail shrink can shorten this file.
                if (patch.resultingSize < patch.expectedSize) {
                    check(live())
                    fd.truncate(patch.resultingSize)
                }
                check(live())
                fd.sync()
                val version = fd.version()
                check(prepared.version.sameFile(version) && version.size == patch.resultingSize)
                check(fd.readExactly(patch.offset, replacement.size).contentEquals(replacement) && fd.version() == version)
                version
            } ?: return if (!live()) "not-authorized" else "original-changed"

            // Provider commits may be deferred until close. Prove exact range and size again from a fresh handle.
            val verified = live() && prepared.access.open(writable = false) { fd ->
                fd.version() == written &&
                    fd.readExactly(patch.offset, replacement.size).contentEquals(replacement) &&
                    fd.version() == written &&
                    live()
            }
            if (verified) "written" else "write-unconfirmed-inspect-file"
        } catch (_: Exception) {
            if (started) "write-unconfirmed-inspect-file" else "provider-refused"
        }
    }
}
