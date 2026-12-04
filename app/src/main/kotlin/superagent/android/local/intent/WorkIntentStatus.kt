package superagent.android.local.intent

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The state of the queue of the intents, as it is published to the screens.
 *
 * The publisher is a seam of its own: the node service pushes the state of the queue into it and
 * every screen that shows the queue reads it. **The state holds no secret and no words of an
 * intent**, so a screen may show it as it is.
 */
internal object WorkIntentStatus {

    /** The lock of the state. */
    private val lock = Any()

    /** The listeners of the state. */
    private val listeners = CopyOnWriteArrayList<(WorkIntentQueueState) -> Unit>()

    /** The state as it was published last. */
    @Volatile
    private var current = WorkIntentQueueState()

    /**
     * The thread of the screens.
     *
     * It is made when the first state is published, so a caller outside of the app — a test of the
     * queue, for example — never touches the platform.
     */
    private val mainHandler: Handler by lazy { Handler(Looper.getMainLooper()) }

    /** The state of the queue as it was published last. */
    fun snapshot(): WorkIntentQueueState = current

    /** Publishes a state to every listener that is bound right now. */
    fun publish(state: WorkIntentQueueState) {
        synchronized(lock) {
            if (current == state) return
            current = state
            // The deliveries are queued under the lock, so every listener sees the states in the
            // order they were published.
            listeners.forEach { listener -> mainHandler.post { deliver(listener, state) } }
        }
    }

    /**
     * Watches the state of the queue.
     *
     * The current state is replayed right away and every later change is delivered as well. The
     * listener is called on the thread of the screens, so a screen may touch its views right
     * away. Closing the handle unbinds the listener.
     */
    fun observe(listener: (WorkIntentQueueState) -> Unit): AutoCloseable {
        synchronized(lock) {
            listeners.add(listener)
            // The replay is queued under the lock, so a change that is published in parallel is
            // delivered after the replay and never before it.
            val replay = current
            mainHandler.post { deliver(listener, replay) }
        }
        return AutoCloseable { listeners.remove(listener) }
    }

    /** Hands a state to a listener; a broken listener never takes the queue down. */
    private fun deliver(listener: (WorkIntentQueueState) -> Unit, state: WorkIntentQueueState) {
        try {
            listener(state)
        } catch (failure: RuntimeException) {
            // The listener is broken, the queue keeps running.
        }
    }
}
