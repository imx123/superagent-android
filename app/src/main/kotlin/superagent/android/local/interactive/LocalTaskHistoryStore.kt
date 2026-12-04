package superagent.android.local.interactive

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * The history of the local tasks of this device, on the disk.
 *
 * The history lives in one file of the private directory of the app, outside of the backup, so a
 * prompt and an answer of this device never travel to another device and never leave the sandbox.
 *
 * **A file is whole or it is not read.** Every write goes to a staging file of the same directory,
 * is flushed to the disk and is only then renamed to the name it carries, so an interrupted write
 * never leaves a half written history behind and a reader never reads one. Writes are serialized
 * by the lock of the store, so two writes that are close together — or that race — leave the file
 * of the last one and never a mixture of the two.
 *
 * **A run that was in flight when the process went away is not a run that ended.** An entry that
 * was written while it ran is read back as interrupted: the store never turns a run whose outcome
 * was never recorded into a completed one, and it never hands back a run to resume.
 *
 * The file holds the prompt and the answer of the person and nothing else: no credential of a
 * model, no endpoint, no key.
 */
internal class LocalTaskHistoryStore(
    private val file: File,
    private val capacity: Int = LocalTaskSession.DEFAULT_CAPACITY,
) {

    init {
        require(capacity in 1..LocalTaskSession.MAX_CAPACITY) { "The history of a local task is bounded" }
    }

    /** The lock of the file. One writer at a time, and a reader never sees a half written file. */
    private val lock = Any()

    /**
     * The history that is on the disk, oldest first.
     *
     * A file that is missing is an empty history. A file that is damaged, or an entry that is not
     * one this build knows, is skipped and never guessed. An entry that was still running is
     * returned as interrupted.
     */
    fun load(): List<LocalTaskEntry> = synchronized(lock) {
        val body = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return@synchronized emptyList()
        val root = runCatching { Json.parseToJsonElement(body) as? JsonArray }.getOrNull()
            ?: return@synchronized emptyList()
        val entries = ArrayList<LocalTaskEntry>()
        val seen = HashSet<Long>()
        for (element in root) {
            val entry = readEntry(element as? JsonObject ?: continue) ?: continue
            if (!seen.add(entry.id)) continue
            entries += entry
        }
        val bounded = if (entries.size <= capacity) entries else entries.subList(entries.size - capacity, entries.size)
        bounded.map { entry ->
            if (entry.phase == LocalTaskPhase.RUNNING) {
                entry.copy(phase = LocalTaskPhase.INTERRUPTED, text = LocalTaskSession.INTERRUPTED_TEXT)
            } else {
                entry
            }
        }
    }

    /**
     * Writes the history in one piece.
     *
     * The newest entries are kept when the history is larger than the capacity, so a file never
     * grows without a limit. The text of an answer is cut to the length the file keeps; the prompt
     * is already bounded by the screen.
     */
    fun save(entries: List<LocalTaskEntry>) = synchronized(lock) {
        val bounded = if (entries.size <= capacity) entries else entries.subList(entries.size - capacity, entries.size)
        writeAtomically(encode(bounded))
    }

    /** Removes the history from the disk. */
    fun clear() = synchronized(lock) {
        file.delete()
        File(file.path + STAGING_SUFFIX).delete()
    }

    // ----------------------------------------------------------------- file

    /** Writes the file in one piece: staging file, flush to the disk, rename. */
    private fun writeAtomically(body: String) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw LocalTaskHistoryException("The history of the local tasks could not be created")
        }
        val staging = File(file.path + STAGING_SUFFIX)
        try {
            FileOutputStream(staging).use { output ->
                output.write(body.toByteArray(StandardCharsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
        } catch (failure: IOException) {
            staging.delete()
            throw LocalTaskHistoryException("The history of the local tasks could not be written", failure)
        }
        try {
            publishFile(staging, file)
        } catch (failure: IOException) {
            staging.delete()
            throw LocalTaskHistoryException("The history of the local tasks could not be published", failure)
        }
    }

    /**
     * Puts the staging file under the name it carries.
     *
     * A host test runs on Windows, where a rename over a file that a reader holds open is refused
     * for a moment. The rename is tried again a few times before the write is given up, so a
     * reader that looks at the file at the very moment of a write never makes a writer fail.
     */
    private fun publishFile(staging: File, target: File) {
        val windows = System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)
        var failure: IOException? = null
        for (attempt in 0 until PUBLISH_ATTEMPTS) {
            try {
                if (staging.renameTo(target)) return
                if (windows) {
                    // This branch is only reachable on the Windows host JVM, never Android/Dalvik.
                    @Suppress("NewApi")
                    Files.move(staging.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                    return
                }
                throw IOException("Could not replace the history file")
            } catch (caught: IOException) {
                failure = caught
                if (attempt + 1 < PUBLISH_ATTEMPTS) {
                    try {
                        Thread.sleep(PUBLISH_WAIT_MILLIS)
                    } catch (interrupted: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw caught
                    }
                }
            }
        }
        throw failure ?: IOException("Could not replace the history file")
    }

    /** The body of the file. */
    private fun encode(entries: List<LocalTaskEntry>): String = buildJsonArray {
        for (entry in entries) {
            add(
                buildJsonObject {
                    put("id", JsonPrimitive(entry.id))
                    put("prompt", JsonPrimitive(entry.prompt.take(LocalTaskSession.MAX_PROMPT_LENGTH)))
                    put("phase", JsonPrimitive(entry.phase.name))
                    put("text", JsonPrimitive(entry.text.take(MAX_TEXT_LENGTH)))
                    put("needsModelConfiguration", JsonPrimitive(entry.needsModelConfiguration))
                },
            )
        }
    }.toString()

    /** One entry of the file, or null when it is not one this build reads. */
    private fun readEntry(root: JsonObject): LocalTaskEntry? {
        val id = root.long("id") ?: return null
        if (id <= 0L) return null
        val prompt = root.text("prompt") ?: return null
        val phase = LocalTaskPhase.values().firstOrNull { it.name == root.text("phase") } ?: return null
        // The state of a run that ended is the state that was written; a run in flight is turned
        // into an interrupted one when the history is read, and never here.
        if (phase == LocalTaskPhase.IDLE) return null
        val text = root.text("text") ?: return null
        val needsModelConfiguration = root.flag("needsModelConfiguration") ?: false
        return LocalTaskEntry(
            id = id,
            prompt = prompt.take(LocalTaskSession.MAX_PROMPT_LENGTH),
            phase = phase,
            text = text.take(MAX_TEXT_LENGTH),
            needsModelConfiguration = needsModelConfiguration,
        )
    }

    private companion object {
        /** The suffix of the staging file of a write. */
        const val STAGING_SUFFIX = ".staging"

        /** The longest text of one answer the file keeps. */
        const val MAX_TEXT_LENGTH = 16 * 1024

        /** The number of times the rename of a write is tried. */
        const val PUBLISH_ATTEMPTS = 40

        /** The time between two tries of the rename of a write. */
        const val PUBLISH_WAIT_MILLIS = 5L
    }
}

/** Raised when the history of the local tasks cannot be read or cannot be written. */
internal class LocalTaskHistoryException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** The text of a field, or null when the field is not a text. */
private fun JsonObject.text(name: String): String? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (!element.isString) return null
    return element.content
}

/** The value of a whole number, or null when the field is not one. */
private fun JsonObject.long(name: String): Long? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (element.isString) return null
    return element.content.toLongOrNull()
}

/** The value of a flag, or null when the field is not a boolean. */
private fun JsonObject.flag(name: String): Boolean? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (element.isString) return null
    return element.content.toBooleanStrictOrNull()
}
