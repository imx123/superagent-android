package superagent.android.node

/**
 * The state of one node run.
 *
 * The state survives a foreground stop, so a later start with the same configuration resumes
 * instead of replaying work. A configuration that names another node starts from scratch.
 *
 * The reading position is a high water mark per server epoch. The epoch is an opaque token of the
 * control plane, so the node only compares sequence numbers of one epoch with each other. The
 * first acknowledged frame names the epoch of the run.
 *
 * Another epoch never takes the cursor over on its own: a frame of a foreign epoch is ignored,
 * so a late answer of an older run cannot move the cursor back. The control plane switches the
 * epoch on its own terms, by answering with a cursor gap and the place to resume from.
 */
internal class NodeRunState {
    private val lock = Any()

    private var cursorEpoch: String? = null
    private var cursorSequence: Long = 0L
    private var cursorRaw: String? = null
    private var statusSequence: Long = 0L
    private var registered: Boolean = false

    /** The result of the commands that were already executed. Bounded. */
    private val completed = LinkedHashMap<String, NodeCommandOutcome>()

    /** The cursor the node resumes from, in the form the control plane expects it. */
    fun cursorRaw(): String? = synchronized(lock) { cursorRaw }

    /**
     * Moves the cursor over a frame the node answered and the control plane accepted.
     *
     * The first acknowledged frame names the epoch of the run. After that only a frame of the
     * same epoch moves the cursor, and only forward. A frame of another epoch is left alone,
     * because the node cannot tell a newer epoch from an older one.
     */
    fun acknowledge(eventId: NodeEventId, rawId: String?) = synchronized(lock) {
        val currentEpoch = cursorEpoch
        val advances: Boolean
        if (currentEpoch == null) {
            advances = true
        } else {
            advances = eventId.epoch == currentEpoch && eventId.sequence > cursorSequence
        }
        if (advances) {
            cursorEpoch = eventId.epoch
            cursorSequence = eventId.sequence
            cursorRaw = rawId?.takeIf { it.isNotBlank() } ?: "$eventId"
        }
    }

    /**
     * Places the cursor exactly where the control plane asked to resume.
     *
     * This is the only way the epoch of the run changes. The control plane names the epoch and the
     * sequence of the place to resume from, so the cursor follows it even when the sequence is
     * lower than the one of the previous epoch.
     */
    fun forceResume(raw: String) = synchronized(lock) {
        val trimmed = raw.trim()
        val resumed = NodeEventId.parseResume(trimmed) ?: return@synchronized
        cursorEpoch = resumed.epoch
        cursorSequence = resumed.sequence
        cursorRaw = trimmed
    }

    /** The next sequence number for a `node.status` event. Always positive and increasing. */
    fun nextStatusSequence(): Long = synchronized(lock) {
        statusSequence += 1L
        if (statusSequence <= 0L) statusSequence = 1L
        statusSequence
    }

    /**
     * Starts a new lease.
     *
     * A lease belongs to one registration, so the node counts as registered only after the control
     * plane registers the node again.
     */
    fun beginLease() = synchronized(lock) { registered = false }

    /** True while the current lease holds a validated registration. */
    fun registered(): Boolean = synchronized(lock) { registered }

    fun markRegistered() = synchronized(lock) { registered = true }

    fun completed(key: String): NodeCommandOutcome? = synchronized(lock) { completed[key] }

    fun remember(key: String, outcome: NodeCommandOutcome) = synchronized(lock) {
        completed.remove(key)
        completed[key] = outcome
        while (completed.size > MAX_TRACKED_COMMANDS) {
            val oldest = completed.keys.firstOrNull() ?: break
            completed.remove(oldest)
        }
    }

    companion object {
        const val MAX_TRACKED_COMMANDS = 512
    }
}

/**
 * The run states of the process, one per configuration.
 *
 * The state outlives a client instance, so a stop followed by a later start resumes instead of
 * starting over. A configuration that names another node gets a clean state, and the credential of
 * a configuration is never kept here.
 */
internal object NodeRunHolder {
    private const val MAX_TRACKED_CONFIGS = 8

    private val lock = Any()
    private val states = LinkedHashMap<String, NodeRunState>()

    /** The state of the given configuration. */
    fun acquire(config: NodeConnectionConfig): NodeRunState = synchronized(lock) {
        val identity = NodeProcess.identityOf(config)
        val existing = states.remove(identity)
        val state = existing ?: NodeRunState()
        states[identity] = state
        while (states.size > MAX_TRACKED_CONFIGS) {
            val oldest = states.keys.firstOrNull() ?: break
            states.remove(oldest)
        }
        state
    }
}
