package superagent.android.node

import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.worker.AndroidWorkerReceiptOutbox
import superagent.android.worker.AndroidWorkerRuntime

/**
 * The interruption of a turn, as the control plane asks this node for it.
 *
 * The transport is replaced by a script, so the command arrives, the turn is interrupted and
 * the answer is checked without a control plane and without a network.
 */
class NodeSessionInterruptTest {
    private val credential = java.util.UUID.randomUUID().toString()

    /** The epoch a production control plane writes: an opaque token, not a number. */
    private val epoch = "3f0b1a52-7d84-4c19-9f2a-6e51c8b4d703"

    private val nodeId = "node-android-interrupt"

    private fun config() = NodeConnectionConfig(
        endpoint = "https://node.example.test",
        nodeId = nodeId,
        credential = credential,
    )

    private fun frame(id: String, data: String) = NodeFrame(event = "command", id = id, data = data)

    private fun registerFrame(id: String) = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-register",""" +
            """"at":"2026-01-01T00:00:00.000Z","type":"node.register"}""",
    )

    private fun workerCreateFrame(id: String) = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-worker",""" +
            """"at":"2026-01-01T00:00:02.000Z","type":"worker.create",""" +
            """"backendId":"android-native","sessionId":"worker-a","projectId":"project",""" +
            """"assignmentId":"a","ticketId":"t","workspace":"opaque-control-plane-path",""" +
            """"generations":{"assignmentEpoch":0,"sessionLifecycleEpoch":0,"toolTokenVersion":0},""" +
            """"profile":{"name":"worker.v1","permission":"workspace-write","tools":[],"deny":[]},""" +
            """"sessionToken":"opaque memory only","prompt":"work brief"}""",
    )

    private fun sessionMessageFrame(id: String) = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-message",""" +
            """"at":"2026-01-01T00:00:03.000Z","type":"session.message","sessionId":"worker-a",""" +
            """"text":"user input","inputIds":["in-1"]}""",
    )

    private fun sessionInterruptFrame(id: String, turn: String? = null) = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-interrupt",""" +
            """"at":"2026-01-01T00:00:04.000Z","type":"session.interrupt","sessionId":"worker-a"""" +
            (turn?.let { ""","turn":$it""" } ?: "") + "}",
    )

    @Test
    fun theNodeAdvertisesTheInterruptionOnlyWhenItOwnsAWorker() {
        val withoutWorker = NodeObservations.capabilities(workerAvailable = false)
        val withWorker = NodeObservations.capabilities(workerAvailable = true)

        assertFalse(withoutWorker.contains("turn-interrupt"))
        assertTrue(withWorker.contains("turn-interrupt"))
        // The other capabilities stay the same, so a node without a worker never names more
        // than it had before.
        assertTrue(withoutWorker.contains("session.cancel"))
        assertTrue(withWorker.contains("session.cancel"))

        // The status of the node carries the same list.
        val status = statusOf(workerAvailable = true)
        assertTrue(status.contains("\"turn-interrupt\""))
        val plain = statusOf(workerAvailable = false)
        assertFalse(plain.contains("\"turn-interrupt\""))
    }

    /** The status of the node, as the registration reports it. */
    private fun statusOf(workerAvailable: Boolean): String {
        val processor = NodeCommandProcessor(config(), NodeRunState(), workerAvailable)
        val actions = processor.handle(
            NodeCommandEnvelope(
                commandId = "command-0",
                type = NodeCommandDecoder.TYPE_REGISTER,
                idempotencyKey = "logical-register",
                nodeId = nodeId,
                registrationId = null,
            ),
            lease = "lease-1",
        )
        return requireNotNull(actions.status)
    }

    @Test
    fun anInterruptionIsAnsweredAndNoReceiptIsWritten() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2"),
                    sessionMessageFrame("$epoch:3"),
                    sessionInterruptFrame("$epoch:4"),
                ),
            ),
        )
        val model = HangingModel()
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> model }, outbox) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            // The frames are released one after the other, so the interruption really arrives
            // while the turn of the session runs.
            releaseWhen(transport) { transport.observations.any { it.contains("\"commandId\":\"$epoch:1\"") } }
            releaseWhen(transport) { transport.observations.any { it.contains("\"commandId\":\"$epoch:2\"") } }
            releaseWhen(transport) { model.awaitRequest(10_000) }

            // The interruption is answered.
            assertTrue(
                waitUntil {
                    transport.observations.any {
                        it.contains("\"commandId\":\"$epoch:4\"") && it.contains("\"ok\":true")
                    }
                },
            )
            // The end of the turn is published as an interruption of that turn.
            assertTrue(
                waitUntil {
                    transport.observations.any {
                        it.contains("\"kind\":\"turn-end\"") && it.contains("\"status\":\"interrupted\"")
                    }
                },
            )
            // An interruption is not the stop of a session, so no receipt is written.
            assertTrue(outbox.pending(nodeId, "android-native").isEmpty())
            assertTrue(transport.receipts.isEmpty())
        } finally {
            client.close()
        }
    }

    @Test
    fun anInterruptionWithoutASessionIsRefused() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    frame(
                        "$epoch:2",
                        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-interrupt",""" +
                            """"at":"2026-01-01T00:00:04.000Z","type":"session.interrupt"}""",
                    ),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> HangingModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            releaseWhen(transport) { transport.observations.any { it.contains("\"commandId\":\"$epoch:1\"") } }
            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:2\"") } },
            )
            // The interruption without a session is refused before the runtime sees it.
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:2\"") && it.contains("\"code\":\"invalid-work-command\"")
                },
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun anInterruptionWithATurnThatIsNotANumberIsRefused() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    sessionInterruptFrame("$epoch:2", turn = "\"one\""),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> HangingModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            releaseWhen(transport) { transport.observations.any { it.contains("\"commandId\":\"$epoch:1\"") } }
            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:2\"") } },
            )
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:2\"") && it.contains("\"code\":\"invalid-work-command\"")
                },
            )
        } finally {
            client.close()
        }
    }

    /** Releases the next frame of the transport, once the condition holds. */
    private fun releaseWhen(transport: ScriptedTransport, condition: () -> Boolean) {
        assertTrue(waitUntil { condition() })
        transport.releaseNextFrame()
    }

    private fun waitUntil(timeoutMillis: Long = 20_000, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(20)
        }
        return predicate()
    }

    private fun temporaryDirectory(): File {
        val directory = File.createTempFile("node-interrupt", "")
        assertTrue(directory.delete())
        assertTrue(directory.mkdirs())
        directory.deleteOnExit()
        return directory
    }

    /**
     * A model that waits for ever, so a turn of a session really stays in flight.
     */
    private class HangingModel : ModelClient {
        private val asked = CountDownLatch(1)

        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            asked.countDown()
            awaitCancellation()
        }

        /** True when the model was asked within the bound. */
        fun awaitRequest(timeoutMs: Long): Boolean = asked.await(timeoutMs, TimeUnit.MILLISECONDS)
    }

    /**
     * A transport that replays a script instead of talking to a control plane.
     *
     * Every frame after the first waits for the test to release it, so a command can be sent at
     * the moment the check needs it.
     */
    private class ScriptedTransport : NodeTransport {
        sealed class Step {
            class Frames(val connectionId: String, val frames: List<NodeFrame>) : Step()
        }

        private val steps = LinkedBlockingQueue<Step>()
        val observations = CopyOnWriteArrayList<String>()
        val receipts = CopyOnWriteArrayList<String>()
        private val gate = AtomicReference<CountDownLatch?>(null)

        fun script(step: Step) {
            steps.put(step)
        }

        /** Lets the transport serve the next frame. */
        fun releaseNextFrame() {
            gate.getAndSet(null)?.countDown()
        }

        override fun open(lastEventId: String?): NodeStream {
            val step = steps.poll(5, TimeUnit.SECONDS)
                ?: throw NodeTransportException(NodeFailureReason.NETWORK)
            val served = step as Step.Frames
            return object : NodeStream {
                override val connectionId: String = served.connectionId
                private var index = 0
                private val closed = CountDownLatch(1)

                override fun readFrame(): NodeFrame? {
                    if (index == served.frames.size) {
                        try {
                            closed.await()
                        } catch (failure: InterruptedException) {
                            Thread.currentThread().interrupt()
                        }
                        return null
                    }
                    if (index > 0) {
                        val latch = gate.get()
                        if (latch != null) {
                            try {
                                latch.await(30, TimeUnit.SECONDS)
                            } catch (failure: InterruptedException) {
                                Thread.currentThread().interrupt()
                            }
                        }
                    }
                    // The latch of the next frame is published before this frame is served, so
                    // a test may release it at any time.
                    if (index + 1 < served.frames.size) gate.set(CountDownLatch(1))
                    return served.frames[index++]
                }

                override fun close() {
                    closed.countDown()
                    releaseNextFrame()
                }
            }
        }

        override fun postObservation(connectionId: String, body: String): NodePostResult {
            observations.add(body)
            return NodePostResult.ACCEPTED
        }

        override fun postWorkerTerminalReceipt(body: String): NodeReceiptPostResult {
            receipts.add(body)
            return NodeReceiptPostResult.ACCEPTED
        }

        override fun cancel() {
            releaseNextFrame()
        }

        override fun close() {}
    }
}
