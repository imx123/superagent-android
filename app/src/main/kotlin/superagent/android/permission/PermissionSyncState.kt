package superagent.android.permission

/**
 * The machine readable state of the permission sync of this device.
 *
 * The state says what the sync is doing and what blocks it. It never carries a secret, an
 * endpoint, a session id of the control plane or a text of the user: the names are the names
 * of the contract, so the state can be shown to a program and read in a log.
 */
internal data class PermissionSyncState(
    /** What the sync is doing. */
    val phase: PermissionSyncPhase,
    /** The stable code of the reason, or an empty text when there is none. */
    val code: String,
    /** The number of changes that wait to be sent. */
    val pending: Int,
    /** The number of conflicts that wait for the user. */
    val conflicts: Int,
    /** The number of changes of the user that the wire cannot carry. */
    val skipped: Int,
    /** The converged version this device knows. */
    val revision: Long,
    /** The installation epoch of this device. */
    val epoch: String,
) {
    companion object {
        /** The state of a device that never synced. */
        fun empty(epoch: String): PermissionSyncState = PermissionSyncState(
            phase = PermissionSyncPhase.IDLE,
            code = "",
            pending = 0,
            conflicts = 0,
            skipped = 0,
            revision = 0L,
            epoch = epoch,
        )
    }
}

/** What the permission sync of this device is doing. */
internal enum class PermissionSyncPhase(val wire: String) {
    /** The sync waits for something to do. */
    IDLE("idle"),

    /** A round of the sync is running. */
    SYNCING("syncing"),

    /** The sync is blocked and the local permissions stay as they are. */
    BLOCKED("blocked"),

    /** A conflict of a permission object waits for the user. */
    CONFLICT("conflict"),
}

/**
 * The state of the permission sync of the process.
 *
 * The state is published here, so a caller may read it without holding a client. The state
 * carries no secret and no text of the user.
 */
internal object PermissionSyncRuntime {

    /** The lock of the state. */
    private val lock = Any()

    /** The latest state of the sync. */
    private var state: PermissionSyncState = PermissionSyncState.empty("")

    /**
     * The partitions that are written right now.
     *
     * A partition is the state of one account of one control plane. Only one client may write
     * a partition at a time, so two starts of the node never write the state of one account
     * at the same moment.
     */
    private val owners: MutableMap<String, Long> = LinkedHashMap()

    /** The latest state of the sync. */
    fun snapshot(): PermissionSyncState = synchronized(lock) { state }

    /** Publishes the state of the sync. */
    fun publish(next: PermissionSyncState) {
        synchronized(lock) { state = next }
    }

    /**
     * Claims a partition for a client.
     *
     * The claim succeeds when the partition is free or when the same client already holds it.
     * A claim that fails means another client of the same account is running, and the caller
     * must not write the state of that account.
     */
    fun claim(partition: String, owner: Long): Boolean = synchronized(lock) {
        val current = owners[partition]
        if (current != null && current != owner) return false
        owners[partition] = owner
        true
    }

    /** Releases a partition of a client. */
    fun release(partition: String, owner: Long) {
        synchronized(lock) {
            if (owners[partition] == owner) owners.remove(partition)
        }
    }
}
