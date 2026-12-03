package superagent.android.memory.candidate

/**
 * The seam between the screens and the uploader of the queue.
 *
 * The node service registers its uploader here, so a screen that writes a candidate can ask for
 * a round without knowing the service and without holding a credential. The pump carries
 * nothing but the call that wakes the uploader: no text, no signature and no secret.
 *
 * **Only the uploader of the running node sends.** A screen that writes a candidate never sends
 * it itself, so there is never a second sender of the same intent.
 */
internal object MemoryCandidatePump {

    /** The lock of the registration. */
    private val lock = Any()

    /** The uploader of the running node, when there is one. */
    @Volatile
    private var waker: (() -> Unit)? = null

    /**
     * Registers the uploader of the running node.
     *
     * The handle takes the registration away again, and it takes away only its own: a uploader
     * that was replaced never takes the registration of the one that replaced it.
     */
    fun register(wake: () -> Unit): AutoCloseable {
        synchronized(lock) { waker = wake }
        return AutoCloseable {
            synchronized(lock) {
                if (waker === wake) waker = null
            }
        }
    }

    /** Wakes the uploader of the running node, when there is one. */
    fun wake() {
        val wake = waker ?: return
        try {
            wake()
        } catch (failure: RuntimeException) {
            // The uploader is gone. The candidate waits for the next round of the next uploader.
        }
    }
}
