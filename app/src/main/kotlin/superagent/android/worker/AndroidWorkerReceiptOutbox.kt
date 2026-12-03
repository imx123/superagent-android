package superagent.android.worker

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import superagent.android.node.NodeDigest
import superagent.android.node.NodeJsonWriter

/**
 * The outcome of one terminal session of a worker.
 *
 * A receipt is the only thing the worker tells the control plane about a finished or lost
 * session. It carries the identity of the session, the identity of the node that ran it and
 * the identity of the assignment it belonged to, so the control plane can match the receipt
 * with the session it started.
 *
 * The receipt carries no secret and no free form content. Every value is either an identity
 * of the node, an identity of the session or the outcome of the session, so a receipt can be
 * written to the disk of the device and read back without ever leaking a credential.
 */
internal data class AndroidWorkerTerminalReceipt(
    /** The node the session ran on. */
    val nodeId: String,
    /** The backend of the node, for example `android-native`. */
    val backendId: String,
    /** The ticket of the session. */
    val ticketId: String,
    /** The assignment the session belonged to. */
    val assignmentId: String,
    /** The control session that opened the ticket. */
    val controlSessionId: String,
    /** The outcome of the session. */
    val status: AndroidWorkerTerminalReceiptStatus,
    /** The instant of the outcome, as an ISO instant in UTC. */
    val at: String,
    /** The boot of the device the session ran on. */
    val bootId: String,
    /** The event of the node that carried the outcome, as a number of the control plane. */
    val eventId: Long,
    /** The epoch of the assignment the session belonged to. */
    val assignmentEpoch: Long,
    /** The epoch of the lifecycle of the session. */
    val sessionLifecycleEpoch: Long,
) {
    init {
        require(AndroidWorkerTerminalReceiptId.isToken(nodeId)) { "The node id of a receipt is not a usable token" }
        require(AndroidWorkerTerminalReceiptId.isToken(backendId)) { "The backend id of a receipt is not a usable token" }
        require(AndroidWorkerTerminalReceiptId.isToken(ticketId)) { "The ticket id of a receipt is not a usable token" }
        require(AndroidWorkerTerminalReceiptId.isToken(assignmentId)) { "The assignment id of a receipt is not a usable token" }
        require(AndroidWorkerTerminalReceiptId.isToken(controlSessionId)) { "The control session id of a receipt is not a usable token" }
        require(AndroidWorkerTerminalReceiptId.isToken(bootId)) { "The boot id of a receipt is not a usable token" }
        require(AndroidWorkerTerminalReceiptId.isEventId(eventId)) { "The event id of a receipt is out of range" }
        require(AndroidWorkerTerminalReceiptId.isInstant(at)) { "The instant of a receipt is not an ISO instant" }
        require(AndroidWorkerTerminalReceiptId.isEpoch(assignmentEpoch)) { "The assignment epoch of a receipt is out of range" }
        require(AndroidWorkerTerminalReceiptId.isEpoch(sessionLifecycleEpoch)) { "The session lifecycle epoch of a receipt is out of range" }
    }

    /**
     * The identity of the receipt.
     *
     * The identity is derived from the values of the receipt, so the same receipt always has
     * the same identity and two different receipts never share one. The identity is derived
     * and never read from the disk, so a receipt that was written once cannot change its
     * identity when it is read back.
     *
     * The instant of the receipt is not one of the values the identity is derived from. It is
     * sent and it is part of the body that is stored, so a receipt of the same identity with
     * another instant is refused as a conflict instead of being written over.
     */
    val receiptId: String = AndroidWorkerTerminalReceiptId.derive(
        nodeId = nodeId,
        backendId = backendId,
        ticketId = ticketId,
        assignmentId = assignmentId,
        controlSessionId = controlSessionId,
        assignmentEpoch = assignmentEpoch,
        sessionLifecycleEpoch = sessionLifecycleEpoch,
        status = status,
        bootId = bootId,
        eventId = eventId,
    )

    /**
     * The bytes that are hashed into the identity of the receipt.
     *
     * The bytes are a json array of the values of the receipt, in the order the control plane
     * names them, without the identity itself. Every value of a receipt is a token of
     * printable ascii without a quote and without a backslash or a plain number, so the
     * array carries nothing that has to be escaped. The bytes are therefore the bytes
     * `JSON.stringify` writes for the same array, so both sides derive the same identity.
     */
    fun canonicalHashInput(): String = AndroidWorkerTerminalReceiptId.canonicalHashInput(
        nodeId = nodeId,
        backendId = backendId,
        ticketId = ticketId,
        assignmentId = assignmentId,
        controlSessionId = controlSessionId,
        assignmentEpoch = assignmentEpoch,
        sessionLifecycleEpoch = sessionLifecycleEpoch,
        status = status,
        bootId = bootId,
        eventId = eventId,
    )

    /**
     * The body that is sent to the control plane.
     *
     * The body carries the identity of the receipt next to the values it was derived from, so
     * the control plane can check the identity itself. No other value is carried, so the body
     * holds no secret and no free form content.
     */
    fun toJsonBody(): String {
        val body = NodeJsonWriter()
        body.put("nodeId", nodeId)
        body.put("backendId", backendId)
        body.put("ticketId", ticketId)
        body.put("assignmentId", assignmentId)
        body.put("controlSessionId", controlSessionId)
        body.put("status", status.wire)
        body.put("at", at)
        body.put("bootId", bootId)
        body.put("eventId", eventId)
        body.put("receiptId", receiptId)
        body.put("assignmentEpoch", assignmentEpoch)
        body.put("sessionLifecycleEpoch", sessionLifecycleEpoch)
        return body.build()
    }
}

/** The outcome of a terminal session of a worker. */
internal enum class AndroidWorkerTerminalReceiptStatus(val wire: String) {
    /** The session was stopped on purpose. */
    STOPPED("stopped"),

    /** The session was archived and will not run again. */
    ARCHIVED("archived"),

    /** The session failed and will not run again. */
    FAILED("failed"),
    ;

    companion object {
        /** The status of the given wire value, or null when the value is not a known status. */
        fun of(wire: String): AndroidWorkerTerminalReceiptStatus? = values().firstOrNull { it.wire == wire }
    }
}

/**
 * The identity of a terminal receipt.
 *
 * The identity is the first half of the hex digest of the canonical bytes of the receipt, so
 * it is short enough to be carried on the wire and long enough that two receipts of two
 * different sessions never share one.
 */
internal object AndroidWorkerTerminalReceiptId {
    /** The number of hex characters of the digest that form the identity. */
    const val LENGTH = 32

    /** The largest epoch that fits into the exact integers of the control plane. */
    const val MAX_EPOCH = 9_007_199_254_740_991L

    /** The largest event id that fits into the exact integers of the control plane. */
    const val MAX_EVENT_ID = 9_007_199_254_740_991L

    /** The longest accepted token. */
    private const val MAX_TOKEN = 256

    /** An ISO instant in UTC with milliseconds, as the control plane writes it. */
    private val INSTANT = Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z$")

    /**
     * Derives the identity of a receipt.
     */
    fun derive(
        nodeId: String,
        backendId: String,
        ticketId: String,
        assignmentId: String,
        controlSessionId: String,
        assignmentEpoch: Long,
        sessionLifecycleEpoch: Long,
        status: AndroidWorkerTerminalReceiptStatus,
        bootId: String,
        eventId: Long,
    ): String = NodeDigest.sha256Hex(
        canonicalHashInput(
            nodeId = nodeId,
            backendId = backendId,
            ticketId = ticketId,
            assignmentId = assignmentId,
            controlSessionId = controlSessionId,
            assignmentEpoch = assignmentEpoch,
            sessionLifecycleEpoch = sessionLifecycleEpoch,
            status = status,
            bootId = bootId,
            eventId = eventId,
        ),
    ).substring(0, LENGTH)

    /**
     * The exact bytes that are hashed into the identity of a receipt.
     *
     * The values are written as a json array in the order the control plane names them:
     * the node, the backend, the ticket, the assignment, the control session, the epoch of
     * the assignment, the epoch of the lifecycle of the session, the outcome, the boot and
     * the event. The identity of the receipt is not in the array, because the identity is
     * what the array is hashed into.
     *
     * The instant of the receipt is not in the array either, because the control plane does
     * not hash it into the identity. The instant is still sent and still part of the body
     * that is stored, so a receipt of the same identity with another instant is a conflict
     * and not the same receipt.
     *
     * Every value is a token or a plain number, and a token never carries a quote, a
     * backslash, a control character or a character outside the ascii range, so the array
     * carries nothing that has to be escaped. The bytes are therefore the bytes of
     * `JSON.stringify` of the same array.
     */
    fun canonicalHashInput(
        nodeId: String,
        backendId: String,
        ticketId: String,
        assignmentId: String,
        controlSessionId: String,
        assignmentEpoch: Long,
        sessionLifecycleEpoch: Long,
        status: AndroidWorkerTerminalReceiptStatus,
        bootId: String,
        eventId: Long,
    ): String {
        val parts = listOf(
            NodeJsonWriter.quote(nodeId),
            NodeJsonWriter.quote(backendId),
            NodeJsonWriter.quote(ticketId),
            NodeJsonWriter.quote(assignmentId),
            NodeJsonWriter.quote(controlSessionId),
            assignmentEpoch.toString(),
            sessionLifecycleEpoch.toString(),
            NodeJsonWriter.quote(status.wire),
            NodeJsonWriter.quote(bootId),
            eventId.toString(),
        )
        return "[" + parts.joinToString(separator = ",") + "]"
    }

    /**
     * True when the text is a token that can be carried on the wire and on the disk.
     *
     * A token is a short text of printable ascii characters without a space, without a quote
     * and without a backslash, so it can be written into a json document without being
     * escaped, it can be used as the name of a file without carrying a path, and the bytes
     * of a json array of tokens are the bytes `JSON.stringify` writes.
     */
    fun isToken(value: String): Boolean {
        if (value.isEmpty() || value.length > MAX_TOKEN) return false
        return value.all { it.code in 0x21..0x7E && it != '"' && it != '\\' }
    }

    /** True when the text is an ISO instant in UTC with milliseconds. */
    fun isInstant(value: String): Boolean = INSTANT.matches(value)

    /** True when the number is an epoch that fits into the exact integers of the control plane. */
    fun isEpoch(value: Long): Boolean = value in 0..MAX_EPOCH

    /**
     * True when the number is an event id of the control plane.
     *
     * An event id is a positive number that fits into the exact integers of the control
     * plane, so it never carries a sign, a fraction or a number of digits the control plane
     * cannot read as an exact integer.
     */
    fun isEventId(value: Long): Boolean = value in 1..MAX_EVENT_ID

    /**
     * True when the text is the identity of a receipt.
     *
     * The identity is a fixed number of lower case hex characters, so it can never carry a
     * path, a separator or a name that is not the name of one receipt.
     */
    fun isIdentity(value: String): Boolean =
        value.length == LENGTH && value.all { it in '0'..'9' || it in 'a'..'f' }
}

/** The result of appending a receipt to the outbox. */
internal sealed class AndroidWorkerReceiptAppendResult {
    /** The receipt was written to the outbox. */
    data class Appended(val receipt: AndroidWorkerTerminalReceipt) : AndroidWorkerReceiptAppendResult()

    /** The receipt was already in the outbox with the same body, so nothing was written. */
    data class AlreadyPending(val receipt: AndroidWorkerTerminalReceipt) : AndroidWorkerReceiptAppendResult()
}

/**
 * The outbox of the terminal receipts of a worker.
 *
 * A receipt is written to the outbox before it is sent, so a receipt of a session that ended
 * while the device was offline is still sent when the device comes back. The outbox lives in
 * a directory of the app, never on a shared storage, so a receipt of one app cannot be read
 * by another app.
 *
 * The outbox is written one receipt at a time. The bytes of a receipt are written to a
 * staging file of the same directory, flushed to the disk and only then renamed to the name
 * of the receipt, so an interrupted write never leaves a half written receipt behind. A
 * receipt that is already in the outbox is not written twice, and a receipt that would
 * change the body of a stored receipt is refused.
 */
internal class AndroidWorkerReceiptOutbox(private val privateDirectory: File) {

    companion object {
        /** The largest number of receipts that wait in the outbox. */
        const val MAX_PENDING = 256

        /** The number of receipts that are returned when no other number is asked for. */
        const val DEFAULT_PENDING_LIMIT = 32

        /** The name of the directory that holds the receipts that wait to be sent. */
        const val PENDING_DIRECTORY = "pending"

        /** The name of the directory that holds the receipts that were refused for good. */
        const val DEAD_LETTER_DIRECTORY = "dead-letter"

        /** The suffix of the staging file of a receipt. */
        private const val STAGING_SUFFIX = ".staging"

        /** The number of bytes that are kept free on the disk of the outbox. */
        private const val SPACE_MARGIN = 4096L
    }

    /**
     * Writes a receipt to the outbox, so it can be sent later.
     *
     * The receipt is written to the disk before this returns, so a caller may send it as soon
     * as the call is done. A receipt that is already in the outbox with the same body is not
     * written twice. A receipt whose identity is already used by another body is refused, so
     * the outbox never holds two receipts under one identity.
     */
    fun append(receipt: AndroidWorkerTerminalReceipt): AndroidWorkerReceiptAppendResult {
        val directory = pendingDirectory()
        val body = receipt.toJsonBody()
        val target = File(directory, receipt.receiptId + ".json")

        if (target.exists()) {
            val stored = try {
                target.readText(StandardCharsets.UTF_8)
            } catch (failure: IOException) {
                throw AndroidWorkerReceiptStorageException("The receipt could not be read", failure)
            }
            if (stored == body) {
                return AndroidWorkerReceiptAppendResult.AlreadyPending(receipt)
            }
            // The name of the receipt is already taken by a body that is not this body. The
            // receipt under that name is refused instead of being replaced, so the outbox
            // never holds two different receipts under one identity.
            if (parse(stored) == null) {
                throw AndroidWorkerReceiptCorruptException(
                    "The receipt ${receipt.receiptId} is damaged and cannot be used",
                )
            }
            throw AndroidWorkerReceiptConflictException(
                "The identity ${receipt.receiptId} is already used by another receipt",
            )
        }

        ensureDirectory(directory)
        checkRoom(directory, body.toByteArray(StandardCharsets.UTF_8).size.toLong())
        checkCount(directory)

        val staging = File(directory, receipt.receiptId + ".json" + STAGING_SUFFIX)
        try {
            FileOutputStream(staging).use { output ->
                output.write(body.toByteArray(StandardCharsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
        } catch (failure: IOException) {
            staging.delete()
            throw AndroidWorkerReceiptStorageException("The receipt could not be written", failure)
        }

        if (!staging.renameTo(target)) {
            staging.delete()
            throw AndroidWorkerReceiptStorageException("The receipt could not be published")
        }
        return AndroidWorkerReceiptAppendResult.Appended(receipt)
    }

    /**
     * The receipts of one node and one backend that wait to be sent.
     *
     * The number of receipts is bounded, so a caller never walks a list that grows without a
     * limit. A receipt that is damaged on the disk is refused instead of being skipped, so a
     * damaged file never silently hides a receipt.
     */
    fun pending(
        nodeId: String,
        backendId: String,
        limit: Int = DEFAULT_PENDING_LIMIT,
    ): List<AndroidWorkerTerminalReceipt> {
        if (limit < 0) {
            throw IllegalArgumentException("The number of receipts to return is not a number")
        }
        val directory = pendingDirectory()
        if (!directory.isDirectory) return emptyList()

        val receipts = ArrayList<AndroidWorkerTerminalReceipt>()
        for (file in pendingFiles(directory)) {
            val receipt = readReceipt(file)
            if (receipt.nodeId != nodeId || receipt.backendId != backendId) continue
            receipts.add(receipt)
        }
        receipts.sortWith(compareBy({ it.at }, { it.receiptId }))
        return if (receipts.size <= limit) receipts else receipts.subList(0, limit)
    }

    /**
     * Removes a receipt from the outbox, after the control plane accepted it.
     *
     * Only a receipt that is really waiting in the outbox under the same identity and with the
     * same body is removed. A receipt that was never written, or that was already accepted, is
     * not removed a second time, so an acceptance is never counted twice.
     */
    fun acknowledge(receipt: AndroidWorkerTerminalReceipt): Boolean {
        val target = receiptFile(receipt.receiptId)
        if (!target.isFile) return false
        if (!matches(target, receipt)) return false
        return target.delete()
    }

    /**
     * Moves a receipt that was refused for good into the directory of the dead letters.
     *
     * A receipt that the control plane refused for good will never be accepted, so it is kept
     * apart from the receipts that wait to be sent. The refusal is written next to the
     * receipt, so the reason of the refusal stays with the receipt.
     */
    fun deadLetter(receipt: AndroidWorkerTerminalReceipt, refusal: AndroidWorkerReceiptRefusal): Boolean {
        val source = receiptFile(receipt.receiptId)
        if (!source.isFile) return false
        if (!matches(source, receipt)) return false
        ensureDirectory(deadLetterDirectory())
        val target = File(deadLetterDirectory(), receipt.receiptId + ".json")
        val record = NodeJsonWriter()
        val body = NodeJsonWriter()
        body.put("nodeId", receipt.nodeId)
        body.put("backendId", receipt.backendId)
        body.put("ticketId", receipt.ticketId)
        body.put("assignmentId", receipt.assignmentId)
        body.put("controlSessionId", receipt.controlSessionId)
        body.put("status", receipt.status.wire)
        body.put("at", receipt.at)
        body.put("bootId", receipt.bootId)
        body.put("eventId", receipt.eventId)
        body.put("receiptId", receipt.receiptId)
        body.put("assignmentEpoch", receipt.assignmentEpoch)
        body.put("sessionLifecycleEpoch", receipt.sessionLifecycleEpoch)
        record.put("receipt", body)
        record.put("refusal", refusal.code)
        val bytes = record.build().toByteArray(StandardCharsets.UTF_8)
        val staging = File(deadLetterDirectory(), receipt.receiptId + ".json" + STAGING_SUFFIX)
        try {
            FileOutputStream(staging).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
        } catch (failure: IOException) {
            staging.delete()
            throw AndroidWorkerReceiptStorageException("The receipt could not be written", failure)
        }
        if (!staging.renameTo(target)) {
            staging.delete()
            throw AndroidWorkerReceiptStorageException("The receipt could not be published")
        }
        if (!source.delete()) {
            target.delete()
            throw AndroidWorkerReceiptStorageException("The receipt could not be moved")
        }
        return true
    }

    /** The file that holds the receipt of the given identity. */
    private fun receiptFile(receiptId: String): File {
        if (!isReceiptId(receiptId)) {
            throw AndroidWorkerReceiptInvalidException("The identity of a receipt is not usable")
        }
        return File(pendingDirectory(), receiptId + ".json")
    }

    /**
     * True when the file holds exactly this receipt.
     *
     * A file that holds another body under the identity of the receipt is not a match, so an
     * acceptance never removes a receipt that was never sent.
     */
    private fun matches(file: File, receipt: AndroidWorkerTerminalReceipt): Boolean {
        val stored = try {
            file.readText(StandardCharsets.UTF_8)
        } catch (failure: IOException) {
            throw AndroidWorkerReceiptStorageException("The receipt could not be read", failure)
        }
        return stored == receipt.toJsonBody()
    }

    /** The directory that holds the receipts that wait to be sent. */
    private fun pendingDirectory(): File = File(privateDirectory, PENDING_DIRECTORY)

    /** The directory that holds the receipts that were refused for good. */
    private fun deadLetterDirectory(): File = File(privateDirectory, DEAD_LETTER_DIRECTORY)

    /**
     * The files of the outbox that hold a receipt.
     *
     * A staging file of an interrupted write is not a receipt and is skipped. Every other file
     * has to be a receipt of the outbox, so a file that was put there by something else is
     * refused instead of being ignored.
     */
    private fun pendingFiles(directory: File): List<File> {
        val files = directory.listFiles() ?: return emptyList()
        val receipts = ArrayList<File>()
        for (file in files) {
            if (!file.isFile) continue
            if (file.name.endsWith(STAGING_SUFFIX)) continue
            if (!file.name.endsWith(".json") || !isReceiptId(file.name.removeSuffix(".json"))) {
                throw AndroidWorkerReceiptCorruptException("The outbox holds a file that is not a receipt")
            }
            receipts.add(file)
        }
        receipts.sortBy { it.name }
        return receipts
    }

    /**
     * Reads a receipt from the disk.
     *
     * The identity of a receipt is derived again from the values that were read, and the
     * derived identity has to match the identity of the file. A receipt that was damaged or
     * that was changed on the disk is refused, so a receipt can never change its identity
     * after it was written.
     */
    private fun readReceipt(file: File): AndroidWorkerTerminalReceipt {
        val text = try {
            file.readText(StandardCharsets.UTF_8)
        } catch (failure: IOException) {
            throw AndroidWorkerReceiptStorageException("The receipt could not be read", failure)
        }
        val receipt = parse(text) ?: throw AndroidWorkerReceiptCorruptException(
            "The receipt ${file.name} is damaged and cannot be used",
        )
        if (receipt.receiptId != file.name.removeSuffix(".json")) {
            throw AndroidWorkerReceiptCorruptException(
                "The receipt ${file.name} does not carry its own identity",
            )
        }
        return receipt
    }

    /**
     * Reads a receipt from the text of a body.
     *
     * Every value has to be there and has to have the right shape. A body that carries an
     * unknown field or a field of the wrong type is refused, so a body of another protocol
     * can never be read as a receipt.
     */
    private fun parse(text: String): AndroidWorkerTerminalReceipt? {
        val root = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (failure: Exception) {
            null
        } ?: return null

        val expected = setOf(
            "nodeId",
            "backendId",
            "ticketId",
            "assignmentId",
            "controlSessionId",
            "status",
            "at",
            "bootId",
            "eventId",
            "receiptId",
            "assignmentEpoch",
            "sessionLifecycleEpoch",
        )
        if (root.keys != expected) return null

        val nodeId = root.text("nodeId") ?: return null
        val backendId = root.text("backendId") ?: return null
        val ticketId = root.text("ticketId") ?: return null
        val assignmentId = root.text("assignmentId") ?: return null
        val controlSessionId = root.text("controlSessionId") ?: return null
        val status = AndroidWorkerTerminalReceiptStatus.of(root.text("status") ?: return null) ?: return null
        val at = root.text("at") ?: return null
        val bootId = root.text("bootId") ?: return null
        val eventId = root.number("eventId") ?: return null
        val receiptId = root.text("receiptId") ?: return null
        val assignmentEpoch = root.number("assignmentEpoch") ?: return null
        val sessionLifecycleEpoch = root.number("sessionLifecycleEpoch") ?: return null

        val receipt = try {
            AndroidWorkerTerminalReceipt(
                nodeId = nodeId,
                backendId = backendId,
                ticketId = ticketId,
                assignmentId = assignmentId,
                controlSessionId = controlSessionId,
                status = status,
                at = at,
                bootId = bootId,
                eventId = eventId,
                assignmentEpoch = assignmentEpoch,
                sessionLifecycleEpoch = sessionLifecycleEpoch,
            )
        } catch (failure: IllegalArgumentException) {
            null
        } ?: return null

        // The identity of the body has to be the identity that is derived from the values of
        // the body, so a body that was changed on the disk cannot keep an identity it does not
        // own.
        if (receiptId != receipt.receiptId) return null
        return receipt
    }

    /** The text of a field, or null when the field is not a text. */
    private fun JsonObject.text(name: String): String? {
        val element = this[name] as? JsonPrimitive ?: return null
        if (!element.isString) return null
        return element.content
    }

    /**
     * The number of a field, or null when the field is not a plain integer.
     *
     * A number that is written as a text, that carries a fraction or that is written in
     * another base is refused, so the epoch and the event id of a receipt always have one
     * canonical form.
     */
    private fun JsonObject.number(name: String): Long? {
        val element = this[name] as? JsonPrimitive ?: return null
        if (element.isString) return null
        val text = element.content
        if (!text.all { it in '0'..'9' }) return null
        if (text.length > 1 && text[0] == '0') return null
        return text.toLongOrNull()
    }

    /** Creates the directory of the outbox, when it is not there yet. */
    private fun ensureDirectory(directory: File) {
        if (directory.isDirectory) return
        if (!directory.mkdirs() && !directory.isDirectory) {
            throw AndroidWorkerReceiptStorageException("The directory of the outbox could not be created")
        }
    }

    /**
     * Refuses the write when the disk of the outbox is full.
     *
     * A receipt that cannot be written is reported instead of being dropped, so a session that
     * ended is never forgotten without a trace.
     */
    private fun checkRoom(directory: File, bytes: Long) {
        val usable = directory.usableSpace
        if (usable > 0L && usable < bytes + SPACE_MARGIN) {
            throw AndroidWorkerReceiptCapacityException("The outbox has no room for another receipt")
        }
    }

    /**
     * Refuses the write when the outbox already holds as many receipts as it may hold.
     */
    private fun checkCount(directory: File) {
        val files = directory.listFiles() ?: return
        val count = files.count { it.isFile && it.name.endsWith(".json") }
        if (count >= MAX_PENDING) {
            throw AndroidWorkerReceiptCapacityException("The outbox already holds as many receipts as it may hold")
        }
    }

    /** True when the text is the identity of a receipt. */
    private fun isReceiptId(value: String): Boolean = AndroidWorkerTerminalReceiptId.isIdentity(value)
}

/** The reason why a receipt was refused for good. */
internal enum class AndroidWorkerReceiptRefusal(val code: String) {
    /** The control plane will never accept this receipt. */
    NOT_ACCEPTED("not-accepted"),

    /** The receipt does not match the contract of the control plane. */
    INVALID_RECEIPT("invalid-receipt"),
}

/** Raised when a receipt does not match the contract of the control plane. */
internal class AndroidWorkerReceiptInvalidException(message: String) : IllegalArgumentException(message)

/** Raised when the identity of a receipt is already used by another receipt. */
internal class AndroidWorkerReceiptConflictException(message: String) : IllegalStateException(message)

/** Raised when a receipt on the disk is damaged and cannot be used. */
internal class AndroidWorkerReceiptCorruptException(message: String) : IllegalStateException(message)

/** Raised when the outbox cannot be written or read, for a reason that may pass. */
internal class AndroidWorkerReceiptStorageException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** Raised when the outbox has no room for another receipt. */
internal class AndroidWorkerReceiptCapacityException(message: String) : IllegalStateException(message)
