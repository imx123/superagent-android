package superagent.android.nativeschedule

import android.annotation.SuppressLint
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** Raised when the store of the reminders cannot be read or cannot be written. */
internal class LocalReminderStoreException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * The durable store of the reminders of this device.
 *
 * The store is the authority of a reminder: it knows whether a reminder may still be shown, it
 * keeps the claim of a reminder across a new process and it refuses a second claim whatever
 * the platform redelivers. A claim is the point of no return: a reminder that was claimed is
 * never claimed again, not by a redelivery of the alarm, not by the work of the platform and
 * not by a new process.
 *
 * The store lives in the private directory of the app, so no other app can read a reminder of
 * this device and no reminder travels to another device with a backup. It is an append only
 * log: every change is written with a flush to the disk before this returns. An interrupted
 * write leaves a last line that was not committed, and such a line is dropped when it is read.
 *
 * The store knows nothing of the platform: the scheduler reads it, registers what is pending
 * and reports what the platform answered.
 */
internal class LocalReminderStore private constructor(
    private val directory: File,
) {

    /** The reminders of this device, by their id. */
    private val reminders = LinkedHashMap<String, Entry>()

    /** The reminder of every idempotency key that was used. */
    private val idempotencies = HashMap<String, String>()

    /** The number of the last reminder. */
    private var sequence = 0L

    /** The number of lines the log holds. */
    private var logLines = 0L

    /** True once the log was read. */
    private var loaded = false

    /** The lock of every read and every write of the store. */
    private val lock = Any()

    /** The reminders of this device, oldest first. */
    fun all(): List<LocalReminderRecord> = synchronized(lock) {
        ensureLoaded()
        reminders.values.map { it.record() }
    }

    /** The reminders that still wait for the platform, soonest first. */
    fun pending(): List<LocalReminderRecord> = synchronized(lock) {
        ensureLoaded()
        reminders.values.map { it.record() }.filter { it.pending }.sortedBy { it.reminder.dueAtMillis }
    }

    /** The reminder of this device with that id, or null when there is none. */
    fun get(id: String): LocalReminderRecord? = synchronized(lock) {
        ensureLoaded()
        reminders[id]?.record()
    }

    /** The state of the reminder of this device with that id, or null when there is none. */
    fun stateOf(id: String): LocalReminderState? = synchronized(lock) {
        ensureLoaded()
        reminders[id]?.state
    }

    /**
     * Records a reminder the person confirmed.
     *
     * The call is idempotent: a key that was used before returns the reminder that was
     * recorded then and never records a second one. The result is null when the store could
     * not hold another reminder, which happens only when every reminder of this device is
     * still pending.
     */
    fun add(
        title: String,
        note: String,
        dueAtMillis: Long,
        nowMillis: Long,
        idempotencyKey: String,
    ): LocalReminderRecord? = synchronized(lock) {
        ensureLoaded()
        val key = idempotencyKey.trim()
        if (key.isNotEmpty()) {
            val known = idempotencies[key]?.let { reminders[it] }
            if (known != null) return known.record()
        }
        if (reminders.size >= MAX_REMINDERS && reminders.values.none { it.state.terminal }) return null
        sequence += 1L
        val reminder = LocalReminder(
            id = LocalReminderIdentity.PREFIX + UUID.randomUUID().toString(),
            sequence = sequence,
            title = LocalReminderRules.clean(title),
            note = LocalReminderRules.clean(note),
            dueAtMillis = dueAtMillis,
            createdAtMillis = nowMillis,
            idempotencyKey = key,
        )
        append(renderReminder(reminder))
        val entry = Entry(reminder)
        reminders[reminder.id] = entry
        if (key.isNotEmpty()) idempotencies[key] = reminder.id
        trim()
        entry.record()
    }

    /**
     * Records the way the platform was asked to wake this device for a reminder.
     *
     * The result is false when the reminder is unknown or when it is not waiting anymore, so a
     * late answer of the platform never rewrites the record of a reminder that ended.
     */
    fun recordMode(id: String, mode: LocalReminderMode): Boolean = synchronized(lock) {
        ensureLoaded()
        val entry = reminders[id] ?: return false
        if (entry.state != LocalReminderState.SCHEDULED) return false
        if (entry.mode == mode) return true
        append(renderMode(id, mode))
        entry.mode = mode
        true
    }

    /**
     * Claims a reminder before its notification is posted.
     *
     * The claim is written to the disk before this returns, so a reminder that was claimed is
     * never claimed again: the alarm of the platform and the work of the platform race for one
     * reminder and exactly one of them wins. A reminder that already ended is never claimed.
     */
    fun claim(id: String, processId: String, nowMillis: Long): LocalReminderClaim = synchronized(lock) {
        ensureLoaded()
        val entry = reminders[id] ?: return LocalReminderClaim.Unknown
        when {
            entry.state == LocalReminderState.SCHEDULED -> Unit
            entry.state == LocalReminderState.CLAIMED -> return LocalReminderClaim.AlreadyClaimed
            else -> return LocalReminderClaim.AlreadyFinished
        }
        append(renderClaim(id, processId, nowMillis))
        entry.state = LocalReminderState.CLAIMED
        entry.claimedBy = processId
        entry.claimedAtMillis = nowMillis
        LocalReminderClaim.Claimed(entry.record())
    }

    /**
     * Ends a claimed reminder in a terminal state.
     *
     * The result is false when the reminder is unknown, when it was not claimed or when it
     * already ended. Only the owner of the claim may end it, so a writer that never claimed a
     * reminder can never close the delivery of another one.
     */
    fun finish(id: String, processId: String, state: LocalReminderState, summary: String, nowMillis: Long): Boolean =
        synchronized(lock) {
            ensureLoaded()
            val entry = reminders[id] ?: return false
            if (entry.state != LocalReminderState.CLAIMED) return false
            if (entry.claimedBy != null && entry.claimedBy != processId) return false
            if (state == LocalReminderState.SCHEDULED || state == LocalReminderState.CLAIMED) return false
            terminate(entry, state, summary, nowMillis)
            true
        }

    /**
     * Ends a reminder that nobody claimed.
     *
     * The result is false when the reminder is unknown, when it was claimed or when it already
     * ended. A reminder that is claimed is never ended here, so a delivery that is in flight is
     * never closed by a writer that did not start it.
     */
    fun abort(id: String, state: LocalReminderState, summary: String, nowMillis: Long): Boolean = synchronized(lock) {
        ensureLoaded()
        val entry = reminders[id] ?: return false
        if (entry.state != LocalReminderState.SCHEDULED) return false
        if (state == LocalReminderState.SCHEDULED || state == LocalReminderState.CLAIMED) return false
        terminate(entry, state, summary, nowMillis)
        true
    }

    /**
     * Cancels a reminder.
     *
     * The cancel is idempotent: a reminder that was cancelled before is cancelled again
     * without an error and without a second effect. A reminder that was claimed already is left
     * to the claimer, because its notification may be on its way to the platform.
     */
    fun cancel(id: String, nowMillis: Long): LocalReminderCancel = synchronized(lock) {
        ensureLoaded()
        val entry = reminders[id] ?: return LocalReminderCancel.Unknown
        when (entry.state) {
            LocalReminderState.SCHEDULED -> {
                terminate(entry, LocalReminderState.CANCELLED, SUMMARY_CANCELLED, nowMillis)
                LocalReminderCancel.Cancelled
            }
            LocalReminderState.CLAIMED -> LocalReminderCancel.AlreadyClaimed
            LocalReminderState.CANCELLED -> LocalReminderCancel.AlreadyCancelled
            else -> LocalReminderCancel.AlreadyFinished
        }
    }

    /**
     * Ends the reminders that a process that is gone had claimed.
     *
     * The result is the number of the reminders that were ended. A reminder that was claimed by
     * a process that is not the running one is abandoned: its outcome is not known, so it is
     * recorded and it is never shown, rather than shown a second time.
     */
    fun abandonForeignClaims(processId: String, nowMillis: Long): Int = synchronized(lock) {
        ensureLoaded()
        val foreign = reminders.values.filter {
            it.state == LocalReminderState.CLAIMED && it.claimedBy != null && it.claimedBy != processId
        }
        var abandoned = 0
        for (entry in foreign) {
            terminate(entry, LocalReminderState.ABANDONED, SUMMARY_ABANDONED, nowMillis)
            abandoned += 1
        }
        abandoned
    }

    /** The number of the reminders in every state. */
    fun counts(): Map<LocalReminderState, Int> = synchronized(lock) {
        ensureLoaded()
        val counted = LinkedHashMap<LocalReminderState, Int>()
        for (state in LocalReminderState.values()) counted[state] = 0
        reminders.values.forEach { counted[it.state] = (counted[it.state] ?: 0) + 1 }
        counted
    }

    // ------------------------------------------------------------- internals

    /** Writes the terminal state of a reminder. */
    private fun terminate(entry: Entry, state: LocalReminderState, summary: String, nowMillis: Long) {
        val clean = LocalReminderRules.sanitize(summary)
        append(renderFinish(entry.reminder.id, state, nowMillis, clean))
        entry.state = state
        entry.endedAtMillis = nowMillis
        entry.summary = clean
        trim()
    }

    /** One reminder of this device with its mutable state. */
    private class Entry(val reminder: LocalReminder) {
        var state: LocalReminderState = LocalReminderState.SCHEDULED
        var mode: LocalReminderMode? = null
        var claimedBy: String? = null
        var claimedAtMillis: Long = 0L
        var endedAtMillis: Long = 0L
        var summary: String = ""

        fun record(): LocalReminderRecord = LocalReminderRecord(
            reminder = reminder,
            state = state,
            mode = mode,
            claimedBy = claimedBy,
            claimedAtMillis = claimedAtMillis,
            endedAtMillis = endedAtMillis,
            summary = summary,
        )
    }

    /** Reads the log of the store, once. */
    private fun ensureLoaded() {
        if (loaded) return
        val file = logFile()
        if (!file.exists()) {
            loaded = true
            return
        }
        val text = try {
            file.readText(StandardCharsets.UTF_8)
        } catch (failure: IOException) {
            throw LocalReminderStoreException("The store of the reminders could not be read", failure)
        }
        // The last line of a file that does not end with a newline may be a line that was not
        // committed. Such a line is dropped, so a torn write never invents a claim.
        val lines = text.split('\n').dropLast(1)
        for (line in lines) {
            if (line.isBlank()) continue
            apply(line)
        }
        logLines = lines.size.toLong()
        trim()
        if (text.isNotEmpty() && !text.endsWith('\n')) compact()
        loaded = true
    }

    /** Applies one line of the log to the state of the store. */
    private fun apply(line: String) {
        val parts = line.split('\t')
        when (parts.firstOrNull()) {
            KIND_REMINDER -> {
                val id = parts.getOrNull(1) ?: return
                val number = parts.getOrNull(2)?.toLongOrNull() ?: return
                val created = parts.getOrNull(3)?.toLongOrNull() ?: return
                val due = parts.getOrNull(4)?.toLongOrNull() ?: return
                val key = decode(parts.getOrNull(5).orEmpty()).orEmpty()
                val title = decode(parts.getOrNull(6) ?: return) ?: return
                val note = decode(parts.getOrNull(7).orEmpty()).orEmpty()
                if (title.isEmpty()) return
                reminders[id] = Entry(LocalReminder(id, number, title, note, due, created, key))
                if (number > sequence) sequence = number
                if (key.isNotEmpty()) idempotencies[key] = id
            }
            KIND_MODE -> {
                val id = parts.getOrNull(1) ?: return
                val mode = LocalReminderMode.of(parts.getOrNull(2)) ?: return
                val entry = reminders[id] ?: return
                entry.mode = mode
            }
            KIND_CLAIM -> {
                val id = parts.getOrNull(1) ?: return
                val processId = decode(parts.getOrNull(2) ?: return) ?: return
                val at = parts.getOrNull(3)?.toLongOrNull() ?: 0L
                val entry = reminders[id] ?: return
                if (entry.state == LocalReminderState.SCHEDULED) {
                    entry.state = LocalReminderState.CLAIMED
                    entry.claimedBy = processId
                    entry.claimedAtMillis = at
                }
            }
            KIND_FINISH -> {
                val id = parts.getOrNull(1) ?: return
                val state = LocalReminderState.of(parts.getOrNull(2)) ?: return
                val at = parts.getOrNull(3)?.toLongOrNull() ?: return
                val summary = LocalReminderRules.sanitize(decode(parts.getOrNull(4).orEmpty()).orEmpty())
                val entry = reminders[id] ?: return
                entry.state = state
                entry.endedAtMillis = at
                entry.summary = summary
            }
        }
    }

    /** Drops the oldest reminders that ended when there are too many of them. */
    private fun trim() {
        while (reminders.size > MAX_REMINDERS) {
            val oldest = reminders.values.firstOrNull { it.state.terminal } ?: return
            reminders.remove(oldest.reminder.id)
            idempotencies.entries.removeIf { it.value == oldest.reminder.id }
        }
    }

    /** Adds one line to the log and writes it to the disk. */
    private fun append(line: String) {
        ensureDirectory()
        if (logLines >= MAX_LOG_LINES) compact()
        try {
            FileOutputStream(logFile(), true).use { output ->
                output.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
        } catch (failure: IOException) {
            throw LocalReminderStoreException("The store of the reminders could not be written", failure)
        }
        logLines += 1L
    }

    /**
     * Writes the state of the store into a fresh log.
     *
     * The new log is written to a staging file and renamed afterwards, so an interrupted write
     * never leaves a half committed log behind.
     */
    private fun compact() {
        val staging = File(directory, STAGING_FILE_NAME)
        val body = StringBuilder()
        var lines = 0L
        for (entry in reminders.values) {
            body.append(renderReminder(entry.reminder)).append('\n')
            lines += 1L
            entry.mode?.let { mode ->
                body.append(renderMode(entry.reminder.id, mode)).append('\n')
                lines += 1L
            }
            entry.claimedBy?.let { processId ->
                body.append(renderClaim(entry.reminder.id, processId, entry.claimedAtMillis)).append('\n')
                lines += 1L
            }
            if (entry.state.terminal) {
                body.append(
                    renderFinish(entry.reminder.id, entry.state, entry.endedAtMillis, entry.summary),
                ).append('\n')
                lines += 1L
            }
        }
        val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
        try {
            FileOutputStream(staging, false).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
        } catch (failure: IOException) {
            staging.delete()
            throw LocalReminderStoreException("The store of the reminders could not be compacted", failure)
        }
        val log = logFile()
        try {
            replaceLog(staging, log)
        } catch (failure: IOException) {
            staging.delete()
            throw LocalReminderStoreException("The store of the reminders could not be compacted", failure)
        }
        logLines = lines
    }

    @SuppressLint("NewApi") // The java.nio fallback only runs on the Windows test host.
    private fun replaceLog(staging: File, log: File) {
        if (staging.renameTo(log)) return
        if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
            Files.move(staging.toPath(), log.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return
        }
        throw IOException("Could not replace the reminder store")
    }

    /** The file of the log. */
    private fun logFile(): File = File(directory, LOG_FILE_NAME)

    /** Creates the directory of the store when it is not there. */
    private fun ensureDirectory() {
        if (directory.isDirectory) return
        if (!directory.mkdirs() && !directory.isDirectory) {
            throw LocalReminderStoreException("The directory of the reminders could not be created", null)
        }
    }

    companion object {

        /** The name of the directory of the store in the private directory of the app. */
        const val DIRECTORY_NAME = "local-reminders"

        /** The name of the log of the store. */
        const val LOG_FILE_NAME = "reminders.log"

        /** The name of the staging file of the log. */
        const val STAGING_FILE_NAME = "reminders.log.staging"

        /** The number of lines the log may hold before it is compacted. */
        const val MAX_LOG_LINES = 512

        /** The number of reminders the store keeps. */
        const val MAX_REMINDERS = 256

        /** The summary of a reminder that the person cancelled. */
        const val SUMMARY_CANCELLED = "the reminder was cancelled"

        /** The summary of a reminder whose process died. */
        const val SUMMARY_ABANDONED = "the process ended before the notification was known"

        private const val KIND_REMINDER = "R"
        private const val KIND_MODE = "M"
        private const val KIND_CLAIM = "C"
        private const val KIND_FINISH = "F"

        /** The stores of this process, by the path of their directory. */
        private val instances = ConcurrentHashMap<String, LocalReminderStore>()

        /**
         * Opens the store of a directory and shares it inside this process.
         *
         * Every component of the app shares one store, so a claim of the alarm is seen by the
         * work of the platform and a reminder is never shown twice.
         */
        fun open(directory: File): LocalReminderStore =
            instances.getOrPut(keyOf(directory)) { LocalReminderStore(directory) }

        /**
         * Opens a store that is not shared with the other components.
         *
         * The store reads the log of the directory again, so a check can see what another
         * process or another component has written.
         */
        fun isolated(directory: File): LocalReminderStore = LocalReminderStore(directory)

        /** The key of a directory. */
        private fun keyOf(directory: File): String = directory.absoluteFile.normalize().path

        /** Renders the line of a reminder. */
        private fun renderReminder(reminder: LocalReminder): String = listOf(
            KIND_REMINDER,
            reminder.id,
            reminder.sequence.toString(),
            reminder.createdAtMillis.toString(),
            reminder.dueAtMillis.toString(),
            encode(reminder.idempotencyKey),
            encode(reminder.title),
            encode(reminder.note),
        ).joinToString("\t")

        /** Renders the line of the mode of a reminder. */
        private fun renderMode(id: String, mode: LocalReminderMode): String =
            listOf(KIND_MODE, id, mode.wire).joinToString("\t")

        /** Renders the line of the claim of a reminder. */
        private fun renderClaim(id: String, processId: String, atMillis: Long): String =
            listOf(KIND_CLAIM, id, encode(processId), atMillis.toString()).joinToString("\t")

        /** Renders the line of the terminal state of a reminder. */
        private fun renderFinish(id: String, state: LocalReminderState, atMillis: Long, summary: String): String =
            listOf(KIND_FINISH, id, state.wire, atMillis.toString(), encode(summary)).joinToString("\t")

        /**
         * Encodes a text of the log.
         *
         * The text is encoded in hex and not in base64, so the log does not depend on a library
         * of the platform that is not there on every device of this app.
         */
        private fun encode(value: String): String {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            val encoded = StringBuilder(bytes.size * 2)
            for (byte in bytes) {
                val part = byte.toInt() and 0xFF
                encoded.append(HEX[part shr 4]).append(HEX[part and 0x0F])
            }
            return encoded.toString()
        }

        /** Decodes a text of the log, or null when the text is damaged. */
        private fun decode(value: String): String? {
            if (value.isEmpty()) return ""
            if (value.length % 2 != 0) return null
            val bytes = ByteArray(value.length / 2)
            for (index in bytes.indices) {
                val high = Character.digit(value[index * 2], 16)
                val low = Character.digit(value[index * 2 + 1], 16)
                if (high < 0 || low < 0) return null
                bytes[index] = ((high shl 4) or low).toByte()
            }
            return String(bytes, StandardCharsets.UTF_8)
        }

        /** The characters of a hex digit. */
        private const val HEX = "0123456789abcdef"
    }
}
