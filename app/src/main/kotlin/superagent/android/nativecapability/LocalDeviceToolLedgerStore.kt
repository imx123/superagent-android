package superagent.android.nativecapability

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
 * The history of the calls of the local device tool, on the disk.
 *
 * The file lives in the private directory of the app, outside of the backup, so the history of
 * this device never travels to another device and never leaves the sandbox.
 *
 * **A record is a proof that a call happened, not a copy of what the call read.** A record holds
 * the name of the tool, the state of the call, the moment, a short safety reason and the session
 * it was bound to — and nothing else: no title of a calendar, no text of a notification, no name
 * of a file, no argument of the model and no credential. A record whose state or whose reason is
 * not one of the closed lists is not read at all, so the file can never put a word on the screen
 * that the gate would not have written itself.
 *
 * **A file is whole or it is not read.** Every write goes to a staging file of the same directory,
 * is flushed to the disk and is only then renamed to the name it carries, and the writes are
 * serialized by the lock of the store, so two writes that are close together — or that race —
 * leave the file of the last one and never a mixture of the two.
 */
internal class LocalDeviceToolLedgerStore(
    private val file: File,
    private val capacity: Int = LocalDeviceToolLedger.DEFAULT_CAPACITY,
) {

    init {
        require(capacity in 1..LocalDeviceToolLedger.MAX_CAPACITY) {
            "The ledger of the local device tool is bounded"
        }
    }

    /** The lock of the file. One writer at a time, and a reader never sees a half written file. */
    private val lock = Any()

    /** The records that are on the disk, oldest first. A missing or damaged file is no history. */
    fun load(): List<LocalDeviceToolRecord> = synchronized(lock) {
        val body = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return@synchronized emptyList()
        val root = runCatching { Json.parseToJsonElement(body) as? JsonArray }.getOrNull()
            ?: return@synchronized emptyList()
        val records = ArrayList<LocalDeviceToolRecord>()
        for (element in root) {
            val record = readRecord(element as? JsonObject ?: continue) ?: continue
            records += record
        }
        val bounded = if (records.size <= capacity) records else records.subList(records.size - capacity, records.size)
        bounded.toList()
    }

    /** Writes the records in one piece, the newest ones kept when there are more than the capacity. */
    fun save(records: List<LocalDeviceToolRecord>) = synchronized(lock) {
        val bounded = if (records.size <= capacity) records else records.subList(records.size - capacity, records.size)
        writeAtomically(encode(bounded))
    }

    // ----------------------------------------------------------------- file

    /** Writes the file in one piece: staging file, flush to the disk, rename. */
    private fun writeAtomically(body: String) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw LocalDeviceToolLedgerException("The history of the local device tool could not be created")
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
            throw LocalDeviceToolLedgerException("The history of the local device tool could not be written", failure)
        }
        try {
            publishFile(staging, file)
        } catch (failure: IOException) {
            staging.delete()
            throw LocalDeviceToolLedgerException("The history of the local device tool could not be published", failure)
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
    private fun encode(records: List<LocalDeviceToolRecord>): String = buildJsonArray {
        for (record in records) {
            add(
                buildJsonObject {
                    put("sessionId", JsonPrimitive(record.sessionId.take(MAX_SESSION_LENGTH)))
                    put("toolName", JsonPrimitive(record.toolName))
                    put("status", JsonPrimitive(record.status))
                    put("reason", JsonPrimitive(record.reason))
                    put("atMillis", JsonPrimitive(record.atMillis))
                },
            )
        }
    }.toString()

    /** One record of the file, or null when it is not one the gate could have written. */
    private fun readRecord(root: JsonObject): LocalDeviceToolRecord? {
        val sessionId = root.text("sessionId") ?: return null
        val toolName = root.text("toolName") ?: return null
        val status = root.text("status") ?: return null
        val reason = root.text("reason") ?: return null
        val atMillis = root.long("atMillis") ?: return null
        if (toolName != LocalDeviceToolArguments.TOOL_NAME) return null
        if (status !in LocalDeviceToolStatus.VALUES) return null
        if (reason.isNotEmpty() && reason !in LocalDeviceToolReason.VALUES) return null
        return LocalDeviceToolRecord(
            sessionId = sessionId.take(MAX_SESSION_LENGTH),
            toolName = toolName,
            status = status,
            reason = reason,
            atMillis = atMillis,
        )
    }

    private companion object {
        /** The suffix of the staging file of a write. */
        const val STAGING_SUFFIX = ".staging"

        /** The longest session a record keeps. */
        const val MAX_SESSION_LENGTH = 128

        /** The number of times the rename of a write is tried. */
        const val PUBLISH_ATTEMPTS = 40

        /** The time between two tries of the rename of a write. */
        const val PUBLISH_WAIT_MILLIS = 5L
    }
}

/** Raised when the history of the local device tool cannot be read or cannot be written. */
internal class LocalDeviceToolLedgerException(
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
