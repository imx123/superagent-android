package superagent.android.memory.candidate

import android.content.Context
import superagent.android.node.NodeConnectionConfig

/**
 * The runtime of the queue of the memory candidates of this device.
 *
 * The bridge owns the queue, the door and the uploader of one node of one control plane. The
 * node service starts it with the node and stops it with the node, so the candidates of this
 * device are sent by the lifecycle of the node and by no other one.
 *
 * **The bridge signs nothing.** It sends what the person of this device already confirmed, and
 * it never approves anything: a candidate the control plane took waits there for the review of
 * the control plane, and this device never claims the result of that review.
 */
internal class MemoryCandidateBridge(
    private val queue: MemoryCandidateQueue,
    private val transport: MemoryCandidateTransport,
    private val onState: (MemoryQueueState) -> Unit = {},
) {

    /** The uploader of the queue. */
    private val uploader = MemoryCandidateUploader(queue, transport) { state -> publish(state) }

    /** The registration of this uploader at the pump. */
    private var registration: AutoCloseable? = null

    /**
     * Starts the uploader.
     *
     * The uploader registers itself at the pump, so a screen that writes a candidate can ask
     * for a round without knowing the service.
     */
    fun start() {
        uploader.start()
        registration = MemoryCandidatePump.register { uploader.wake() }
    }

    /**
     * Stops the uploader and releases the door.
     *
     * The candidates that wait stay in the queue: they are sent by the next uploader, under the
     * very same intent.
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
    fun state(): MemoryQueueState = try {
        queue.summary()
    } catch (failure: Exception) {
        MemoryQueueState()
    }

    /** Wakes the uploader, so a candidate that was just written is sent right away. */
    fun wake() = uploader.wake()

    /** Publishes the state of the queue, so the screens show it. */
    private fun publish(state: MemoryQueueState) {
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
            onState: (MemoryQueueState) -> Unit = {},
        ): MemoryCandidateBridge = MemoryCandidateBridge(
            queue = MemoryCandidateQueue.open(context, config),
            transport = OkHttpMemoryCandidateTransport(config),
            onState = onState,
        )
    }
}
