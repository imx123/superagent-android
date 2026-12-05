package superagent.android.permission

import android.annotation.SuppressLint
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import superagent.android.node.NodeDigest

/**
 * One change of a permission that waits to be sent.
 *
 * The pending record carries the change as it was made, the number of the change inside its
 * own device and the facts of the local change it came from. It carries no signature and no
 * secret: the signature is made again when the change is sent, under the key of the device
 * that is derived from the credential in the memory of the process.
 *
 * The base of the change is the version the change was made on. It is written once and never
 * changed, because the control plane reads it as the causal order of the change.
 */
internal data class PermissionSyncPending(
    /** The change that waits to be sent. */
    val record: PermissionChangeRecord,
    /** The number of the change inside its own device. */
    val deviceSeq: Long,
    /** The key of the permission object the change is about. */
    val chainKey: String,
    /** The identity of the local change of the policy the change came from. */
    val policyChangeId: String,
    /** The revision of the local change of the policy the change came from. */
    val policyRevision: Long,
) {
    /** The identity of the change. */
    val changeId: String get() = record.changeId
}

/**
 * The durable state of the permission sync of one account of one control plane.
 *
 * The state lives in the private directory of the app and outside of the backup, so the
 * permissions of one device never travel to another one. The directory is named by the origin
 * of the control plane and by the node, so two deployments and two nodes never share a state.
 *
 * **The state holds no secret.** It holds the epoch of the installation, the number of the
 * last change of the device, the cursor of the reconciliation, the state of the permission
 * objects, the open conflicts and the changes that wait to be sent. It holds no credential, no
 * key of a signature, no signature and no text of the user.
 *
 * **Every write is atomic.** A file is written to a staging file of the same directory, flushed
 * to the disk and only then renamed to the name it carries, so an interrupted write never
 * leaves a half written state behind. A file of an older version that misses a field is read
 * with the default of that field, so a state of an earlier build still opens.
 */
internal class PermissionSyncStore(private val directory: File) {

    companion object {
        /** The name of the directory of the permission sync in the private directory of the app. */
        const val DIRECTORY_NAME = "permission-sync"

        /** The name of the file that holds the small state of the sync. */
        const val STATE_FILE_NAME = "state.json"

        /** The name of the directory that holds the changes that wait to be sent. */
        const val PENDING_DIRECTORY_NAME = "pending"

        /** The name of the file that holds the state of the permission objects. */
        const val SCOPES_FILE_NAME = "scopes.json"

        /** The name of the file that holds the open conflicts. */
        const val CONFLICTS_FILE_NAME = "conflicts.json"

        /** The name of the file that holds the chain of the permission objects. */
        const val CHAINS_FILE_NAME = "chains.json"

        /** The name of the file that holds the entries the conflicts took away. */
        const val OVERLAY_FILE_NAME = "conflict-overlay.json"

        /** The salt of the digest of a partition. It is a constant, so the partition is stable. */
        private const val PARTITION_SALT = "superagent.permission.sync.partition.v1"

        /** The suffix of the staging file of a write. */
        private const val STAGING_SUFFIX = ".staging"

        /** The largest number of changes that wait to be sent. */
        const val MAX_PENDING = 256

        /**
         * The directory of one partition.
         *
         * The digest hides the origin, which may be a private address, and it is stable, so the
         * same account of the same control plane always names the same directory.
         */
        fun partition(origin: String, nodeId: String): String = NodeDigest.sha256Hex(
            listOf(PARTITION_SALT, origin.trim().trimEnd('/').lowercase(), nodeId.trim())
                .joinToString(separator = "|"),
        )

        /** Opens the state of one partition in the private directory of the app. */
        fun open(context: android.content.Context, origin: String, nodeId: String): PermissionSyncStore {
            val root = File(context.noBackupFilesDir, DIRECTORY_NAME).resolve(partition(origin, nodeId))
            return PermissionSyncStore(root)
        }
    }

    /** The lock of the state. */
    private val lock = Any()

    /**
     * The epoch of the installation of this device.
     *
     * The epoch is written once and never changed. A device that comes back in the same
     * installation keeps it, so the control plane recognizes the device. A device that was
     * installed again has no epoch at all, so it gets a new one and reconciles with the whole
     * state of the control plane before it may change anything.
     */
    fun installationEpoch(): String = synchronized(lock) {
        val state = readState()
        state.epoch?.takeIf { it.isNotBlank() } ?: run {
            val epoch = newEpoch()
            writeState(state.copy(epoch = epoch))
            epoch
        }
    }

    /** The converged version this device knows. */
    fun pullCursor(): Long = synchronized(lock) { readState().pullCursor }

    /**
     * Moves the cursor of the reconciliation.
     *
     * The cursor only moves forward, so an answer that is older than what this device knows
     * never rolls the cursor back.
     */
    fun advancePullCursor(revision: Long): Long = synchronized(lock) {
        val state = readState()
        if (revision <= state.pullCursor) return@synchronized state.pullCursor
        writeState(state.copy(pullCursor = revision))
        state.pullCursor
    }

    /** The revision of the local change log the capture has read. */
    fun policyCursor(): Long = synchronized(lock) { readState().policyCursor }

    /** Moves the cursor of the local change log. */
    fun advancePolicyCursor(revision: Long): Long = synchronized(lock) {
        val state = readState()
        if (revision <= state.policyCursor) return@synchronized state.policyCursor
        writeState(state.copy(policyCursor = revision))
        state.policyCursor
    }

    /**
     * Whether the control plane this device last pulled from declared the restrict-only
     * operation.
     *
     * The declaration is a fact of the control plane and not a counter of this process, so it
     * is written down with the rest of the state: a screen that is rebuilt after the process
     * died may then say that a queued revoke of one resource is waiting for a control plane
     * that does not speak it yet. An answer that does not declare it turns the fact off again,
     * because a deployment may be rolled back.
     */
    fun exactResourceRevokeSupported(): Boolean = synchronized(lock) { readState().exactResourceRevoke }

    /** Remembers whether the control plane declared the restrict-only operation. */
    fun observeExactResourceRevoke(supported: Boolean) = synchronized(lock) {
        val state = readState()
        if (state.exactResourceRevoke == supported) return@synchronized
        writeState(state.copy(exactResourceRevoke = supported))
    }

    /**
     * Whether the control plane this device last answered with reads a change of a term.
     *
     * The control plane of this schema carries `change_expiry`, so the answer is true until a
     * control plane answers that it cannot read the record at all. A deployment may be rolled
     * back, so the fact is written down with the rest of the state and it is turned off by an
     * answer, never by a guess: a change of a term that a control plane cannot read waits in the
     * durable queue of this device instead of being lost.
     */
    fun observeExactExpiry(supported: Boolean) = synchronized(lock) {
        val state = readState()
        if (state.exactResourceExpiry != supported) writeState(state.copy(exactResourceExpiry = supported))
    }

    fun changeExpirySupported(): Boolean = synchronized(lock) { readState().changeExpiry }

    /** Remembers whether the control plane reads a change of a term. */
    fun observeChangeExpiry(supported: Boolean) = synchronized(lock) {
        val state = readState()
        if (state.changeExpiry == supported) return@synchronized
        writeState(state.copy(changeExpiry = supported))
    }

    /** The number of the last change of this device. */
    fun lastDeviceSeq(): Long = synchronized(lock) {
        val state = readState()
        val pending = readPendingLocked()
        val highest = pending.maxOfOrNull { it.deviceSeq } ?: 0L
        maxOf(state.lastDeviceSeq, highest)
    }

    /**
     * Remembers the number of the last change the control plane knows of this device.
     *
     * The number of this device never goes back. When the control plane knows a higher number
     * than this device does, the number of the next change of this device is the one above
     * it, so the numbering of the device never goes back in the eyes of the control plane.
     */
    fun observeDeviceSeq(seq: Long): Long = synchronized(lock) {
        val state = readState()
        if (seq <= state.lastDeviceSeq) return@synchronized state.lastDeviceSeq
        writeState(state.copy(lastDeviceSeq = seq))
        seq
    }

    /**
     * The changes that wait to be sent.
     *
     * The changes keep the order of their numbers, so the control plane reads them in the
     * order this device made them.
     */
    fun pending(): List<PermissionSyncPending> = synchronized(lock) { readPendingLocked() }

    /**
     * Puts one change in the queue.
     *
     * The change is written to the disk before this returns, so a change that was made while
     * the device was offline is still sent when the device comes back. A change that is
     * already in the queue is not written twice, so a change that is scanned again after a
     * crash of the process is never sent as a second change.
     *
     * The number of the change is the one above the highest number this device used, so the
     * numbering of the device only moves forward.
     */
    fun enqueue(entry: PermissionSyncPending): Boolean = synchronized(lock) {
        val target = pendingFile(entry.changeId)
        if (target.isFile) return@synchronized false
        // The queue is bounded, so a device that never reaches the control plane does not
        // grow without a limit.
        if (readPendingLocked().size >= MAX_PENDING) {
            throw PermissionSyncStoreException("The queue of the permission sync is full")
        }
        val body = encodePending(entry)
        writeAtomically(target, body)
        // The number of the change is remembered after the change itself is on the disk, so a
        // crash between the two writes leaves a number that is used and not a number that is
        // used twice.
        val state = readState()
        if (entry.deviceSeq > state.lastDeviceSeq) {
            writeState(state.copy(lastDeviceSeq = entry.deviceSeq))
        }
        // The chain of the object follows the change that was made last. It is written after
        // the change itself, so a crash between the two writes leaves a chain that is one
        // change short and never a chain that names a change the control plane never saw.
        putChainLocked(entry.chainKey, entry.changeId)
        true
    }

    /**
     * The chain of the permission objects: the change that was made last on each of them.
     *
     * The chain is what makes the order of two changes of the same object survive a restart
     * of the process: the second change names the first one as the change it follows.
     */
    fun chains(): Map<String, String> = synchronized(lock) { readChains() }

    /** A new operation must not inherit a predecessor that the hub rejected permanently. */
    fun forgetChain(chainKey: String, changeId: String) = synchronized(lock) {
        val chains = LinkedHashMap(readChains())
        if (chains[chainKey] == changeId) {
            chains.remove(chainKey)
            writeChains(chains)
        }
    }

    /** Remembers the change that was made last on one permission object. */
    private fun putChainLocked(chainKey: String, changeId: String) {
        val chains = LinkedHashMap(readChains())
        chains[chainKey] = changeId
        writeChains(chains)
    }

    /** Reads the chains of the permission objects. */
    private fun readChains(): Map<String, String> {
        val file = File(directory, CHAINS_FILE_NAME)
        if (!file.isFile) return emptyMap()
        val body = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return emptyMap()
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return emptyMap()
        val chains = LinkedHashMap<String, String>()
        for ((key, value) in root) {
            val id = (value as? JsonPrimitive)?.takeIf { it.isString }?.content ?: continue
            chains[key] = id
        }
        return chains
    }

    /** Writes the chains of the permission objects. */
    private fun writeChains(chains: Map<String, String>) {
        val parts = chains.map { (key, value) ->
            PermissionSyncWire.jsonString(key) + ":" + PermissionSyncWire.jsonString(value)
        }
        writeAtomically(File(directory, CHAINS_FILE_NAME), "{" + parts.joinToString(separator = ",") + "}")
    }

    /**
     * Takes one change out of the queue.
     *
     * Only a change that is really in the queue is taken out, so an acceptance is never
     * counted twice.
     */
    fun remove(changeId: String): Boolean = synchronized(lock) {
        val target = pendingFile(changeId)
        if (!target.isFile) return@synchronized false
        target.delete()
    }

    /**
     * One consistent read only view of the durable state of this partition.
     *
     * The snapshot is for a reader that shows the state to the user and writes nothing. It is
     * read under one lock, so the cursors, the queue and the permission objects belong to one
     * moment and never to two.
     *
     * The snapshot says whether the state could be read at all. A file that is there and
     * cannot be read, a queue entry that is damaged and a state of the permission objects that
     * does not fit the contract are **not** read as an empty state: the snapshot is unreadable,
     * so a reader can show that it does not know instead of showing a state that was never
     * there. A file that was never written is an empty state and is readable.
     */
    fun readOnlySnapshot(): PermissionSyncReadOnlySnapshot = synchronized(lock) {
        val state = readStateOrNull(strict = true) ?: return@synchronized PermissionSyncReadOnlySnapshot.UNREADABLE
        val scopes = readScopeViewsOrNull() ?: return@synchronized PermissionSyncReadOnlySnapshot.UNREADABLE
        val conflicts = readConflictViewsOrNull() ?: return@synchronized PermissionSyncReadOnlySnapshot.UNREADABLE
        val pending = readPendingFiles(strict = true) ?: return@synchronized PermissionSyncReadOnlySnapshot.UNREADABLE
        PermissionSyncReadOnlySnapshot(
            readable = true,
            pullCursor = state.pullCursor,
            policyCursor = state.policyCursor,
            pending = pending,
            scopes = scopes,
            conflicts = conflicts,
            exactResourceRevoke = state.exactResourceRevoke,
            changeExpiry = state.changeExpiry,
            exactResourceExpiry = state.exactResourceExpiry,
        )
    }

    /** The state of the permission objects, as this device knows it. */
    fun scopeViews(): List<PermissionScopeView> = synchronized(lock) {
        readScopeViewsOrNull() ?: emptyList()
    }

    /** Writes the state of the permission objects. */
    fun putScopeViews(views: List<PermissionScopeView>) {
        synchronized(lock) {
            val body = "{\"scopes\":[" + views.joinToString(separator = ",") {
                PermissionSyncWire.encodeScopeView(it)
            } + "]}"
            writeAtomically(File(directory, SCOPES_FILE_NAME), body)
        }
    }

    /** The open conflicts, as this device knows them. */
    fun conflicts(): List<PermissionConflictView> = synchronized(lock) {
        readConflictViewsOrNull() ?: emptyList()
    }

    /** Writes the open conflicts. */
    fun putConflicts(conflicts: List<PermissionConflictView>) {
        synchronized(lock) {
            val body = "{\"conflicts\":[" + conflicts.joinToString(separator = ",") {
                PermissionSyncWire.encodeConflictView(it)
            } + "]}"
            writeAtomically(File(directory, CONFLICTS_FILE_NAME), body)
        }
    }

    /**
     * The entries the open conflicts took away, as this device remembers them.
     *
     * A file that was never written is an empty overlay. A file that is damaged is an empty overlay as well **for the
     * sync**, because the sync can still take a permission away; the consequence is only that a denial of a conflict
     * is then never lifted, which is the safe side of the two.
     */
    fun conflictOverlay(): List<PermissionConflictOverlayEntry> = synchronized(lock) {
        val file = File(directory, OVERLAY_FILE_NAME)
        if (!file.isFile) return@synchronized emptyList()
        val body = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return@synchronized emptyList()
        return@synchronized PermissionConflictOverlay.decode(body).orEmpty()
    }

    /** Writes the entries the conflicts took away; the overlay is bounded, so the oldest entries are dropped first. */
    fun putConflictOverlay(entries: List<PermissionConflictOverlayEntry>) {
        synchronized(lock) {
            writeAtomically(File(directory, OVERLAY_FILE_NAME), PermissionConflictOverlay.encode(
                PermissionConflictOverlay.bounded(entries),
            ))
        }
    }

    // ------------------------------------------------------------------ state

    /** The small state of the sync: the epoch, the cursors and the number of the device. */
    private data class SyncState(
        val epoch: String?,
        val pullCursor: Long,
        val policyCursor: Long,
        val lastDeviceSeq: Long,
        val exactResourceRevoke: Boolean = false,
        val changeExpiry: Boolean = true,
    val exactResourceExpiry: Boolean = false,
    )

    /** Reads the small state. A file of an older build is read with the defaults of the fields it misses. */
    private fun readState(): SyncState = readStateOrNull() ?: SyncState(null, 0L, 0L, 0L)

    /**
     * Reads the small state, or null when a state file is there and cannot be read.
     *
     * A file that was never written is an empty state, so it is not a failure.
     */
    private fun readStateOrNull(strict: Boolean = false): SyncState? {
        val file = File(directory, STATE_FILE_NAME)
        if (!file.exists()) return SyncState(null, 0L, 0L, 0L)
        val body = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        if (strict && listOf("pullCursor", "policyCursor", "lastDeviceSeq").any {
            root.containsKey(it) && root.number(it) == null
        }) return null
        return SyncState(
            epoch = root.text("epoch"),
            pullCursor = root.number("pullCursor") ?: 0L,
            policyCursor = root.number("policyCursor") ?: 0L,
            lastDeviceSeq = root.number("lastDeviceSeq") ?: 0L,
            exactResourceRevoke = root.boolean("exactResourceRevoke") ?: false,
            // A state file of an earlier build says nothing about a change of a term, and the
            // control plane of this schema carries the operation, so the fact is true until a
            // control plane answers that it cannot read the record.
            changeExpiry = root.boolean("changeExpiry") ?: true,
            exactResourceExpiry = root.boolean("exactResourceExpiry") ?: false,
        )
    }

    /** Writes the small state. */
    private fun writeState(state: SyncState) {
        val body = "{" +
            "\"epoch\":" + (state.epoch?.let { PermissionSyncWire.jsonString(it) } ?: "null") + "," +
            "\"pullCursor\":" + state.pullCursor + "," +
            "\"policyCursor\":" + state.policyCursor + "," +
            "\"lastDeviceSeq\":" + state.lastDeviceSeq + "," +
            "\"exactResourceRevoke\":" + state.exactResourceRevoke + "," +
            "\"exactResourceExpiry\":" + state.exactResourceExpiry + "," +
            "\"changeExpiry\":" + state.changeExpiry +
            "}"
        writeAtomically(File(directory, STATE_FILE_NAME), body)
    }

    /** A new epoch of an installation. */
    private fun newEpoch(): String = UUID.randomUUID().toString()

    // ---------------------------------------------------------------- pending

    /** The changes that wait to be sent, in the order of their numbers. */
    private fun readPendingLocked(): List<PermissionSyncPending> = readPendingFiles(strict = false).orEmpty()

    /**
     * The changes that wait to be sent, or null when the queue cannot be read as a whole.
     *
     * The display treats a damaged entry as unknown. The sync client can still send intact entries.
     */
    private fun readPendingFiles(strict: Boolean): List<PermissionSyncPending>? {
        val directory = File(directory, PENDING_DIRECTORY_NAME)
        if (!directory.exists()) return emptyList()
        val files = directory.listFiles() ?: return null
        val pending = ArrayList<PermissionSyncPending>()
        for (file in files) {
            if (!file.isFile) continue
            if (file.name.endsWith(STAGING_SUFFIX)) continue
            val record = readPending(file)
            if (record == null && strict) return null
            if (record != null) pending += record
        }
        pending.sortWith(compareBy({ it.deviceSeq }, { it.changeId }))
        return pending
    }

    /** The permission objects, or null when a file of them is there and cannot be read. */
    private fun readScopeViewsOrNull(): List<PermissionScopeView>? {
        val file = File(directory, SCOPES_FILE_NAME)
        if (!file.exists()) return emptyList()
        val body = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        return PermissionSyncWire.decodeScopeViews(body)
    }

    /** The open conflicts, or null when a file of them is there and cannot be read. */
    private fun readConflictViewsOrNull(): List<PermissionConflictView>? {
        val file = File(directory, CONFLICTS_FILE_NAME)
        if (!file.exists()) return emptyList()
        val body = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        return PermissionSyncWire.decodeConflictViews(body)
    }

    /** Reads one pending change. A file that is damaged is skipped, never read as a change. */
    private fun readPending(file: File): PermissionSyncPending? {
        val body = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val changeId = root.text("changeId") ?: return null
        val deviceSeq = root.number("deviceSeq") ?: return null
        val chainKey = root.text("chainKey") ?: return null
        val policyChangeId = root.text("policyChangeId") ?: return null
        val policyRevision = root.number("policyRevision") ?: return null
        val record = try {
            PermissionSyncWire.decodeRecord(root["record"])
        } catch (failure: IllegalArgumentException) {
            // The record does not fit the contract of this client, so the file is not a
            // change of the queue and it is never read as one.
            null
        } ?: return null
        if (record.changeId != changeId) return null
        return PermissionSyncPending(
            record = record,
            deviceSeq = deviceSeq,
            chainKey = chainKey,
            policyChangeId = policyChangeId,
            policyRevision = policyRevision,
        )
    }

    /** The body of one pending change. */
    private fun encodePending(pending: PermissionSyncPending): String = "{" +
        "\"changeId\":" + PermissionSyncWire.jsonString(pending.changeId) + "," +
        "\"deviceSeq\":" + pending.deviceSeq + "," +
        "\"chainKey\":" + PermissionSyncWire.jsonString(pending.chainKey) + "," +
        "\"policyChangeId\":" + PermissionSyncWire.jsonString(pending.policyChangeId) + "," +
        "\"policyRevision\":" + pending.policyRevision + "," +
        "\"record\":" + PermissionSyncWire.encodeRecord(pending.record) +
        "}"

    /** The file that holds the change of the given identity. */
    private fun pendingFile(changeId: String): File {
        if (!changeId.isSafeName()) {
            throw PermissionSyncStoreException("The identity of a change is not usable as a name")
        }
        return File(File(directory, PENDING_DIRECTORY_NAME), changeId + ".json")
    }

    // ------------------------------------------------------------------ write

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
            throw PermissionSyncStoreException("The directory of the permission sync could not be created")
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
            throw PermissionSyncStoreException("The state of the permission sync could not be written", failure)
        }
        try {
            replaceFile(staging, target)
        } catch (failure: IOException) {
            staging.delete()
            throw PermissionSyncStoreException("The state of the permission sync could not be published", failure)
        }
    }

    @SuppressLint("NewApi") // java.nio is used only on the Windows JVM test host.
    private fun replaceFile(staging: File, target: File) {
        if (staging.renameTo(target)) return
        if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
            Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return
        }
        throw IOException("Could not replace the permission sync file")
    }
}

/**
 * One read only view of the durable state of the permission sync of one partition.
 *
 * The snapshot carries no secret: it holds the cursors, the number of the device, the changes
 * that wait to be sent, the permission objects and the open conflicts. It is a copy, so a
 * reader may hold it for as long as it likes without holding the lock of the store.
 *
 * A snapshot whose [readable] is false carries nothing: the state of the partition could not
 * be read as a whole, so a reader has to show that it does not know.
 */
internal data class PermissionSyncReadOnlySnapshot(
    /** True when the whole state of the partition could be read. */
    val readable: Boolean,
    /** The converged version this device knows. */
    val pullCursor: Long,
    /** The revision of the local change log the capture has read. */
    val policyCursor: Long,
    /** The changes that wait to be sent, in the order of their numbers. */
    val pending: List<PermissionSyncPending>,
    /** The permission objects, as this device knows them. */
    val scopes: List<PermissionScopeView>,
    /** The open conflicts, as this device knows them. */
    val conflicts: List<PermissionConflictView>,
    /** Whether the control plane this device last pulled from declared the restrict-only operation. */
    val exactResourceRevoke: Boolean = false,
    /** Whether the control plane this device last answered with reads a change of a term. */
    val changeExpiry: Boolean = true,
    val exactResourceExpiry: Boolean = false,
) {
    companion object {
        /** The snapshot of a partition whose state could not be read. */
        val UNREADABLE = PermissionSyncReadOnlySnapshot(
            readable = false,
            pullCursor = 0L,
            policyCursor = 0L,
            pending = emptyList(),
            scopes = emptyList(),
            conflicts = emptyList(),
        )
    }
}

/** Raised when the state of the permission sync cannot be read or cannot be written. */
internal class PermissionSyncStoreException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/** True when the text may be used as the name of a file of the store. */
private fun String.isSafeName(): Boolean =
    isNotEmpty() && length <= 128 && all { it.isLetterOrDigit() || it == '-' || it == '_' }

/** The text of a field, or null when the field is not a text. */
private fun JsonObject.text(name: String): String? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (!element.isString) return null
    return element.content
}

/** The number of a field, or null when the field is not a plain integer. */
private fun JsonObject.number(name: String): Long? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (element.isString) return null
    val text = element.content
    if (text.isEmpty() || !text.all { it in '0'..'9' }) return null
    return text.toLongOrNull()
}

/** The boolean of a field, or null when the field is not a boolean. */
private fun JsonObject.boolean(name: String): Boolean? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (element.isString) return null
    return element.content.toBooleanStrictOrNull()
}
