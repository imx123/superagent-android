package superagent.android.local.intent

import android.content.Context
import superagent.android.node.NodeConnectionConfig

/**
 * The runtime of the queue of the intents of this device.
 *
 * The bridge owns the queue, the door and the uploader of one node of one control plane. The node
 * service starts it with the node and stops it with the node, so the intents of this device are
 * sent by the lifecycle of the node and by no other one.
 *
 * **The bridge signs nothing.** It sends what the person of this device already confirmed, and it
 * never decides anything: an intent the control plane holds is an intent the control plane holds,
 * and this device never claims a Ticket, an Assignment or a result of its own.
 */
internal class WorkIntentBridge(
    private val queue: WorkIntentQueue,
    private val transport: WorkIntentTransport,
    private val onState: (WorkIntentQueueState) -> Unit = {},
) {

    /** The uploader of the queue. */
    private val uploader = WorkIntentUploader(queue, transport) { state -> publish(state) }

    /** The registration of this uploader at the pump. */
    private var registration: AutoCloseable? = null

    /**
     * Starts the uploader.
     *
     * The uploader registers itself at the pump, so a screen that writes an intent can ask for a
     * round without knowing the service.
     */
    fun start() {
        uploader.start()
        registration = WorkIntentPump.register(wake = { uploader.wake() }, refresh = { uploader.requestRefresh() })
    }

    /**
     * Stops the uploader and releases the door.
     *
     * The intents that wait stay in the queue: they are sent by the next uploader, under the very
     * same UUID and the very same signature.
     */
    fun stop() {
        val current = registration
        registration = null
        try {
            current?.close()
        } catch (failure: Exception) {
            // The registration is gone either way.
        }
        uploader.stop()
        try {
            transport.close()
        } catch (failure: Exception) {
            // The door already closed its connections.
        }
    }

    /** The state of the queue as it is now. */
    fun state(): WorkIntentQueueState = try {
        queue.summary()
    } catch (failure: Exception) {
        WorkIntentQueueState()
    }

    /** Wakes the uploader, so an intent that was just written is sent right away. */
    fun wake() = uploader.wake()

    /** Asks the uploader to read the state of the control plane again. */
    fun refresh() = uploader.requestRefresh()

    /** Publishes the state of the queue, so the screens show it. */
    private fun publish(state: WorkIntentQueueState) {
        try {
            onState(state)
        } catch (failure: RuntimeException) {
            // A broken listener never takes the bridge down.
        }
    }

    companion object {

        /** Opens the bridge of one node of one control plane. */
        fun open(
            context: Context,
            config: NodeConnectionConfig,
            onState: (WorkIntentQueueState) -> Unit = {},
        ): WorkIntentBridge = WorkIntentBridge(
            queue = WorkIntentQueue.open(context, config),
            transport = OkHttpWorkIntentTransport(config),
            onState = onState,
        )
    }
}
