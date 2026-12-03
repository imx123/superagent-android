package superagent.android.memory.downlink

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * The machine readable state of the downlink of the approved memories.
 *
 * The state says what the downlink is doing and what blocks it. It never carries a secret, an
 * endpoint, the text of a memory or the identity of a record: the names are the names of the
 * contract, so the state can be shown to a program and read in a log.
 */
internal data class ApprovedMemoryState(
    /** What the downlink is doing. */
    val phase: ApprovedMemoryPhase,
    /** The stable code of the reason, or an empty text when there is none. */
    val code: String,
    /** The number of records in the local cache. */
    val records: Int,
    /** The moment of the last round that succeeded, in milliseconds since the epoch. */
    val lastSyncAt: Long,
    /** True while a round is running. */
    val syncing: Boolean,
    val partitionKey: String = "",
) {
    companion object {
        /** The state of a device that never synced. */
        fun empty(): ApprovedMemoryState = ApprovedMemoryState(
            phase = ApprovedMemoryPhase.IDLE,
            code = "",
            records = 0,
            lastSyncAt = 0L,
            syncing = false,
        )
    }
}

/** What the downlink of the approved memories is doing. */
internal enum class ApprovedMemoryPhase(val wire: String) {
    /** The downlink waits for something to do. */
    IDLE("idle"),

    /** A round of the downlink is running. */
    SYNCING("syncing"),

    /** The last round failed. The local cache keeps the last complete view. */
    FAILED("failed"),

    /** The control plane refused the downlink for good. */
    BLOCKED("blocked"),
}

/**
 * The state of the downlink of the process.
 *
 * The state is published here, so a caller may read it without holding a client. The state
 * carries no secret and no text of a memory.
 *
 * The runtime also owns the claim of the partitions. A partition is the state of one account
 * of one control plane, and only one client may write it at a time, so two clients of the
 * same account never fight over it.
 */
internal object ApprovedMemoryRuntime {

    /** The lock of the state. */
    private val lock = Any()

    /** The latest state of the downlink. */
    private var state: ApprovedMemoryState = ApprovedMemoryState.empty()

    /** The partitions that are written right now. */
    private val owners: MutableMap<String, Long> = LinkedHashMap()

    /** The number of the writers of this process. */
    private val ownerNumbers = AtomicLong(0L)

    /**
     * A number that names one writer of a partition.
     *
     * The number is only a name: it says which client of the process holds the partition
     * and it carries nothing about the account or about the control plane.
     */
    fun nextOwner(): Long = ownerNumbers.incrementAndGet()

    /** The listeners that watch the state. */
    private val listeners = CopyOnWriteArrayList<(ApprovedMemoryState) -> Unit>()

    /** The latest state of the downlink. */
    fun snapshot(): ApprovedMemoryState = synchronized(lock) { state }

    /**
     * Publishes the state of the downlink.
     *
     * The listeners are called on the thread that publishes, so a listener that touches the
     * user interface hands the change over to the thread of the user interface itself.
     */
    fun publish(next: ApprovedMemoryState) {
        synchronized(lock) { state = next }
        val bound = listeners.toList()
        if (bound.isEmpty()) return
        for (listener in bound) {
            try {
                listener(next)
            } catch (failure: RuntimeException) {
                // A broken listener never takes the downlink down.
            }
        }
    }

    /**
     * Watches the state of the downlink.
     *
     * The current state is replayed right away and every later change is delivered as well.
     * Closing the handle unbinds the listener.
     */
    fun observe(listener: (ApprovedMemoryState) -> Unit): AutoCloseable {
        val replay = synchronized(lock) {
            listeners.add(listener)
            state
        }
        try {
            listener(replay)
        } catch (failure: RuntimeException) {
            // A broken listener never takes the downlink down.
        }
        return AutoCloseable { listeners.remove(listener) }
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
