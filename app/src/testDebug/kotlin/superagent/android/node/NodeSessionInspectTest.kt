package superagent.android.node

import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.worker.AndroidWorkerRuntime

/**
 * The inspection of a session, as the control plane asks this node for it.
 *
 * The transport is replaced by a script, so the command arrives, the session is read and the
 * answer is checked without a control plane and without a network.
 */
class NodeSessionInspectTest {
    private val credential = java.util.UUID.randomUUID().toString()

    /** The epoch a production control plane writes: an opaque token, not a number. */
    private val epoch = "3f0b1a52-7d84-4c19-9f2a-6e51c8b4d703"

    private val nodeId = "node-android-inspect"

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
            """"profile":{"name":"worker.v1","permission":"workspace-write","tools":[],"deny":[],""" +
            """"model":"local-model"},""" +
            """"sessionToken":"opaque memory only","prompt":"work brief"}""",
    )

    private fun sessionMessageFrame(id: String) = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-message",""" +
            """"at":"2026-01-01T00:00:03.000Z","type":"session.message","sessionId":"worker-a",""" +
            """"text":"user input","inputIds":["in-1"]}""",
    )

    /**
     * The inspection of a session, as the control plane sends it.
     *
     * The fields of the command are given as they are, so a command without a session and a
     * command with an unexpected router detail are written the same way.
     */
    private fun sessionInspectFrame(
        id: String,
        fields: String,
        targetNodeId: String = nodeId,
        idempotencyKey: String = "logical-inspect",
    ) = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$targetNodeId","idempotencyKey":"$idempotencyKey",""" +
            """"at":"2026-01-01T00:00:04.000Z","type":"session.inspect"""" +
            (if (fields.isEmpty()) "" else ",$fields") + "}",
    )

    @Test
    fun theNodeAdvertisesTheInspectionOnlyWhenItOwnsAWorker() {
        val withoutWorker = NodeObservations.capabilities(workerAvailable = false)
        val withWorker = NodeObservations.capabilities(workerAvailable = true)

        assertFalse(withoutWorker.contains("session-inspect"))
        assertTrue(withWorker.contains("session-inspect"))
        // The other capabilities stay the same, so a node without a worker never names more
        // than it had before.
        assertTrue(withoutWorker.contains("session.cancel"))
        assertTrue(withWorker.contains("session.cancel"))

        // The status of the node carries the same list.
        val status = statusOf(workerAvailable = true)
        assertTrue(status.contains("\"session-inspect\""))
        val plain = statusOf(workerAvailable = false)
        assertFalse(plain.contains("\"session-inspect\""))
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
    fun anInspectionOfASessionThisNodeDoesNotOwnIsAnsweredWithAnAbsence() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2"),
                    sessionInspectFrame("$epoch:3", "\"sessionId\":\"worker-b\""),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            releaseWhen(transport) { transport.observations.any { it.contains("\"commandId\":\"$epoch:1\"") } }
            releaseWhen(transport) { transport.observations.any { it.contains("\"commandId\":\"$epoch:2\"") } }
            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"type\":\"session.inspected\"") } },
            )

            val event = eventOf(transport)
            // The observation is an ordinary event of the run.
            assertEquals("session.inspected", event["type"]?.jsonPrimitive?.content)
            assertEquals("worker", event["role"]?.jsonPrimitive?.content)
            assertEquals(nodeId, event["nodeId"]?.jsonPrimitive?.content)
            assertEquals("worker-b", event["sessionId"]?.jsonPrimitive?.content)
            // The request id is the idempotency key of the command.
            assertEquals("logical-inspect", event["requestId"]?.jsonPrimitive?.content)
            // The sequence number of the run is positive.
            assertTrue(requireNotNull(event["seq"]?.jsonPrimitive?.content).toLong() > 0L)
            // The session is not owned by this node, so it carries no state at all.
            assertEquals("", event["projectId"]?.jsonPrimitive?.content)
            assertNull(event["assignmentId"])

            val inspection = requireNotNull(event["inspection"]?.jsonObject)
            assertEquals("worker-b", inspection["sessionId"]?.jsonPrimitive?.content)
            assertEquals("false", inspection["found"]?.jsonPrimitive?.content)
            assertNull(inspection["status"])
            assertNull(inspection["turn"])
            assertNull(inspection["backendSessionId"])
            assertNull(inspection["ready"])
        } finally {
            client.close()
        }
    }

    @Test
    fun anInspectionOfARunningSessionNamesItsTurn() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2"),
                    sessionMessageFrame("$epoch:3"),
                    sessionInspectFrame("$epoch:4", "\"sessionId\":\"worker-a\""),
                ),
            ),
        )
        val model = HangingModel()
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> model }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            // The frames are released one after the other, so the inspection really arrives
            // while the turn of the session runs.
            releaseWhen(transport) { transport.observations.any { it.contains("\"commandId\":\"$epoch:1\"") } }
            releaseWhen(transport) { transport.observations.any { it.contains("\"commandId\":\"$epoch:2\"") } }
            releaseWhen(transport) { model.awaitRequest(10_000) }

            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"type\":\"session.inspected\"") } },
            )

            val event = eventOf(transport)
            // The binding of the session is the one of the runtime, not one of the command.
            assertEquals("worker-a", event["sessionId"]?.jsonPrimitive?.content)
            assertEquals("project", event["projectId"]?.jsonPrimitive?.content)
            assertEquals("a", event["assignmentId"]?.jsonPrimitive?.content)

            val inspection = requireNotNull(event["inspection"]?.jsonObject)
            assertEquals("worker-a", inspection["sessionId"]?.jsonPrimitive?.content)
            assertEquals("true", inspection["found"]?.jsonPrimitive?.content)
            assertEquals("running", inspection["status"]?.jsonPrimitive?.content)
            assertEquals("1", inspection["turn"]?.jsonPrimitive?.content)
            assertEquals("true", inspection["ready"]?.jsonPrimitive?.content)
            // The thread of the session exists, so the backend names the session.
            assertTrue(requireNotNull(inspection["backendSessionId"]?.jsonPrimitive?.content).isNotEmpty())
        } finally {
            client.close()
        }
    }

    @Test
    fun theAcknowledgementOfAnInspectionComesBeforeItsObservation() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2"),
                    sessionInspectFrame("$epoch:3", "\"sessionId\":\"worker-a\""),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            releaseWhen(transport) { transport.observations.any { it.contains("\"commandId\":\"$epoch:1\"") } }
            releaseWhen(transport) { transport.observations.any { it.contains("\"commandId\":\"$epoch:2\"") } }
            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"type\":\"session.inspected\"") } },
            )

            // The acknowledgement of the command is posted before the observation of the read.
            val ack = transport.observations.indexOfFirst {
                it.contains("\"commandId\":\"$epoch:3\"") && it.contains("\"ok\":true")
            }
            val observation = transport.observations.indexOfFirst { it.contains("\"type\":\"session.inspected\"") }
            assertTrue(ack >= 0)
            assertTrue(observation >= 0)
            assertTrue(ack < observation)

            // The acknowledgement is an acknowledgement and the observation is an event.
            assertTrue(transport.observations[ack].contains("\"kind\":\"ack\""))
            assertTrue(transport.observations[observation].contains("\"kind\":\"event\""))

            // The observation never carries the work of the session.
            val body = transport.observations[observation]
            assertFalse(body.contains("work brief"))
            assertFalse(body.contains("opaque memory only"))
            assertFalse(body.contains("local-model"))
        } finally {
            client.close()
        }
    }

    @Test
    fun anInspectionBeforeTheRegistrationIsRefused() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(sessionInspectFrame("$epoch:1", "\"sessionId\":\"worker-a\"")),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:1\"") } },
            )
            // The node never registered, so the read never happened.
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:1\"") && it.contains("\"code\":\"not-registered\"")
                },
            )
            assertTrue(transport.observations.none { it.contains("\"type\":\"session.inspected\"") })
        } finally {
            client.close()
        }
    }

    @Test
    fun anInspectionWithoutASessionIsRefused() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    sessionInspectFrame("$epoch:2", ""),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            releaseWhen(transport) { transport.observations.any { it.contains("\"commandId\":\"$epoch:1\"") } }
            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:2\"") } },
            )
            // The inspection without a session is refused before the runtime sees it.
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:2\"") && it.contains("\"code\":\"invalid-work-command\"")
                },
            )
            assertTrue(transport.observations.none { it.contains("\"type\":\"session.inspected\"") })
        } finally {
            client.close()
        }
    }

    @Test
    fun anInspectionWithUnexpectedRouterDetailsIsRefused() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    sessionInspectFrame(
                        "$epoch:2",
                        "\"sessionId\":\"worker-a\",\"routerDetails\":false",
                    ),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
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
            assertTrue(transport.observations.none { it.contains("\"type\":\"session.inspected\"") })
        } finally {
            client.close()
        }
    }

    @Test
    fun anInspectionWithTheRouterDetailsOfTheWireIsAnswered() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2"),
                    sessionInspectFrame(
                        "$epoch:3",
                        "\"sessionId\":\"worker-a\",\"routerDetails\":true",
                    ),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            releaseWhen(transport) { transport.observations.any { it.contains("\"commandId\":\"$epoch:1\"") } }
            releaseWhen(transport) { transport.observations.any { it.contains("\"commandId\":\"$epoch:2\"") } }
            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"type\":\"session.inspected\"") } },
            )

            val inspection = requireNotNull(eventOf(transport)["inspection"]?.jsonObject)
            assertEquals("true", inspection["found"]?.jsonPrimitive?.content)
            assertEquals("idle", inspection["status"]?.jsonPrimitive?.content)
        } finally {
            client.close()
        }
    }

    @Test
    fun anInspectionForAnotherNodeIsRefused() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    sessionInspectFrame("$epoch:2", "\"sessionId\":\"worker-a\"", "another-node"),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            releaseWhen(transport) { transport.observations.any { it.contains("\"commandId\":\"$epoch:1\"") } }
            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:2\"") } },
            )
            // The command names another node, so it never reads a session of this node.
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:2\"") && it.contains("\"code\":\"identity-mismatch\"")
                },
            )
            assertTrue(transport.observations.none { it.contains("\"type\":\"session.inspected\"") })
        } finally {
            client.close()
        }
    }

    /** The event of the inspection, as the node published it. */
    private fun eventOf(transport: ScriptedTransport): JsonObject {
        val body = transport.observations.first { it.contains("\"type\":\"session.inspected\"") }
        val root = Json.parseToJsonElement(body).jsonObject
        // The observation uses the same wrapper as every other event of the run.
        assertEquals("event", root["kind"]?.jsonPrimitive?.content)
        return requireNotNull(root["event"]?.jsonObject)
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

    /** A model of this device, so the runtime of a session really builds. */
    private class AnsweringModel : ModelClient {
        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            emit(ModelEvent.ToolCall("call-1", "finish", """{"response":"done"}"""))
            emit(ModelEvent.Completed)
        }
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

        override fun postWorkerTerminalReceipt(body: String): NodeReceiptPostResult =
            NodeReceiptPostResult.ACCEPTED

        override fun cancel() {
            releaseNextFrame()
        }

        override fun close() {}
    }
}
