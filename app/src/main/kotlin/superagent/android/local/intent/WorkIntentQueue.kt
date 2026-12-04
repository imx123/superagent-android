package superagent.android.local.intent

import android.annotation.SuppressLint
import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import superagent.android.memory.candidate.isMemoryToken
import superagent.android.memory.candidate.memoryControlOrigin
import superagent.android.memory.candidate.memoryControlOriginOf
import superagent.android.node.NodeConnectionConfig
import superagent.android.node.NodeDigest
import superagent.android.node.NodeJsonWriter

/**
 * The state of the queue of the intents of this device.
 *
 * The state is what the user interface and the node service show. It says how many intents wait
 * to be sent, how many the control plane holds and how many it refused for good. An intent the
 * control plane holds is **not** a task that ran: what became of it is the word of the control
 * plane's own durable data, and this device never claims more than that.
 */
internal data class WorkIntentQueueState(
    /** The intents that wait to be sent. */
    val pending: Int = 0,
    /** The intents the control plane holds. */
    val accepted: Int = 0,
    /** The intents the control plane refused for good. */
    val needsConfirmation: Int = 0,
    /** The name of the last refusal of the control plane, when there was one. */
    val lastCode: String = "",
    /** How far the newest intent the control plane holds got. */
    val lastDispatch: String = "",
    /** The durable state word of the control plane for that intent. */
    val lastQueue: String = "",
    /** The Ticket the control plane's own rules created or addressed for that intent, when there is one. */
    val lastTicketId: String = "",
)

/**
 * The queue of the intents of this device.
 *
 * The queue lives in the private directory of the app and outside of the backup, so an intent of
 * this device never travels to another device and never leaves the sandbox. It is partitioned by
 * the origin of the control plane and by the name of the node, so two deployments and two nodes
 * never share a queue and an intent can never be sent to a control plane it was not made for.
 *
 * **An intent is on the disk before the person is told that it is saved.** The original intent of
 * the person and the evidence of that intent are written in one piece: a file is written to a
 * staging file of the same directory, flushed to the disk and only then renamed to the name it
 * carries, so an interrupted write never leaves a half written intent behind and an intent that
 * was confirmed is never lost.
 *
 * **The queue holds no secret.** It holds the words of the person, the signature of those words
 * and the ids of the intent, of the installation and of the key. It never holds the credential of
 * the node, never holds a private key and never holds the words of an intent that is settled: an
 * intent that the control plane took or refused for good keeps a record without its words and
 * without its signature.
 */
internal class WorkIntentQueue(private val directory: File) {

    companion object {
        /** The name of the directory that holds the intents that wait to be sent. */
        const val PENDING_DIRECTORY = "pending"

        /** The name of the directory that holds the records of the intents that are settled. */
        const val SETTLED_DIRECTORY = "settled"

        /** The largest number of intents that wait in the queue. */
        const val MAX_PENDING = 128

        /** The number of intents that are returned when no other number is asked for. */
        const val DEFAULT_LIMIT = 32

        /** The name of the directory of the intents of this app. */
        const val DIRECTORY_NAME = "work-intent"

        /** The salt of the digest of a partition. It is a constant, so the partition is stable. */
        private const val PARTITION_SALT = "superagent.work.intent.partition.v1"

        /** The suffix of the staging file of a write. */
        private const val STAGING_SUFFIX = ".staging"
        private val locks = Array(32) { Any() }

        /**
         * The directory of one partition.
         *
         * The digest hides the origin, which may be a private address, and it is stable, so the
         * same node of the same control plane always names the same queue. Two nodes and two
         * deployments never share a queue.
         */
        fun partition(origin: String, nodeId: String): String = NodeDigest.sha256Hex(
            listOf(PARTITION_SALT, origin.trim().trimEnd('/').lowercase(), nodeId.trim())
                .joinToString(separator = "|"),
        )

        /** Opens the queue of one node of one control plane. */
        fun open(context: Context, config: NodeConnectionConfig): WorkIntentQueue =
            open(context, memoryControlOrigin(config), config.nodeId)

        /**
         * Opens the queue of one node of one control plane by its origin.
         *
         * The screen that shows the queue never reads the credential of the node, so it opens the
         * queue by the origin and the name of the node alone.
         */
        fun open(context: Context, origin: String, nodeId: String): WorkIntentQueue {
            val root = File(File(context.noBackupFilesDir, DIRECTORY_NAME), partition(origin, nodeId))
            return WorkIntentQueue(root)
        }
    }

    /** The lock of the queue. */
    private val lock = locks[(directory.absolutePath.hashCode() and Int.MAX_VALUE) % locks.size]

    /**
     * Puts one intent in the queue.
     *
     * The intent is on the disk when this returns, so the caller may tell the person that it is
     * saved. An intent that is already in the queue under the same UUID is not written twice, so
     * an intent that is confirmed again after a crash of the process is never sent as a second
     * intent.
     */
    fun enqueue(entry: WorkIntentEntry): Boolean = synchronized(lock) {
        if (!isMemoryToken(entry.intentId)) {
            throw WorkIntentStoreException("The name of the intent is not usable")
        }
        val target = pendingFile(entry.intentId)
        if (target.isFile || settledFile(entry.intentId).isFile) return@synchronized false
        val waiting = pendingLocked()
        if (waiting.size >= MAX_PENDING) {
            throw WorkIntentStoreException("The queue of the intents is full")
        }
        writeAtomically(target, encodeEntry(entry))
        true
    }

    /**
     * The intents that wait to be sent, in the order they were confirmed.
     *
     * The number of intents is bounded, so a caller never walks a list that grows without a limit.
     */
    fun pending(limit: Int = DEFAULT_LIMIT): List<WorkIntentEntry> = synchronized(lock) {
        val waiting = pendingLocked()
        if (waiting.size <= limit) waiting else waiting.subList(0, limit)
    }

    /**
     * The records of the intents that are settled, the newest first.
     *
     * A record never holds the words of an intent, so the list may be shown to the person without
     * writing down what was said a second time.
     */
    fun settled(limit: Int = DEFAULT_LIMIT): List<WorkIntentRecord> = synchronized(lock) {
        val records = settledLocked()
        val ordered = records.sortedByDescending { it.createdAt }
        if (ordered.size <= limit) ordered else ordered.subList(0, limit)
    }

    /**
     * Remembers that an intent was sent at least once.
     *
     * The next round asks the control plane for the receipt of the intent before it sends it
     * again, so an intent whose answer was lost is never sent blindly a second time.
     */
    fun markAttempted(intentId: String): Boolean = synchronized(lock) {
        val file = pendingFile(intentId)
        if (!file.isFile) return@synchronized false
        val entry = readEntry(file) ?: return@synchronized false
        if (entry.attempted) return@synchronized true
        writeAtomically(file, encodeEntry(entry.copy(attempted = true)))
        true
    }

    /**
     * Remembers the last refusal of the control plane for one intent.
     *
     * The name of the refusal is written down and nothing else: no words and no answer of the
     * control plane, so the state of the queue may be shown to the user as it is. The intent stays
     * in the queue, because a refusal that may pass — a key that is not registered yet, for
     * example — must not throw the words of the person away.
     */
    fun markRefusal(intentId: String, code: String): Boolean = synchronized(lock) {
        if (code.isEmpty()) return@synchronized false
        val file = pendingFile(intentId)
        if (!file.isFile) return@synchronized false
        val entry = readEntry(file) ?: return@synchronized false
        if (entry.lastCode == code) return@synchronized true
        writeAtomically(file, encodeEntry(entry.copy(lastCode = code)))
        true
    }

    /**
     * Settles one intent and keeps its record.
     *
     * The record is written before the intent leaves the queue, so a crash between the two writes
     * leaves an intent that is sent again and not an intent that is lost. An intent that is sent
     * again under the same UUID gets the same receipt from the control plane, so the record that
     * is written twice is the same record.
     */
    fun settle(
        entry: WorkIntentEntry,
        state: WorkIntentState,
        dispatch: String,
        path: String,
        queue: String,
        ticketId: String,
        reason: String,
        settledAt: String,
    ): Boolean = synchronized(lock) {
        val record = WorkIntentRecord(
            intentId = entry.intentId,
            installationId = entry.installationId,
            keyId = entry.keyId,
            createdAt = entry.createdAt,
            state = state,
            dispatch = dispatch,
            path = path,
            queue = queue,
            ticketId = ticketId,
            reason = reason,
            settledAt = settledAt,
        )
        val target = settledFile(entry.intentId)
        if (target.isFile) return@synchronized pendingFile(entry.intentId).delete()
        writeAtomically(target, encodeRecord(record))
        pendingFile(entry.intentId).delete()
        true
    }

    /**
     * Brings the record of a settled intent up to date with what the control plane says now.
     *
     * It is a read of the control plane's durable data and nothing else: no intent is sent by it,
     * and the words are not written down again. A control plane that no longer holds the intent is
     * a fact too, and it is written down as the refusal it is: the person has to confirm again.
     */
    fun refreshSettled(
        intentId: String,
        dispatch: String,
        path: String,
        queue: String,
        ticketId: String,
        reason: String,
    ): Boolean = synchronized(lock) {
        val file = settledFile(intentId)
        if (!file.isFile) return@synchronized false
        val record = readRecord(file) ?: return@synchronized false
        val state = if (reason.isNotEmpty()) WorkIntentState.NEEDS_CONFIRMATION else record.state
        val updated = record.copy(
            state = state,
            dispatch = dispatch,
            path = path,
            queue = queue,
            ticketId = ticketId,
            reason = if (reason.isNotEmpty()) reason else record.reason,
        )
        if (updated == record) return@synchronized true
        writeAtomically(file, encodeRecord(updated))
        true
    }

    /** The state of the queue, as the user interface and the node service show it. */
    fun summary(): WorkIntentQueueState = synchronized(lock) {
        val waiting = pendingLocked()
        val records = settledLocked()
        var accepted = 0
        var needsConfirmation = 0
        var lastCode = ""
        var newest = ""
        var newestHeld = ""
        var lastDispatch = ""
        var lastQueue = ""
        var lastTicketId = ""
        for (record in records) {
            when (record.state) {
                WorkIntentState.ACCEPTED -> accepted += 1
                WorkIntentState.NEEDS_CONFIRMATION -> needsConfirmation += 1
                WorkIntentState.PENDING -> Unit
            }
            if (record.reason.isNotEmpty() && record.createdAt >= newest) {
                newest = record.createdAt
                lastCode = record.reason
            }
            if (record.state == WorkIntentState.ACCEPTED && record.createdAt >= newestHeld) {
                newestHeld = record.createdAt
                lastDispatch = record.dispatch
                lastQueue = record.queue
                lastTicketId = record.ticketId
            }
        }
        // An intent that waits for its turn may carry the last refusal of the control plane, and
        // that refusal is the newest thing that happened to the queue.
        for (entry in waiting) {
            if (entry.lastCode.isNotEmpty() && entry.createdAt >= newest) {
                newest = entry.createdAt
                lastCode = entry.lastCode
            }
        }
        WorkIntentQueueState(
            pending = waiting.size,
            accepted = accepted,
            needsConfirmation = needsConfirmation,
            lastCode = lastCode,
            lastDispatch = lastDispatch,
            lastQueue = lastQueue,
            lastTicketId = lastTicketId,
        )
    }

    // ----------------------------------------------------------------- files

    /** The intents that wait to be sent. */
    private fun pendingLocked(): List<WorkIntentEntry> {
        val directory = File(directory, PENDING_DIRECTORY)
        val files = directory.listFiles() ?: return emptyList()
        val entries = ArrayList<WorkIntentEntry>()
        for (file in files) {
            if (!file.isFile) continue
            if (file.name.endsWith(STAGING_SUFFIX)) continue
            val entry = readEntry(file) ?: continue
            if (!isMemoryToken(entry.intentId)) continue
            if (settledFile(entry.intentId).isFile) {
                file.delete()
                continue
            }
            entries += entry
        }
        entries.sortWith(compareBy({ it.createdAt }, { it.intentId }))
        return entries
    }

    /** The records of the intents that are settled. */
    private fun settledLocked(): List<WorkIntentRecord> {
        val directory = File(directory, SETTLED_DIRECTORY)
        val files = directory.listFiles() ?: return emptyList()
        val records = ArrayList<WorkIntentRecord>()
        for (file in files) {
            if (!file.isFile) continue
            if (file.name.endsWith(STAGING_SUFFIX)) continue
            val record = readRecord(file) ?: continue
            records += record
        }
        return records
    }

    /** The file that holds the intent of the given UUID. */
    private fun pendingFile(intentId: String): File {
        if (!isMemoryToken(intentId)) {
            throw WorkIntentStoreException("The name of the intent is not usable")
        }
        return File(File(directory, PENDING_DIRECTORY), intentId + ".json")
    }

    /** The file that holds the record of the intent of the given UUID. */
    private fun settledFile(intentId: String): File {
        if (!isMemoryToken(intentId)) {
            throw WorkIntentStoreException("The name of the intent is not usable")
        }
        return File(File(directory, SETTLED_DIRECTORY), intentId + ".json")
    }

    /**
     * Writes a file in one piece.
     *
     * The bytes are written to a staging file, flushed to the disk and only then renamed to the
     * name they belong to, so an interrupted write never leaves a half written file behind and a
     * reader never reads a half written file.
     */
    private fun writeAtomically(target: File, body: String) {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw WorkIntentStoreException("The queue of the intents could not be created")
        }
        val staging = File(target.path + STAGING_SUFFIX)
        try {
            FileOutputStream(staging).use { output ->
                output.write(body.toByteArray(StandardCharsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
        } catch (failure: IOException) {
            staging.delete()
            throw WorkIntentStoreException("The intent could not be written", failure)
        }
        try {
            publishFile(staging, target)
        } catch (failure: IOException) {
            staging.delete()
            throw WorkIntentStoreException("The intent could not be published", failure)
        }
    }

    @SuppressLint("NewApi") // The java.nio path is used by Windows host tests.
    private fun publishFile(staging: File, target: File) {
        if (staging.renameTo(target)) return
        if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
            Files.move(staging.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            return
        }
        throw IOException("Could not replace the intent file")
    }

    /** Reads an intent from the disk. A file that is damaged is skipped, never guessed. */
    private fun readEntry(file: File): WorkIntentEntry? {
        val body = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val intentId = root.text("intentId") ?: return null
        val installationId = root.text("installationId") ?: return null
        val keyId = root.text("keyId") ?: return null
        val text = root.text("text") ?: return null
        val signature = root.text("signature") ?: return null
        val createdAt = root.text("createdAt") ?: return null
        val attempted = root.flag("attempted") ?: return null
        val lastCode = root.text("lastCode").orEmpty()
        if (!isMemoryToken(intentId)) return null
        return WorkIntentEntry(
            intentId = intentId,
            installationId = installationId,
            keyId = keyId,
            text = text,
            signature = signature,
            createdAt = createdAt,
            attempted = attempted,
            lastCode = lastCode,
        )
    }

    /** Reads a record from the disk. A file that is damaged is skipped, never guessed. */
    private fun readRecord(file: File): WorkIntentRecord? {
        val body = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val intentId = root.text("intentId") ?: return null
        val installationId = root.text("installationId") ?: return null
        val keyId = root.text("keyId") ?: return null
        val createdAt = root.text("createdAt") ?: return null
        val state = root.text("state") ?: return null
        val settled = WorkIntentState.values().firstOrNull { it.wire == state } ?: return null
        if (!isMemoryToken(intentId)) return null
        return WorkIntentRecord(
            intentId = intentId,
            installationId = installationId,
            keyId = keyId,
            createdAt = createdAt,
            state = settled,
            dispatch = root.text("dispatch").orEmpty(),
            path = root.text("path").orEmpty(),
            queue = root.text("queue").orEmpty(),
            ticketId = root.text("ticketId").orEmpty(),
            reason = root.text("reason").orEmpty(),
            settledAt = root.text("settledAt").orEmpty(),
        )
    }

    /** The body of one intent on the disk. */
    private fun encodeEntry(entry: WorkIntentEntry): String {
        val body = NodeJsonWriter()
        body.put("intentId", entry.intentId)
        body.put("installationId", entry.installationId)
        body.put("keyId", entry.keyId)
        body.put("text", entry.text)
        body.put("signature", entry.signature)
        body.put("createdAt", entry.createdAt)
        body.put("attempted", entry.attempted)
        body.put("lastCode", entry.lastCode)
        return body.build()
    }

    /** The body of one record on the disk. */
    private fun encodeRecord(record: WorkIntentRecord): String {
        val body = NodeJsonWriter()
        body.put("intentId", record.intentId)
        body.put("installationId", record.installationId)
        body.put("keyId", record.keyId)
        body.put("createdAt", record.createdAt)
        body.put("state", record.state.wire)
        body.put("dispatch", record.dispatch)
        body.put("path", record.path)
        body.put("queue", record.queue)
        body.put("ticketId", record.ticketId)
        body.put("reason", record.reason)
        body.put("settledAt", record.settledAt)
        return body.build()
    }
}

/** Raised when the queue of the intents cannot be read or cannot be written. */
internal class WorkIntentStoreException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** The text of a field, or null when the field is not a text. */
private fun JsonObject.text(name: String): String? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (!element.isString) return null
    return element.content
}

/** The value of a flag, or null when the field is not a boolean. */
private fun JsonObject.flag(name: String): Boolean? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (element.isString) return null
    return element.content.toBooleanStrictOrNull()
}

/** The origin of the control plane of a configuration, in one canonical form. */
internal fun workIntentControlOrigin(config: NodeConnectionConfig): String = memoryControlOrigin(config)

/** The origin of a control plane, in one canonical form. */
internal fun workIntentControlOriginOf(endpoint: String): String = memoryControlOriginOf(endpoint)
