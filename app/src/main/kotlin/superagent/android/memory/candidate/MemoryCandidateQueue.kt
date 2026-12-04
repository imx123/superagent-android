package superagent.android.memory.candidate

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
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import superagent.android.node.NodeConnectionConfig
import superagent.android.node.NodeDigest
import superagent.android.node.NodeJsonWriter

/**
 * The state of the queue of the candidates of this device.
 *
 * The state is what the user interface and the node service show. It says how many
 * candidates wait to be sent, how many the control plane took and how many it refused for
 * good. A candidate the control plane took is **not** a candidate that was approved: the
 * review of the control plane is its own and this device never claims its result.
 */
internal data class MemoryQueueState(
    /** The candidates that wait to be sent. */
    val pending: Int = 0,
    /** The candidates the control plane took; they wait there for their own review. */
    val submitted: Int = 0,
    /** The candidates the control plane refused for good. */
    val needsConfirmation: Int = 0,
    /** The name of the last refusal of the control plane, when there was one. */
    val lastCode: String = "",
    /**
     * Where the last candidate the control plane took waits, when there was one.
     *
     * It is the place the control plane named, never the result of its review: a candidate that
     * the control plane took is not a candidate that was approved.
     */
    val lastStatus: String = "",
    /**
     * The submitted candidates the control plane says still wait for a decision.
     *
     * The four numbers are the review of the candidates this device sent, as the control plane
     * told it. A candidate that was taken is not a candidate that was approved, and a candidate
     * whose review was never learned is counted as unknown and never as approved.
     */
    val reviewPending: Int = 0,
    /** The submitted candidates a person decided for. */
    val reviewApproved: Int = 0,
    /** The submitted candidates a person decided against. */
    val reviewRejected: Int = 0,
    /** The submitted candidates whose review this device does not know. */
    val reviewUnknown: Int = 0,
)

/**
 * The queue of the memory candidates of this device.
 *
 * The queue lives in the private directory of the app and outside of the backup, so a
 * candidate of this device never travels to another device and never leaves the sandbox.
 *
 * **A candidate is on the disk before the person is told that it is saved.** The original
 * intent of the person and the evidence of that intent are written in one piece: a file is
 * written to a staging file of the same directory, flushed to the disk and only then renamed
 * to the name it carries, so an interrupted write never leaves a half written candidate
 * behind and a candidate that was confirmed is never lost.
 *
 * **The queue holds no secret.** It holds the text of the person, the signature of that text
 * and the ids of the intent, of the installation and of the key. It never holds the
 * credential of the node, never holds a private key and never holds the payload of a
 * candidate that is settled: a candidate that the control plane took or refused for good
 * keeps a record without its text and without its signature.
 */
internal class MemoryCandidateQueue(private val directory: File) {

    companion object {
        /** The name of the directory that holds the candidates that wait to be sent. */
        const val PENDING_DIRECTORY = "pending"

        /** The name of the directory that holds the records of the candidates that are settled. */
        const val SETTLED_DIRECTORY = "settled"

        /** The largest number of candidates that wait in the queue. */
        const val MAX_PENDING = 128

        /** The number of candidates that are returned when no other number is asked for. */
        const val DEFAULT_LIMIT = 32

        /** The salt of the digest of a partition. It is a constant, so the partition is stable. */
        private const val PARTITION_SALT = "superagent.memory.candidate.partition.v1"

        /** The suffix of the staging file of a write. */
        private const val STAGING_SUFFIX = ".staging"
        private val locks = Array(32) { Any() }

        /**
         * The directory of one partition.
         *
         * The digest hides the origin, which may be a private address, and it is stable, so
         * the same node of the same control plane always names the same queue. Two nodes and
         * two deployments never share a queue.
         */
        fun partition(origin: String, nodeId: String): String = NodeDigest.sha256Hex(
            listOf(PARTITION_SALT, origin.trim().trimEnd('/').lowercase(), nodeId.trim())
                .joinToString(separator = "|"),
        )

        /** Opens the queue of one node of one control plane. */
        fun open(context: Context, config: NodeConnectionConfig): MemoryCandidateQueue =
            open(context, memoryControlOrigin(config), config.nodeId)

        /**
         * Opens the queue of one node of one control plane by its origin.
         *
         * The screen that shows the queue never reads the credential of the node, so it opens
         * the queue by the origin and the name of the node alone.
         */
        fun open(context: Context, origin: String, nodeId: String): MemoryCandidateQueue {
            val root = File(
                File(context.noBackupFilesDir, MemoryInstallationStore.DIRECTORY_NAME),
                partition(origin, nodeId),
            )
            return MemoryCandidateQueue(root)
        }
    }

    /** The lock of the queue. */
    private val lock = locks[(directory.absolutePath.hashCode() and Int.MAX_VALUE) % locks.size]

    /**
     * Puts one candidate in the queue.
     *
     * The candidate is on the disk when this returns, so the caller may tell the person that
     * it is saved. A candidate that is already in the queue under the same intent is not
     * written twice, so a candidate that is scanned again after a crash of the process is
     * never sent as a second candidate.
     */
    fun enqueue(entry: MemoryCandidateEntry): Boolean = synchronized(lock) {
        if (!isMemoryToken(entry.intentId)) {
            throw MemoryCandidateStoreException("The name of the intent is not usable")
        }
        val target = pendingFile(entry.intentId)
        if (target.isFile || settledFile(entry.intentId).isFile) return@synchronized false
        val waiting = pendingLocked()
        if (waiting.size >= MAX_PENDING) {
            throw MemoryCandidateStoreException("The queue of the memory candidates is full")
        }
        writeAtomically(target, encodeEntry(entry))
        true
    }

    /**
     * The candidates that wait to be sent, in the order they were confirmed.
     *
     * The number of candidates is bounded, so a caller never walks a list that grows without
     * a limit.
     */
    fun pending(limit: Int = DEFAULT_LIMIT): List<MemoryCandidateEntry> = synchronized(lock) {
        val waiting = pendingLocked()
        if (waiting.size <= limit) waiting else waiting.subList(0, limit)
    }

    /**
     * The records of the candidates that are settled, the newest first.
     *
     * A record never holds the text of a candidate, so the list may be shown to the person
     * without leaking what was said.
     */
    fun settled(limit: Int = DEFAULT_LIMIT): List<MemoryCandidateRecord> = synchronized(lock) {
        val records = settledLocked()
        val ordered = records.sortedByDescending { it.createdAt }
        if (ordered.size <= limit) ordered else ordered.subList(0, limit)
    }

    /**
     * The records of the candidates the control plane took whose review may still change.
     *
     * A record whose review is final — a person decided, or the control plane said it cannot say —
     * is not returned, so a question is never asked twice about a thing that will not change. A
     * record of an older build carries no review at all and is returned: this device does not know
     * what was decided about it yet.
     */
    fun awaitingReview(limit: Int = DEFAULT_LIMIT): List<MemoryCandidateRecord> = synchronized(lock) {
        val ordered = settledLocked()
            .filter { it.state == MemoryCandidateState.SUBMITTED && !MemoryIngressReview.isFinal(it.review) }
            .sortedBy { it.createdAt }
        if (ordered.size <= limit) ordered else ordered.subList(0, limit)
    }

    /**
     * Remembers that a candidate was sent at least once.
     *
     * The next round asks the control plane for the receipt of the intent before it sends it
     * again, so a candidate whose answer was lost is never sent blindly a second time.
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
     * Remembers the last refusal of the control plane for one candidate.
     *
     * The name of the refusal is written down and nothing else: no text of the candidate and no
     * answer of the control plane, so the state of the queue may be shown to the user as it is.
     * The candidate stays in the queue, because a refusal that may pass - a key that is not
     * registered yet, for example - must not throw the statement of the person away.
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
     * Settles one candidate and keeps its record.
     *
     * The record is written before the candidate leaves the queue, so a crash between the two
     * writes leaves a candidate that is sent again and not a candidate that is lost. A
     * candidate that is sent again under the same intent gets the same receipt from the
     * control plane, so the record that is written twice is the same record.
     */
    fun settle(
        entry: MemoryCandidateEntry,
        state: MemoryCandidateState,
        receiptStatus: String,
        reason: String,
    ): Boolean = synchronized(lock) {
        val record = MemoryCandidateRecord(
            intentId = entry.intentId,
            installationId = entry.installationId,
            keyId = entry.keyId,
            scopeType = entry.scopeType,
            scopeId = entry.scopeId,
            sourceKind = entry.sourceKind,
            dispositionId = entry.dispositionId,
            createdAt = entry.createdAt,
            state = state,
            receiptStatus = receiptStatus,
            reason = reason,
        )
        val target = settledFile(entry.intentId)
        if (target.isFile) return@synchronized pendingFile(entry.intentId).delete()
        writeAtomically(target, encodeRecord(record))
        pendingFile(entry.intentId).delete()
        true
    }

    /**
     * Remembers what the control plane said was decided about one settled candidate.
     *
     * The record keeps the state of the review and nothing else: no text of the candidate, no
     * note of a reviewer and no id of a memory. A state that is not one of the closed list is not
     * written, so a record never holds a word this protocol does not know. A candidate that is
     * not settled, or that was refused for good, is left alone: there is no review to remember.
     */
    fun markReview(intentId: String, review: String): Boolean = synchronized(lock) {
        if (!MemoryIngressReview.VALUES.contains(review)) return@synchronized false
        val file = settledFile(intentId)
        if (!file.isFile) return@synchronized false
        val record = readRecord(file) ?: return@synchronized false
        if (record.state != MemoryCandidateState.SUBMITTED) return@synchronized false
        if (record.review == review) return@synchronized true
        writeAtomically(file, encodeRecord(record.copy(review = review)))
        true
    }

    /** The state of the queue, as the user interface and the node service show it. */
    fun summary(): MemoryQueueState = synchronized(lock) {
        val waiting = pendingLocked()
        val records = settledLocked()
        var submitted = 0
        var needsConfirmation = 0
        var lastCode = ""
        var newest = ""
        var lastStatus = ""
        var newestStatus = ""
        var reviewPending = 0
        var reviewApproved = 0
        var reviewRejected = 0
        var reviewUnknown = 0
        for (record in records) {
            when (record.state) {
                MemoryCandidateState.SUBMITTED -> submitted += 1
                MemoryCandidateState.NEEDS_CONFIRMATION -> needsConfirmation += 1
                MemoryCandidateState.PENDING -> Unit
            }
            if (record.state == MemoryCandidateState.SUBMITTED) {
                when (record.review) {
                    MemoryIngressReview.PENDING -> reviewPending += 1
                    MemoryIngressReview.APPROVED -> reviewApproved += 1
                    MemoryIngressReview.REJECTED -> reviewRejected += 1
                    // A record that never learned the review, and a record the control plane
                    // answered `unknown` with, are both shown as unknown.
                    else -> reviewUnknown += 1
                }
            }
            if (record.reason.isNotEmpty() && record.createdAt >= newest) {
                newest = record.createdAt
                lastCode = record.reason
            }
            if (record.state == MemoryCandidateState.SUBMITTED &&
                record.receiptStatus.isNotEmpty() &&
                record.createdAt >= newestStatus
            ) {
                newestStatus = record.createdAt
                lastStatus = record.receiptStatus
            }
        }
        // A candidate that waits for its turn may carry the last refusal of the control plane,
        // and that refusal is the newest thing that happened to the queue.
        for (entry in waiting) {
            if (entry.lastCode.isNotEmpty() && entry.createdAt >= newest) {
                newest = entry.createdAt
                lastCode = entry.lastCode
            }
        }
        MemoryQueueState(
            pending = waiting.size,
            submitted = submitted,
            needsConfirmation = needsConfirmation,
            lastCode = lastCode,
            lastStatus = lastStatus,
            reviewPending = reviewPending,
            reviewApproved = reviewApproved,
            reviewRejected = reviewRejected,
            reviewUnknown = reviewUnknown,
        )
    }

    // ----------------------------------------------------------------- files

    /** The candidates that wait to be sent. */
    private fun pendingLocked(): List<MemoryCandidateEntry> {
        val directory = File(directory, PENDING_DIRECTORY)
        val files = directory.listFiles() ?: return emptyList()
        val entries = ArrayList<MemoryCandidateEntry>()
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

    /** The records of the candidates that are settled. */
    private fun settledLocked(): List<MemoryCandidateRecord> {
        val directory = File(directory, SETTLED_DIRECTORY)
        val files = directory.listFiles() ?: return emptyList()
        val records = ArrayList<MemoryCandidateRecord>()
        for (file in files) {
            if (!file.isFile) continue
            if (file.name.endsWith(STAGING_SUFFIX)) continue
            val record = readRecord(file) ?: continue
            records += record
        }
        return records
    }

    /** The file that holds the candidate of the given intent. */
    private fun pendingFile(intentId: String): File {
        if (!isMemoryToken(intentId)) {
            throw MemoryCandidateStoreException("The name of the intent is not usable")
        }
        return File(File(directory, PENDING_DIRECTORY), intentId + ".json")
    }

    /** The file that holds the record of the candidate of the given intent. */
    private fun settledFile(intentId: String): File {
        if (!isMemoryToken(intentId)) {
            throw MemoryCandidateStoreException("The name of the intent is not usable")
        }
        return File(File(directory, SETTLED_DIRECTORY), intentId + ".json")
    }

    /**
     * Writes a file in one piece.
     *
     * The bytes are written to a staging file, flushed to the disk and only then renamed to
     * the name they belong to, so an interrupted write never leaves a half written file
     * behind and a reader never reads a half written file.
     */
    private fun writeAtomically(target: File, body: String) {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw MemoryCandidateStoreException("The queue of the memory candidates could not be created")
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
            throw MemoryCandidateStoreException("The candidate could not be written", failure)
        }
        try {
            publishFile(staging, target)
        } catch (failure: IOException) {
            staging.delete()
            throw MemoryCandidateStoreException("The candidate could not be published", failure)
        }
    }

    @SuppressLint("NewApi") // The java.nio path is used by Windows host tests.
    private fun publishFile(staging: File, target: File) {
        if (staging.renameTo(target)) return
        if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
            Files.move(staging.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            return
        }
        throw IOException("Could not replace the candidate file")
    }

    /** Reads a candidate from the disk. A file that is damaged is skipped, never guessed. */
    private fun readEntry(file: File): MemoryCandidateEntry? {
        val body = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val intentId = root.text("intentId") ?: return null
        val installationId = root.text("installationId") ?: return null
        val keyId = root.text("keyId") ?: return null
        val scopeType = root.text("scopeType") ?: return null
        val scopeId = root.text("scopeId") ?: return null
        val content = root.text("content") ?: return null
        val signature = root.text("signature") ?: return null
        val sourceKind = root.text("sourceKind") ?: return null
        val dispositionId = root.text("dispositionId") ?: return null
        val createdAt = root.text("createdAt") ?: return null
        val attempted = root.flag("attempted") ?: return null
        // A file of an older build carries no code of a refusal; the candidate is read anyway.
        val lastCode = root.text("lastCode").orEmpty()
        val kind = MemoryCandidateSourceKind.values().firstOrNull { it.wire == sourceKind } ?: return null
        if (!isMemoryToken(intentId)) return null
        return MemoryCandidateEntry(
            intentId = intentId,
            installationId = installationId,
            keyId = keyId,
            scopeType = scopeType,
            scopeId = scopeId,
            content = content,
            signature = signature,
            sourceKind = kind,
            dispositionId = dispositionId,
            createdAt = createdAt,
            attempted = attempted,
            lastCode = lastCode,
        )
    }

    /** Reads a record from the disk. A file that is damaged is skipped, never guessed. */
    private fun readRecord(file: File): MemoryCandidateRecord? {
        val body = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val intentId = root.text("intentId") ?: return null
        val installationId = root.text("installationId") ?: return null
        val keyId = root.text("keyId") ?: return null
        val scopeType = root.text("scopeType") ?: return null
        val scopeId = root.text("scopeId") ?: return null
        val sourceKind = root.text("sourceKind") ?: return null
        val dispositionId = root.text("dispositionId") ?: return null
        val createdAt = root.text("createdAt") ?: return null
        val state = root.text("state") ?: return null
        val receiptStatus = root.text("receiptStatus") ?: return null
        val reason = root.text("reason") ?: return null
        val kind = MemoryCandidateSourceKind.values().firstOrNull { it.wire == sourceKind } ?: return null
        val settled = MemoryCandidateState.values().firstOrNull { it.wire == state } ?: return null
        if (!isMemoryToken(intentId)) return null
        // A record of an older build carries no review, and a review that is not one of the closed
        // list is not a review: the record is read anyway and this device keeps saying it does
        // not know.
        val review = MemoryIngressReview.of(root.text("review"))
        return MemoryCandidateRecord(
            intentId = intentId,
            installationId = installationId,
            keyId = keyId,
            scopeType = scopeType,
            scopeId = scopeId,
            sourceKind = kind,
            dispositionId = dispositionId,
            createdAt = createdAt,
            state = settled,
            receiptStatus = receiptStatus,
            reason = reason,
            review = review,
        )
    }

    /** The body of one candidate on the disk. */
    private fun encodeEntry(entry: MemoryCandidateEntry): String {
        val body = NodeJsonWriter()
        body.put("intentId", entry.intentId)
        body.put("installationId", entry.installationId)
        body.put("keyId", entry.keyId)
        body.put("scopeType", entry.scopeType)
        body.put("scopeId", entry.scopeId)
        body.put("content", entry.content)
        body.put("signature", entry.signature)
        body.put("sourceKind", entry.sourceKind.wire)
        body.put("dispositionId", entry.dispositionId)
        body.put("createdAt", entry.createdAt)
        body.put("attempted", entry.attempted)
        body.put("lastCode", entry.lastCode)
        return body.build()
    }

    /** The body of one record on the disk. */
    private fun encodeRecord(record: MemoryCandidateRecord): String {
        val body = NodeJsonWriter()
        body.put("intentId", record.intentId)
        body.put("installationId", record.installationId)
        body.put("keyId", record.keyId)
        body.put("scopeType", record.scopeType)
        body.put("scopeId", record.scopeId)
        body.put("sourceKind", record.sourceKind.wire)
        body.put("dispositionId", record.dispositionId)
        body.put("createdAt", record.createdAt)
        body.put("state", record.state.wire)
        body.put("receiptStatus", record.receiptStatus)
        body.put("reason", record.reason)
        body.put("review", record.review)
        return body.build()
    }
}

/** Raised when the queue of the memory candidates cannot be read or cannot be written. */
internal class MemoryCandidateStoreException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * The origin of the control plane of a configuration, in one canonical form.
 *
 * The origin is the part of the endpoint that names the deployment, so two configurations
 * that name the same deployment share one queue. The credential is never part of it.
 */
internal fun memoryControlOrigin(config: NodeConnectionConfig): String =
    memoryControlOriginOf(config.endpoint)

/**
 * The origin of a control plane, in one canonical form.
 *
 * The origin is the part of the endpoint that names the deployment, so two endpoints that
 * name the same deployment share one queue.
 */
internal fun memoryControlOriginOf(endpoint: String): String {
    val parsed = runCatching { endpoint.trim().toHttpUrlOrNull() }.getOrNull()
    if (parsed != null && parsed.isHttps) return parsed.toString().trimEnd('/')
    return endpoint.trim().trimEnd('/').lowercase()
}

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
