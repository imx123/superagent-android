package superagent.android.node

import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.worker.AndroidWorkerReceiptOutbox
import superagent.android.worker.AndroidWorkerRuntime

/**
 * The archive of a session, as the control plane asks this node for it.
 *
 * These checks drive the client of the node with a script instead of a control plane, so the
 * whole path of an archive is exercised without a network: the command arrives, the session is
 * stopped, the receipt of the archive is written to the disk and the receipt is sent to the
 * control plane.
 *
 * The order matters. The receipt of the archive is on the disk before the command is
 * acknowledged, so the node never claims an archive it cannot deliver, and the receipt of an
 * earlier stop stays where it is, so both are sent by the one uploader of the client.
 */
class NodeSessionArchiveTest {
    private val credential = java.util.UUID.randomUUID().toString()

    /** The epoch a production control plane writes: an opaque token, not a number. */
    private val epoch = "3f0b1a52-7d84-4c19-9f2a-6e51c8b4d703"

    private val nodeId = "node-android-archive"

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

    /**
     * The creation of a worker, as the control plane sends it.
     *
     * The profile of the creation carries the permission of the session, so the creation is also
     * the moment the node learns the authority of the session.
     */
    private fun workerCreateFrame(id: String, permission: String = "workspace-write") = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-worker",""" +
            """"at":"2026-01-01T00:00:02.000Z","type":"worker.create",""" +
            """"backendId":"android-native","sessionId":"worker-a","projectId":"project",""" +
            """"assignmentId":"a","ticketId":"t","workspace":"opaque-control-plane-path",""" +
            """"generations":{"assignmentEpoch":0,"sessionLifecycleEpoch":0,"toolTokenVersion":0},""" +
            """"profile":{"name":"worker.v1","permission":"$permission","tools":[],"deny":[]},""" +
            """"sessionToken":"opaque memory only","prompt":"work brief"}""",
    )

    /** The archive of a session, as the control plane sends it. */
    private fun sessionArchiveFrame(
        id: String,
        sessionId: String = "worker-a",
        idempotencyKey: String = "logical-archive",
    ) = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"$idempotencyKey",""" +
            """"at":"2026-01-01T00:00:03.000Z","type":"session.archive","sessionId":"$sessionId"}""",
    )

    /** The stop of a session, as the control plane sends it. */
    private fun sessionCancelFrame(id: String) = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-stop",""" +
            """"at":"2026-01-01T00:00:03.000Z","type":"session.cancel","sessionId":"worker-a"}""",
    )

    /** The inspection of a session, as the control plane sends it. */
    private fun sessionInspectFrame(id: String) = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-inspect",""" +
            """"at":"2026-01-01T00:00:05.000Z","type":"session.inspect","sessionId":"worker-a"}""",
    )

    @Test
    fun theArchiveOfARunningSessionWritesItsReceiptBeforeTheAcknowledgement() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val transport = ScriptedTransport(outbox)
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2"),
                    sessionArchiveFrame("$epoch:3"),
                ),
            ),
        )
        // The receipt is not accepted, so it stays in the outbox and the node tries again later.
        transport.receiptResult = NodeReceiptPostResult.RETRYABLE
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }, outbox) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(
                waitUntil {
                    transport.observations.any {
                        it.contains("\"commandId\":\"$epoch:3\"") && it.contains("\"ok\":true")
                    }
                },
            )

            // The receipt of the archive is on the disk when the acknowledgement is posted, so
            // the node never claims an archive it cannot deliver.
            val ack = transport.observations.indexOfFirst {
                it.contains("\"commandId\":\"$epoch:3\"") && it.contains("\"ok\":true")
            }
            assertTrue(ack >= 0)
            assertTrue(transport.pendingAtObservation[ack] > 0)

            // The receipt carries the state of the archive and the binding of the session.
            val pending = outbox.pending(nodeId, "android-native")
            assertEquals(1, pending.size)
            assertEquals("archived", pending.first().status.wire)
            assertEquals("worker-a", pending.first().controlSessionId)
            assertEquals("t", pending.first().ticketId)
            assertEquals("a", pending.first().assignmentId)
            assertEquals(nodeId, pending.first().nodeId)

            // The receipt reaches the control plane through the uploader of the client.
            assertTrue(waitUntil { transport.receipts.isNotEmpty() })
            val sent = Json.parseToJsonElement(transport.receipts.first()).jsonObject
            assertEquals("archived", sent["status"]?.jsonPrimitive?.content)
            assertEquals("worker-a", sent["controlSessionId"]?.jsonPrimitive?.content)
        } finally {
            client.close()
        }
    }

    @Test
    fun theReceiptOfAnEarlierStopIsKeptAndTheArchiveAddsItsOwn() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val transport = ScriptedTransport(outbox)
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2"),
                    sessionCancelFrame("$epoch:3"),
                    sessionArchiveFrame("$epoch:4"),
                ),
            ),
        )
        transport.receiptResult = NodeReceiptPostResult.RETRYABLE
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }, outbox) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(
                waitUntil {
                    transport.observations.any {
                        it.contains("\"commandId\":\"$epoch:4\"") && it.contains("\"ok\":true")
                    }
                },
            )

            // The receipt of the stop is still there: the archive never replaces it.
            val pending = outbox.pending(nodeId, "android-native")
            assertEquals(2, pending.size)
            val states = pending.map { it.status.wire }.sorted()
            assertEquals(listOf("archived", "stopped"), states)

            // Both receipts are replayed by the one uploader of the client.
            assertTrue(waitUntil { transport.receipts.size >= 2 })
            val sent = transport.receipts.map {
                Json.parseToJsonElement(it).jsonObject["status"]?.jsonPrimitive?.content
            }
            assertTrue(sent.contains("stopped"))
            assertTrue(sent.contains("archived"))
        } finally {
            client.close()
        }
    }

    @Test
    fun aDuplicateArchiveWritesOneReceipt() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val transport = ScriptedTransport(outbox)
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2"),
                    sessionArchiveFrame("$epoch:3", idempotencyKey = "logical-archive-1"),
                    sessionArchiveFrame("$epoch:4", idempotencyKey = "logical-archive-2"),
                ),
            ),
        )
        transport.receiptResult = NodeReceiptPostResult.RETRYABLE
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }, outbox) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            // Both archives are answered: the second one repeats the first one.
            assertTrue(
                waitUntil {
                    transport.observations.any {
                        it.contains("\"commandId\":\"$epoch:3\"") && it.contains("\"ok\":true")
                    } &&
                        transport.observations.any {
                            it.contains("\"commandId\":\"$epoch:4\"") && it.contains("\"ok\":true")
                        }
                },
            )

            // The receipt of the archive is written once, so the identity of the terminal state
            // of the session never changes.
            val pending = outbox.pending(nodeId, "android-native")
            assertEquals(1, pending.size)
            assertEquals("archived", pending.first().status.wire)
        } finally {
            client.close()
        }
    }

    @Test
    fun theArchiveOfASessionThisNodeDoesNotOwnIsRefused() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val transport = ScriptedTransport(outbox)
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    sessionArchiveFrame("$epoch:2", sessionId = "worker-b"),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }, outbox) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:2\"") } },
            )
            // The session is really not here, so the archive is refused and nothing is written.
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:2\"") && it.contains("\"code\":\"unknown-session\"")
                },
            )
            assertTrue(outbox.pending(nodeId, "android-native").isEmpty())
        } finally {
            client.close()
        }
    }

    @Test
    fun anArchiveWithoutASessionIsRefused() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val transport = ScriptedTransport(outbox)
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    frame(
                        "$epoch:2",
                        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-archive",""" +
                            """"at":"2026-01-01T00:00:03.000Z","type":"session.archive"}""",
                    ),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }, outbox) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:2\"") } },
            )
            // The archive without a session is refused before the runtime sees it.
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:2\"") &&
                        it.contains("\"code\":\"invalid-work-command\"")
                },
            )
            assertTrue(outbox.pending(nodeId, "android-native").isEmpty())
        } finally {
            client.close()
        }
    }

    @Test
    fun anArchiveBeforeTheRegistrationIsRefused() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val transport = ScriptedTransport(outbox)
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(sessionArchiveFrame("$epoch:1")),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }, outbox) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:1\"") } },
            )
            // The node never registered, so the archive never ran.
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:1\"") && it.contains("\"code\":\"not-registered\"")
                },
            )
            assertTrue(outbox.pending(nodeId, "android-native").isEmpty())
        } finally {
            client.close()
        }
    }

    @Test
    fun anArchiveWithoutAReceiptStoreIsRefused() {
        val transport = ScriptedTransport(null)
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2"),
                    sessionArchiveFrame("$epoch:3"),
                ),
            ),
        )
        // The node owns no place for the receipts of its sessions, so it cannot deliver the
        // receipt of the archive.
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:3\"") } },
            )
            // The archive is refused, because the node may not claim an archive it cannot
            // deliver.
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:3\"") && it.contains("\"ok\":false")
                },
            )
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:3\"") &&
                        it.contains("\"code\":\"archive-not-confirmed\"")
                },
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun theInspectionOfAnArchivedSessionDoesNotSayStopped() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val transport = ScriptedTransport(outbox)
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2"),
                    sessionArchiveFrame("$epoch:3"),
                    sessionInspectFrame("$epoch:4"),
                ),
            ),
        )
        transport.receiptResult = NodeReceiptPostResult.RETRYABLE
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }, outbox) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(
                waitUntil {
                    transport.observations.any { it.contains("\"type\":\"session.inspected\"") }
                },
            )

            val inspection = requireNotNull(
                Json.parseToJsonElement(transport.observations.first { it.contains("\"type\":\"session.inspected\"") })
                    .jsonObject["event"]
                    ?.jsonObject
                    ?.get("inspection")
                    ?.jsonObject,
            )
            // The session was archived, so the node says that and not that it was stopped.
            assertEquals("true", inspection["found"]?.jsonPrimitive?.content)
            assertEquals("archived", inspection["status"]?.jsonPrimitive?.content)
            assertFalse(inspection["status"]?.jsonPrimitive?.content == "stopped")
        } finally {
            client.close()
        }
    }

    @Test
    fun theNodeAdvertisesTheArchiveOnlyWithAWorkerAndAReceiptStore() {
        val withBoth = NodeObservations.capabilities(workerAvailable = true, receiptStoreAvailable = true)
        val withWorkerOnly = NodeObservations.capabilities(workerAvailable = true, receiptStoreAvailable = false)
        val withStoreOnly = NodeObservations.capabilities(workerAvailable = false, receiptStoreAvailable = true)

        assertTrue(withBoth.contains("session.archive"))
        assertFalse(withWorkerOnly.contains("session.archive"))
        assertFalse(withStoreOnly.contains("session.archive"))

        // The stop of a session stays advertised, and the node names nothing it cannot do.
        assertTrue(withBoth.contains("session.cancel"))
        assertTrue(withWorkerOnly.contains("session.cancel"))
        assertFalse(withBoth.contains("git"))
        assertFalse(withBoth.contains("resume"))
        assertFalse(withBoth.contains("delivery"))
    }

    /** A model of this device, so the runtime of a session really builds. */
    private class AnsweringModel : ModelClient {
        override fun complete(request: ModelRequest): kotlinx.coroutines.flow.Flow<ModelEvent> =
            kotlinx.coroutines.flow.flow {
                emit(ModelEvent.ToolCall("call-1", "finish", """{"response":"done"}"""))
                emit(ModelEvent.Completed)
            }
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
        val directory = File.createTempFile("node-archive", "")
        assertTrue(directory.delete())
        assertTrue(directory.mkdirs())
        directory.deleteOnExit()
        return directory
    }

    /**
     * A transport that replays a script instead of talking to a control plane.
     *
     * The transport also records the receipts it was given and the number of receipts that
     * waited in the outbox when an observation was posted, so the order of the receipt and the
     * acknowledgement can be checked.
     */
    private class ScriptedTransport(private val outbox: AndroidWorkerReceiptOutbox?) : NodeTransport {
        sealed class Step {
            class Frames(val connectionId: String, val frames: List<NodeFrame>) : Step()
        }

        private val steps = LinkedBlockingQueue<Step>()
        val observations = CopyOnWriteArrayList<String>()
        val receipts = CopyOnWriteArrayList<String>()

        /** The number of receipts that waited in the outbox when an observation was posted. */
        val pendingAtObservation = CopyOnWriteArrayList<Int>()

        /** The answer the transport gives to a receipt. */
        var receiptResult: NodeReceiptPostResult = NodeReceiptPostResult.ACCEPTED

        fun script(step: Step) {
            steps.put(step)
        }

        override fun open(lastEventId: String?): NodeStream {
            val step = steps.poll(5, TimeUnit.SECONDS)
                ?: throw NodeTransportException(NodeFailureReason.NETWORK)
            val served = step as Step.Frames
            val latch = CountDownLatch(1)
            return object : NodeStream {
                override val connectionId: String = served.connectionId
                private var index = 0

                override fun readFrame(): NodeFrame? {
                    if (index < served.frames.size) return served.frames[index++]
                    try {
                        latch.await()
                    } catch (failure: InterruptedException) {
                        Thread.currentThread().interrupt()
                    }
                    return null
                }

                override fun close() {
                    latch.countDown()
                }
            }
        }

        override fun postObservation(connectionId: String, body: String): NodePostResult {
            // The count of the receipts that wait in the outbox is taken at the moment the
            // observation is posted, so the order of the receipt and the acknowledgement can be
            // checked.
            val waiting = try {
                outbox?.pending("node-android-archive", "android-native")?.size ?: 0
            } catch (failure: Exception) {
                0
            }
            pendingAtObservation.add(waiting)
            observations.add(body)
            return NodePostResult.ACCEPTED
        }

        override fun postWorkerTerminalReceipt(body: String): NodeReceiptPostResult {
            receipts.add(body)
            return receiptResult
        }

        override fun cancel() {}

        override fun close() {}
    }
}
