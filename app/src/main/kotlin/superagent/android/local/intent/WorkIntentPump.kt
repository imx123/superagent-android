package superagent.android.local.intent

/**
 * The seam between the screens and the uploader of the queue.
 *
 * The node service registers its uploader here, so a screen that writes an intent can ask for a
 * round without knowing the service and without holding a credential. The pump carries nothing
 * but the call that wakes the uploader: no words, no signature and no secret.
 *
 * **Only the uploader of the running node sends.** A screen that writes an intent never sends it
 * itself, so there is never a second sender of the same UUID.
 */
internal object WorkIntentPump {

    /** The lock of the registration. */
    private val lock = Any()

    /** The uploader of the running node, when there is one. */
    @Volatile
    private var waker: (() -> Unit)? = null

    /** The reader of the state of the control plane of the running node, when there is one. */
    @Volatile
    private var refresher: (() -> Unit)? = null

    /**
     * Registers the uploader of the running node.
     *
     * The handle takes the registration away again, and it takes away only its own: an uploader
     * that was replaced never takes the registration of the one that replaced it.
     */
    fun register(wake: () -> Unit, refresh: () -> Unit = {}): AutoCloseable {
        synchronized(lock) {
            waker = wake
            refresher = refresh
        }
        return AutoCloseable {
            synchronized(lock) {
                if (waker === wake) {
                    waker = null
                    refresher = null
                }
            }
        }
    }

    /** Wakes the uploader of the running node, when there is one. */
    fun wake() {
        val wake = waker ?: return
        try {
            wake()
        } catch (failure: RuntimeException) {
            // The uploader is gone. The intent waits for the next round of the next uploader.
        }
    }

    /**
     * Asks the running node to read the state of the control plane again.
     *
     * It is a read: nothing is sent by it. A screen may ask for it without holding a credential.
     */
    fun refresh() {
        val refresh = refresher ?: return
        try {
            refresh()
        } catch (failure: RuntimeException) {
            // The uploader is gone. The records keep the last state the control plane stated.
        }
    }

    /** True when a node is running an uploader right now. */
    fun hasUploader(): Boolean = waker != null
}
