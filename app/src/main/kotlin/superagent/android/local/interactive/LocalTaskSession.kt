package superagent.android.local.interactive

/**
 * The state of the local task screen, as one entry of the history shows it.
 */
internal enum class LocalTaskPhase { IDLE, RUNNING, SUCCEEDED, FAILED, CANCELLED, INTERRUPTED }

/** One run of the screen: what the user typed and what came back. */
internal data class LocalTaskEntry(
    val id: Long,
    val prompt: String,
    val phase: LocalTaskPhase,
    val text: String,
    val needsModelConfiguration: Boolean = false,
)

/** The answer of the session to a start request. */
internal sealed interface LocalTaskStart {

    /** The run was admitted and the caller may start it. */
    data class Admitted(val id: Long) : LocalTaskStart

    /** A run is in flight, so a second start is refused instead of duplicating the request. */
    data object Busy : LocalTaskStart

    /** The typed text is blank. */
    data object Blank : LocalTaskStart

    /** The typed text is longer than the screen accepts. */
    data object TooLong : LocalTaskStart
}

/**
 * The process state of the local task screen.
 *
 * The session owns no runtime and starts nothing: it only admits one run at a time, records
 * the outcome of that run and keeps a bounded history. The history is written to the disk when
 * a [history] store is given, so a prompt, an answer, a refusal and a cancellation are still
 * there when the app is opened again.
 *
 * **A run that was in flight when the process went away is interrupted, and nothing else.** The
 * store reads such an entry back as interrupted, the session never resumes it and never starts
 * anything by itself: the next run is the next tap of the person.
 *
 * A cancel is decided under the lock of the session, so a run that ends at the same moment as
 * the cancel can never overwrite the cancellation with a late result.
 */
internal class LocalTaskSession(
    private val capacity: Int = DEFAULT_CAPACITY,
    private val history: LocalTaskHistoryStore? = null,
) {

    init {
        require(capacity in 1..MAX_CAPACITY) { "The history of a local task is bounded" }
    }

    private val lock = Any()
    private val entries = ArrayDeque<LocalTaskEntry>()
    private val listeners = mutableListOf<() -> Unit>()
    private var nextId = 1L
    private var activeId: Long? = null
    private var lastPhase = LocalTaskPhase.IDLE

    init {
        // The history of an earlier process. An entry that was still running is interrupted by
        // the store; nothing is admitted, started or resumed here.
        val restored = history?.let { store -> runCatching { store.load() }.getOrDefault(emptyList()) }.orEmpty()
        synchronized(lock) {
            entries.addAll(restored)
            trim()
            nextId = (entries.maxOfOrNull { it.id } ?: 0L) + 1L
            lastPhase = entries.lastOrNull()?.phase ?: LocalTaskPhase.IDLE
        }
    }

    /** Admits one run, or refuses it. The run itself is started by the caller. */
    fun tryStart(prompt: String): LocalTaskStart {
        val id = synchronized(lock) {
            if (activeId != null) return LocalTaskStart.Busy
            if (prompt.isBlank()) return LocalTaskStart.Blank
            if (prompt.length > MAX_PROMPT_LENGTH) return LocalTaskStart.TooLong
            val id = nextId++
            entries.addLast(LocalTaskEntry(id, prompt, LocalTaskPhase.RUNNING, RUNNING_TEXT))
            trim()
            activeId = id
            lastPhase = LocalTaskPhase.RUNNING
            persist()
            id
        }
        notifyChanged()
        return LocalTaskStart.Admitted(id)
    }

    /**
     * Cancels the run that is in flight.
     *
     * The result is false when nothing runs. The entry of the run becomes cancelled right
     * away, so the screen never waits for a model that does not answer a cancellation.
     */
    fun cancel(): Boolean {
        val cancelled = synchronized(lock) {
            val id = activeId ?: return@synchronized false
            activeId = null
            replace(id) { it.copy(phase = LocalTaskPhase.CANCELLED, text = CANCELLED_TEXT) }
            lastPhase = LocalTaskPhase.CANCELLED
            persist()
            true
        }
        if (cancelled) notifyChanged()
        return cancelled
    }

    /**
     * Records the outcome of the run with this id.
     *
     * A result that arrives after the run was cancelled, or for a run that already ended, is
     * dropped: a late answer never replaces the state the user already saw.
     */
    fun complete(id: Long, outcome: LocalTaskRunOutcome) {
        val changed = synchronized(lock) {
            if (activeId != id) return@synchronized false
            activeId = null
            val entry = when (outcome) {
                is LocalTaskRunOutcome.Succeeded ->
                    LocalTaskEntry(id, promptOf(id), LocalTaskPhase.SUCCEEDED, outcome.text)
                is LocalTaskRunOutcome.Failed ->
                    LocalTaskEntry(
                        id,
                        promptOf(id),
                        LocalTaskPhase.FAILED,
                        outcome.message,
                        outcome.needsModelConfiguration,
                    )
                LocalTaskRunOutcome.Cancelled ->
                    LocalTaskEntry(id, promptOf(id), LocalTaskPhase.CANCELLED, CANCELLED_TEXT)
            }
            replace(id) { entry }
            lastPhase = entry.phase
            persist()
            true
        }
        if (changed) notifyChanged()
    }

    /** True while a run is in flight. */
    fun isRunning(): Boolean = synchronized(lock) { activeId != null }
    fun isActive(id: Long): Boolean = synchronized(lock) { activeId == id }

    /** The phase of the newest entry, or idle when nothing ran yet. */
    fun phase(): LocalTaskPhase = synchronized(lock) { lastPhase }

    /** The history, oldest first. The copy never changes under the caller. */
    fun snapshot(): List<LocalTaskEntry> = synchronized(lock) { entries.toList() }

    /** Watches the changes of the session. The listener runs on the thread of the change. */
    fun addListener(listener: () -> Unit): AutoCloseable {
        synchronized(lock) { listeners += listener }
        return AutoCloseable { synchronized(lock) { listeners -= listener } }
    }

    private fun promptOf(id: Long): String = entries.firstOrNull { it.id == id }?.prompt.orEmpty()

    private fun replace(id: Long, transform: (LocalTaskEntry) -> LocalTaskEntry) {
        val index = entries.indexOfFirst { it.id == id }
        if (index >= 0) entries[index] = transform(entries[index])
    }

    private fun trim() {
        while (entries.size > capacity) entries.removeFirst()
    }

    /**
     * Writes the history to the disk.
     *
     * The write happens under the lock of the session, so the file always holds the newest state
     * and never an older one. A disk that cannot be written never takes the screen down: the run
     * and its outcome stay in the memory of this process.
     */
    private fun persist() {
        val store = history ?: return
        try {
            store.save(entries.toList())
        } catch (failure: Exception) {
            // The history of this process is still whole; it is only not on the disk.
        }
    }

    private fun notifyChanged() {
        val current = synchronized(lock) { listeners.toList() }
        current.forEach { listener -> runCatching { listener() } }
    }

    companion object {
        /** The largest prompt the screen accepts. */
        const val MAX_PROMPT_LENGTH = 8 * 1024

        /** The number of runs the screen keeps by default. */
        const val DEFAULT_CAPACITY = 20

        /** The largest history the screen accepts. */
        const val MAX_CAPACITY = 100

        internal const val RUNNING_TEXT = "运行中…"
        internal const val CANCELLED_TEXT = "已取消。"

        /**
         * The text of a run that was in flight when the process went away.
         *
         * The run did not complete and it was not cancelled: its outcome was never recorded, so
         * the screen says that it was interrupted instead of guessing.
         */
        internal const val INTERRUPTED_TEXT = "运行被中断：应用进程在这次运行结束前退出了，结果没有保存。请重新运行。"
    }
}
