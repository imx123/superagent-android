package superagent.android.worker

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import superagent.android.node.NodeJsonWriter

/**
 * One report of a worker session that waits to be sent.
 *
 * The record holds the identity of the report, the generations of the control plane and the
 * report of the model. It never holds a credential: the bearer of the session is read from the
 * session itself when the report is sent.
 *
 * The request of the report is built out of the record, so the body that is sent and the body
 * that is embedded into a confirmation are the very same bytes.
 */
internal data class AndroidWorkerReportRecord(
    /** The stable key of the tool call the report belongs to. */
    val callKey: String,
    /** The canonical session id of the control plane. The report belongs to this session. */
    val sessionId: String,
    /** The node that carries the report. */
    val nodeId: String,
    /** The backend of the node, for example `android-native`. */
    val backendId: String,
    /** The canonical ticket id of the control plane. */
    val ticketId: String,
    /** The canonical assignment id of the control plane. */
    val assignmentId: String,
    /** The epoch of the assignment the report belongs to. */
    val assignmentEpoch: Long,
    /** The epoch of the lifecycle of the session the report belongs to. */
    val sessionLifecycleEpoch: Long,
    /** The version of the tool token the report was made under. */
    val toolTokenVersion: Long,
    /** The report of the model. */
    val report: AndroidWorkerReport,
) {
    init {
        require(AndroidWorkerReportCallKey.isCallKey(callKey)) { "The call key of a report is not usable" }
    }

    /** The request of the report, as it is posted to the control plane. */
    fun request(): AndroidWorkerReportRequest = AndroidWorkerReportRequest(
        ticketId = ticketId,
        assignmentId = assignmentId,
        callKey = callKey,
        report = report,
        assignmentEpoch = assignmentEpoch,
        sessionLifecycleEpoch = sessionLifecycleEpoch,
        toolTokenVersion = toolTokenVersion,
    )

    /** The body of the confirmation of a delivery of this report. */
    fun confirmBody(): String = request().toConfirmBody(nodeId, backendId)

    /** The record as it is written to the disk. */
    fun toJsonBody(): String {
        val report = NodeJsonWriter()
        report.put("state", this.report.state.wire)
        report.put("summary", this.report.summary)
        this.report.question?.let { report.put("question", it) }

        val body = NodeJsonWriter()
        body.put("callKey", callKey)
        body.put("sessionId", sessionId)
        body.put("nodeId", nodeId)
        body.put("backendId", backendId)
        body.put("ticketId", ticketId)
        body.put("assignmentId", assignmentId)
        body.put("assignmentEpoch", assignmentEpoch)
        body.put("sessionLifecycleEpoch", sessionLifecycleEpoch)
        body.put("toolTokenVersion", toolTokenVersion)
        body.put("report", report)
        return body.build()
    }
}

/** The result of appending a report to the outbox. */
internal sealed class AndroidWorkerReportAppendResult {
    /** The report was written to the outbox. */
    data class Appended(val record: AndroidWorkerReportRecord) : AndroidWorkerReportAppendResult()

    /** The report was already in the outbox with the same body, so nothing was written. */
    data class AlreadyPending(val record: AndroidWorkerReportRecord) : AndroidWorkerReportAppendResult()
}

/**
 * The outbox of the reports of a worker.
 *
 * A report is written to the outbox before the model is told that it was reported, so a report
 * of a session that was made while the device was offline is still sent when the device comes
 * back. The outbox lives in a directory of the app, next to the outbox of the terminal
 * receipts and never on a shared storage, so a report of one app cannot be read by another app.
 *
 * The outbox is written one report at a time. The bytes of a report are written to a staging
 * file of the same directory, flushed to the disk and only then renamed to the name of the
 * report, so an interrupted write never leaves a half written report behind. A report that is
 * already in the outbox is not written twice, and a report that would change the body of a
 * stored report is refused.
 *
 * The outbox holds no credential. The bearer of a session is read from the session itself when
 * the report is sent, so nothing that could be used to act as the worker ever reaches the disk.
 */
internal class AndroidWorkerReportOutbox(private val privateDirectory: File) {

    companion object {
        /** The largest number of reports that wait in the outbox. */
        const val MAX_PENDING = AndroidWorkerReportLimits.MAX_PENDING

        /** The number of reports that are returned when no other number is asked for. */
        const val DEFAULT_PENDING_LIMIT = AndroidWorkerReportLimits.DEFAULT_PENDING_LIMIT

        /** The name of the directory that holds the reports that wait to be sent. */
        const val PENDING_DIRECTORY = "pending"

        /** The name of the directory that holds the reports that were refused for good. */
        const val DEAD_LETTER_DIRECTORY = "dead-letter"

        /** The suffix of the staging file of a report. */
        private const val STAGING_SUFFIX = ".staging"

        /** The number of bytes that are kept free on the disk of the outbox. */
        private const val SPACE_MARGIN = 4096L
    }

    /**
     * Writes a report to the outbox, so it can be sent later.
     *
     * The report is written to the disk before this returns, so a caller may send it as soon as
     * the call is done. A report that is already in the outbox with the same body is not written
     * twice. A report whose call key is already used by another body is refused, so the outbox
     * never holds two different reports under one call key.
     */
    fun append(record: AndroidWorkerReportRecord): AndroidWorkerReportAppendResult {
        val directory = pendingDirectory()
        val body = record.toJsonBody()
        val target = File(directory, record.callKey + ".json")

        if (target.exists()) {
            val stored = try {
                target.readText(StandardCharsets.UTF_8)
            } catch (failure: IOException) {
                throw AndroidWorkerReportStorageException("The report could not be read", failure)
            }
            if (stored == body) {
                return AndroidWorkerReportAppendResult.AlreadyPending(record)
            }
            // The name of the report is already taken by a body that is not this body. The
            // report under that name is refused instead of being replaced, so the outbox never
            // holds two different reports under one call key.
            if (parse(stored) == null) {
                throw AndroidWorkerReportCorruptException(
                    "The report ${record.callKey} is damaged and cannot be used",
                )
            }
            throw AndroidWorkerReportConflictException(
                "The call key ${record.callKey} is already used by another report",
            )
        }

        ensureDirectory(directory)
        checkRoom(directory, body.toByteArray(StandardCharsets.UTF_8).size.toLong())
        checkCount(directory)

        writeAtomically(directory, record.callKey, body)
        return AndroidWorkerReportAppendResult.Appended(record)
    }

    /**
     * The reports of one node and one backend that wait to be sent.
     *
     * The number of reports is bounded, so a caller never walks a list that grows without a
     * limit. A report that is damaged on the disk is refused instead of being skipped, so a
     * damaged file never silently hides a report.
     */
    fun pending(
        nodeId: String,
        backendId: String,
        limit: Int = DEFAULT_PENDING_LIMIT,
    ): List<AndroidWorkerReportRecord> {
        if (limit < 0) {
            throw IllegalArgumentException("The number of reports to return is not a number")
        }
        val directory = pendingDirectory()
        if (!directory.isDirectory) return emptyList()

        val records = ArrayList<AndroidWorkerReportRecord>()
        for (file in pendingFiles(directory)) {
            val record = readRecord(file)
            if (record.nodeId != nodeId || record.backendId != backendId) continue
            records.add(record)
        }
        // The reports keep the order of their call keys, so the order of the rounds is the
        // order of the reports and a report never overtakes another one.
        records.sortBy { it.callKey }
        return if (records.size <= limit) records else records.subList(0, limit)
    }

    /**
     * Removes a report from the outbox, after the control plane accepted it.
     *
     * Only a report that is really waiting in the outbox under the same call key and with the
     * same body is removed. A report that was never written, or that was already accepted, is
     * not removed a second time, so an acceptance is never counted twice.
     */
    fun acknowledge(record: AndroidWorkerReportRecord): Boolean {
        val target = reportFile(record.callKey)
        if (!target.isFile) return false
        if (!matches(target, record)) return false
        return target.delete()
    }

    /**
     * Moves a report that was refused for good into the directory of the dead letters.
     *
     * A report that the control plane refused for good will never be accepted, so it is kept
     * apart from the reports that wait to be sent. The refusal is written next to the report,
     * so the reason of the refusal stays with the report.
     */
    fun deadLetter(record: AndroidWorkerReportRecord, refusal: AndroidWorkerReportRefusal): Boolean {
        val source = reportFile(record.callKey)
        if (!source.isFile) return false
        if (!matches(source, record)) return false
        ensureDirectory(deadLetterDirectory())
        val target = File(deadLetterDirectory(), record.callKey + ".json")
        val dead = NodeJsonWriter()
        dead.put("report", NodeJsonWriter().also { it.putRaw("value", record.toJsonBody()) })
        dead.put("refusal", refusal.code)
        writeAtomically(deadLetterDirectory(), record.callKey, dead.build())
        if (!source.delete()) {
            target.delete()
            throw AndroidWorkerReportStorageException("The report could not be moved")
        }
        return true
    }

    /** The file that holds the report of the given call key. */
    private fun reportFile(callKey: String): File {
        if (!AndroidWorkerReportCallKey.isCallKey(callKey)) {
            throw AndroidWorkerReportInvalidException("The call key of a report is not usable")
        }
        return File(pendingDirectory(), callKey + ".json")
    }

    /**
     * True when the file holds exactly this report.
     *
     * A file that holds another body under the call key of the report is not a match, so an
     * acceptance never removes a report that was never sent.
     */
    private fun matches(file: File, record: AndroidWorkerReportRecord): Boolean {
        val stored = try {
            file.readText(StandardCharsets.UTF_8)
        } catch (failure: IOException) {
            throw AndroidWorkerReportStorageException("The report could not be read", failure)
        }
        return stored == record.toJsonBody()
    }

    /** The directory that holds the reports that wait to be sent. */
    private fun pendingDirectory(): File = File(privateDirectory, PENDING_DIRECTORY)

    /** The directory that holds the reports that were refused for good. */
    private fun deadLetterDirectory(): File = File(privateDirectory, DEAD_LETTER_DIRECTORY)

    /**
     * The files of the outbox that hold a report.
     *
     * A staging file of an interrupted write is not a report and is skipped. Every other file
     * has to be a report of the outbox, so a file that was put there by something else is
     * refused instead of being ignored.
     */
    private fun pendingFiles(directory: File): List<File> {
        val files = directory.listFiles() ?: return emptyList()
        val records = ArrayList<File>()
        for (file in files) {
            if (!file.isFile) continue
            if (file.name.endsWith(STAGING_SUFFIX)) continue
            if (!file.name.endsWith(".json") || !AndroidWorkerReportCallKey.isCallKey(file.name.removeSuffix(".json"))) {
                throw AndroidWorkerReportCorruptException("The outbox holds a file that is not a report")
            }
            records.add(file)
        }
        records.sortBy { it.name }
        return records
    }

    /**
     * Reads a report from the disk.
     *
     * The call key of a report is derived again from the values that were read, and the derived
     * key has to match the key of the file. A report that was damaged or that was changed on the
     * disk is refused, so a report can never change its identity after it was written.
     */
    private fun readRecord(file: File): AndroidWorkerReportRecord {
        val text = try {
            file.readText(StandardCharsets.UTF_8)
        } catch (failure: IOException) {
            throw AndroidWorkerReportStorageException("The report could not be read", failure)
        }
        val record = parse(text) ?: throw AndroidWorkerReportCorruptException(
            "The report ${file.name} is damaged and cannot be used",
        )
        if (record.callKey != file.name.removeSuffix(".json")) {
            throw AndroidWorkerReportCorruptException(
                "The report ${file.name} does not carry its own call key",
            )
        }
        return record
    }

    /**
     * Reads a report from the text of a record.
     *
     * Every value has to be there and has to have the right shape. A record that carries an
     * unknown field or a field of the wrong type is refused, so a body of another protocol can
     * never be read as a report.
     */
    private fun parse(text: String): AndroidWorkerReportRecord? {
        val root = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (failure: Exception) {
            null
        } ?: return null

        val expected = setOf(
            "callKey",
            "sessionId",
            "nodeId",
            "backendId",
            "ticketId",
            "assignmentId",
            "assignmentEpoch",
            "sessionLifecycleEpoch",
            "toolTokenVersion",
            "report",
        )
        if (root.keys != expected) return null

        val callKey = root.text("callKey") ?: return null
        val sessionId = root.text("sessionId") ?: return null
        val nodeId = root.text("nodeId") ?: return null
        val backendId = root.text("backendId") ?: return null
        val ticketId = root.text("ticketId") ?: return null
        val assignmentId = root.text("assignmentId") ?: return null
        val assignmentEpoch = root.number("assignmentEpoch") ?: return null
        val sessionLifecycleEpoch = root.number("sessionLifecycleEpoch") ?: return null
        val toolTokenVersion = root.number("toolTokenVersion") ?: return null
        val report = root["report"] as? JsonObject ?: return null
        val parsedReport = parseReport(report) ?: return null

        return try {
            AndroidWorkerReportRecord(
                callKey = callKey,
                sessionId = sessionId,
                nodeId = nodeId,
                backendId = backendId,
                ticketId = ticketId,
                assignmentId = assignmentId,
                assignmentEpoch = assignmentEpoch,
                sessionLifecycleEpoch = sessionLifecycleEpoch,
                toolTokenVersion = toolTokenVersion,
                report = parsedReport,
            )
        } catch (failure: IllegalArgumentException) {
            null
        }
    }

    /** Reads the report of a record. */
    private fun parseReport(body: JsonObject): AndroidWorkerReport? {
        val state = AndroidWorkerReportState.of(body.text("state") ?: return null) ?: return null
        val summary = body.text("summary") ?: return null
        val question = body.text("question")
        val keys = body.keys
        if (keys.any { it != "state" && it != "summary" && it != "question" }) return null
        return try {
            AndroidWorkerReport(state = state, summary = summary, question = question)
        } catch (failure: IllegalArgumentException) {
            null
        }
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
     * another base is refused, so the generations of a report always have one canonical form.
     */
    private fun JsonObject.number(name: String): Long? {
        val element = this[name] as? JsonPrimitive ?: return null
        if (element.isString) return null
        val text = element.content
        if (!text.all { it in '0'..'9' }) return null
        if (text.length > 1 && text[0] == '0') return null
        return text.toLongOrNull()
    }

    /**
     * Writes the bytes of a record and publishes them under their name.
     *
     * The bytes are written to a staging file of the same directory, flushed to the disk and
     * only then renamed to the name of the record. A write that is interrupted never leaves a
     * half written record behind.
     */
    private fun writeAtomically(directory: File, callKey: String, body: String) {
        val staging = File(directory, callKey + ".json" + STAGING_SUFFIX)
        try {
            FileOutputStream(staging).use { output ->
                output.write(body.toByteArray(StandardCharsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
        } catch (failure: IOException) {
            staging.delete()
            throw AndroidWorkerReportStorageException("The report could not be written", failure)
        }
        val target = File(directory, callKey + ".json")
        if (!staging.renameTo(target)) {
            staging.delete()
            throw AndroidWorkerReportStorageException("The report could not be published")
        }
    }

    /** Creates the directory of the outbox, when it is not there yet. */
    private fun ensureDirectory(directory: File) {
        if (directory.isDirectory) return
        if (!directory.mkdirs() && !directory.isDirectory) {
            throw AndroidWorkerReportStorageException("The directory of the outbox could not be created")
        }
    }

    /**
     * Refuses the write when the disk of the outbox is full.
     *
     * A report that cannot be written is reported instead of being dropped, so a report of a
     * session is never forgotten without a trace.
     */
    private fun checkRoom(directory: File, bytes: Long) {
        val usable = directory.usableSpace
        if (usable > 0L && usable < bytes + SPACE_MARGIN) {
            throw AndroidWorkerReportCapacityException("The outbox has no room for another report")
        }
    }

    /** Refuses the write when the outbox already holds as many reports as it may hold. */
    private fun checkCount(directory: File) {
        val files = directory.listFiles() ?: return
        val count = files.count { it.isFile && it.name.endsWith(".json") }
        if (count >= MAX_PENDING) {
            throw AndroidWorkerReportCapacityException("The outbox already holds as many reports as it may hold")
        }
    }
}

/** The reason why a report was refused for good. */
internal enum class AndroidWorkerReportRefusal(val code: String) {
    /** The control plane will never accept this report. */
    NOT_ACCEPTED("not-accepted"),

    /** The report does not match the contract of the control plane. */
    INVALID_REPORT("invalid-report"),
}

/** Raised when a report does not match the contract of the control plane. */
internal class AndroidWorkerReportInvalidException(message: String) : IllegalArgumentException(message)

/** Raised when the call key of a report is already used by another report. */
internal class AndroidWorkerReportConflictException(message: String) : IllegalStateException(message)

/** Raised when a report on the disk is damaged and cannot be used. */
internal class AndroidWorkerReportCorruptException(message: String) : IllegalStateException(message)

/** Raised when the outbox cannot be written or read, for a reason that may pass. */
internal class AndroidWorkerReportStorageException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)

/** Raised when the outbox has no room for another report. */
internal class AndroidWorkerReportCapacityException(message: String) : IllegalStateException(message)
