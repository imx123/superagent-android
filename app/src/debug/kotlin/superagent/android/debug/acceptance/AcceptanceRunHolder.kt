package superagent.android.debug.acceptance

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The run that is going on, for the whole process.
 *
 * The run lives longer than the screen that started it: the user may leave the screen, the
 * device may lock itself and the node service keeps running in the background. The holder owns
 * the one run of the process, it replays the last state to every screen that comes back and it
 * delivers every later state on the main thread.
 */
internal object AcceptanceRunHolder {

    private val lock = Any()
    private val listeners = CopyOnWriteArrayList<(AcceptanceRunView) -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    /** The run that is going on, null when nothing runs. */
    private var run: AcceptanceRun? = null

    /** The last state that was published. */
    @Volatile
    private var current = AcceptanceRunView()

    /** The last status the host reported, so a state without one keeps the steps on the screen. */
    @Volatile
    private var lastStatus: AcceptanceStatus? = null

    /**
     * Starts a run.
     *
     * A run that is already going on is not started again, so a second press of the button
     * cannot open a second connection to the host.
     */
    fun start(
        context: Context,
        pairing: AcceptancePairing,
        useFixtureModel: Boolean,
        useExistingModel: Boolean,
    ) {
        synchronized(lock) {
            if (run != null) return
            lastStatus = null
            current = AcceptanceRunView(
                phase = AcceptanceRunPhase.PREPARING,
                message = "正在准备本次验收…",
            )
            lateinit var created: AcceptanceRun
            created = AcceptanceRun(context.applicationContext) { view -> publish(created, view) }
            run = created
            created.start(pairing, useFixtureModel, useExistingModel)
        }
    }

    /** Asks the run to stop. */
    fun stop() {
        val running = synchronized(lock) { run }
        running?.stop()
    }

    /** True while a run is going on. */
    fun isRunning(): Boolean = synchronized(lock) { run != null }

    /** The last state of the run. */
    fun view(): AcceptanceRunView = current

    /**
     * Watches the state of the run.
     *
     * The current state is replayed right away and every later state is delivered as well. The
     * listener is called on the main thread, so the screen can be updated right away. Closing
     * the handle unbinds the listener.
     */
    fun observe(listener: (AcceptanceRunView) -> Unit): AutoCloseable {
        synchronized(lock) {
            listeners.add(listener)
            val replay = current
            mainHandler.post { deliver(listener, replay) }
        }
        return AutoCloseable { listeners.remove(listener) }
    }

    private fun publish(owner: AcceptanceRun, view: AcceptanceRunView) = synchronized(lock) {
        if (run !== owner) return@synchronized
        if (view.status != null) lastStatus = view.status
        val merged = if (view.status == null && lastStatus != null) view.copy(status = lastStatus) else view
        current = merged
        if (merged.phase == AcceptanceRunPhase.FINISHED) run = null
        mainHandler.post {
            listeners.forEach { listener -> deliver(listener, merged) }
        }
        Unit
    }

    private fun deliver(listener: (AcceptanceRunView) -> Unit, view: AcceptanceRunView) {
        try {
            listener(view)
        } catch (failure: RuntimeException) {
            // A broken listener never takes the run down.
        }
    }
}
