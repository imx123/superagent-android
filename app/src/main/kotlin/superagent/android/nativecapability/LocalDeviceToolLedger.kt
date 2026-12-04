package superagent.android.nativecapability

import android.content.Context
import java.io.File

/**
 * The record of the local device tool.
 *
 * A record carries the name of the tool, the state of the call and a short safety reason. It
 * never carries the arguments of the model, a title of a calendar, a text of a notification, a
 * name of a file or a credential: the record is the proof that a call happened, not a copy of
 * what the call read.
 */
internal data class LocalDeviceToolRecord(
    val sessionId: String,
    val toolName: String,
    val status: String,
    val reason: String,
    val atMillis: Long,
)

internal object LocalDeviceToolStatus {
    /** The tool read the calendar of the user inside the range. */
    const val OK = "ok"

    /** The tool refused the call before it read anything. */
    const val REFUSED = "refused"

    /** The tool tried to read and the provider of the platform failed. */
    const val FAILED = "failed"

    /** The states of the list. A record whose state is not one of them is not a record. */
    val VALUES = setOf(OK, REFUSED, FAILED)
}

internal object LocalDeviceToolReason {
    const val NOT_ENABLED = "not-enabled"
    const val SESSION_MISMATCH = "session-mismatch"
    const val NO_CALENDAR_SELECTED = "no-calendar-selected"
    const val PERMISSION_MISSING = "permission-missing"
    const val INVALID_ARGUMENTS = "invalid-arguments"
    const val RANGE_INVALID = "range-invalid"
    const val RANGE_TOO_WIDE = "range-too-wide"
    const val READ_FAILED = "read-failed"

    /** The reasons of the list. A record whose reason is not one of them is not a record. */
    val VALUES = setOf(
        NOT_ENABLED,
        SESSION_MISMATCH,
        NO_CALENDAR_SELECTED,
        PERMISSION_MISSING,
        INVALID_ARGUMENTS,
        RANGE_INVALID,
        RANGE_TOO_WIDE,
        READ_FAILED,
    )
}

/**
 * The bounded history of the calls of the local device tool.
 *
 * The history lives in the process, and it is written to the disk as well when a [store] is given.
 * The file holds the records of this device and nothing else, so the calls of an earlier process
 * are still there when the app is opened again. A disk that cannot be written never takes a call
 * down: the record stays in the memory of this process.
 */
internal class LocalDeviceToolLedger(
    val capacity: Int = DEFAULT_CAPACITY,
    private val store: LocalDeviceToolLedgerStore? = null,
) {

    init {
        require(capacity in 1..MAX_CAPACITY) { "The ledger of the local device tool is bounded" }
    }

    private val lock = Any()
    private val records = ArrayDeque<LocalDeviceToolRecord>()

    init {
        val restored = store?.let { runCatching { it.load() }.getOrDefault(emptyList()) }.orEmpty()
        synchronized(lock) {
            records.addAll(restored)
            trim()
        }
    }

    /** True when the records of this ledger are written to the disk. */
    val isPersistent: Boolean get() = store != null

    fun record(record: LocalDeviceToolRecord) {
        synchronized(lock) {
            while (records.size >= capacity) records.removeFirst()
            records.addLast(record)
            persist()
        }
    }

    /**
     * Puts the records of this process into the ledger, oldest first.
     *
     * The store is opened once per process, so the records that were made before it was opened
     * are kept: a call that already happened is never dropped because the screen was opened later.
     */
    fun restore(earlier: List<LocalDeviceToolRecord>) {
        synchronized(lock) {
            for (record in earlier) {
                while (records.size >= capacity) records.removeFirst()
                records.addLast(record)
            }
            persist()
        }
    }

    /** The records, oldest first. */
    fun snapshot(): List<LocalDeviceToolRecord> = synchronized(lock) { records.toList() }

    /** The newest record, or null when the tool was never called. */
    fun newest(): LocalDeviceToolRecord? = synchronized(lock) { records.lastOrNull() }

    fun clear() {
        synchronized(lock) {
            records.clear()
            persist()
        }
    }

    private fun trim() {
        while (records.size > capacity) records.removeFirst()
    }

    /**
     * Writes the records to the disk.
     *
     * The write happens under the lock of the ledger, so the file always holds the newest records
     * and never an older set, however close together two calls are.
     */
    private fun persist() {
        val target = store ?: return
        try {
            target.save(records.toList())
        } catch (failure: Exception) {
            // The history of this process is still whole; it is only not on the disk.
        }
    }

    companion object {
        const val DEFAULT_CAPACITY = 50
        const val MAX_CAPACITY = 200
    }
}

/**
 * The one ledger of this process.
 *
 * The ledger is opened with the history of this device the first time a screen asks for it. Every
 * later call returns the very same ledger, so a run that is already in flight keeps recording into
 * the ledger it started with and a record is never written to a ledger that is thrown away.
 */
internal object LocalDeviceToolLedgers {

    /** The lock of the ledger. */
    private val lock = Any()

    /** The directory of the history, inside the private directory of the app and outside of the backup. */
    private const val DIRECTORY = "local-device-tool"

    /** The name of the file of the history. */
    private const val FILE = "ledger.json"

    @Volatile
    private var ledger: LocalDeviceToolLedger = LocalDeviceToolLedger()

    /** The ledger of this process. */
    val device: LocalDeviceToolLedger get() = ledger

    /** Opens the ledger with the history of this device, or returns the ledger that is already open. */
    fun open(context: Context): LocalDeviceToolLedger = synchronized(lock) {
        val current = ledger
        if (current.isPersistent) return@synchronized current
        val opened = LocalDeviceToolLedger(
            store = LocalDeviceToolLedgerStore(File(File(context.noBackupFilesDir, DIRECTORY), FILE)),
        )
        opened.restore(current.snapshot())
        ledger = opened
        opened
    }
}
