package superagent.android.node

import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.worker.AndroidWorkerReceiptOutbox
import superagent.android.worker.AndroidWorkerRuntime

/**
 * The delivery of the receipt of a stopped session.
 *
 * These checks drive the client of the node with a script instead of a control plane, so the
 * whole path of a stop is exercised without a network: the command arrives, the session is
 * stopped, the receipt is written to the disk and the receipt is sent to the control plane.
 *
 * The order of the two matters. The receipt is on the disk before the command is acknowledged,
 * so the node never claims a stop it cannot deliver, and only an accepted receipt leaves the
 * outbox, so a receipt that could not be sent is kept for the next try.
 */
class NodeReceiptDeliveryTest {
    private val credential = java.util.UUID.randomUUID().toString()

    /** The epoch a production control plane writes: an opaque token, not a number. */
    private val epoch = "3f0b1a52-7d84-4c19-9f2a-6e51c8b4d703"

    private val nodeId = "node-android-receipt"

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
     * The body carries the common fields of the wire and the fields of the work.
     */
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

    /** The stop of the session, as the control plane sends it. */
    private fun sessionCancelFrame(id: String) = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-stop",""" +
            """"at":"2026-01-01T00:00:03.000Z","type":"session.cancel","sessionId":"worker-a"}""",
    )

    @Test
    fun theReceiptIsOnTheDiskBeforeTheStopIsAcknowledgedAndIsSentToTheControlPlane() {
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
                ),
            ),
        )
        // The receipt is not accepted, so it stays in the outbox and the node tries again later.
        transport.receiptResult = NodeReceiptPostResult.RETRYABLE
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }, outbox) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            // The stop is acknowledged.
            assertTrue(
                waitUntil {
                    transport.observations.any {
                        it.contains("\"commandId\":\"$epoch:3\"") && it.contains("\"ok\":true")
                    }
                },
            )

            // The receipt is on the disk when the acknowledgement is posted, so the node never
            // claims a stop it cannot deliver.
            val ack = transport.observations.indexOfFirst {
                it.contains("\"commandId\":\"$epoch:3\"") && it.contains("\"ok\":true")
            }
            assertTrue(ack >= 0)
            assertTrue(transport.pendingAtObservation[ack] > 0)

            // The receipt reaches the control plane, and the body that was sent is the body that
            // is on the disk.
            assertTrue(waitUntil { transport.receipts.isNotEmpty() })
            val sent = transport.receipts.first()
            assertTrue(sent.contains("\"status\":\"stopped\""))
            assertTrue(sent.contains("\"controlSessionId\":\"worker-a\""))
            assertTrue(sent.contains("\"ticketId\":\"t\""))
            assertTrue(sent.contains("\"assignmentId\":\"a\""))
            assertTrue(sent.contains("\"nodeId\":\"$nodeId\""))
            assertTrue(sent.contains("\"backendId\":\"android-native\""))

            // The receipt that was sent is the receipt that was stored, so the control plane
            // reads exactly what the node wrote down.
            val stored = File(directory, AndroidWorkerReceiptOutbox.PENDING_DIRECTORY)
                .listFiles()
                ?.map { it.readText(StandardCharsets.UTF_8) }
                ?: emptyList()
            assertEquals(1, stored.size)
            assertEquals(stored.first(), sent)

            // A receipt that was not accepted stays in the outbox, so it is sent again later.
            assertEquals(1, outbox.pending(nodeId, "android-native").size)
        } finally {
            client.close()
        }
    }

    @Test
    fun anAcceptedReceiptLeavesTheOutbox() {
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
                ),
            ),
        )
        transport.receiptResult = NodeReceiptPostResult.ACCEPTED
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }, outbox) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(waitUntil { transport.receipts.isNotEmpty() })

            // Only the accepted receipt leaves the outbox.
            assertTrue(waitUntil { outbox.pending(nodeId, "android-native").isEmpty() })
        } finally {
            client.close()
        }
    }

    @Test
    fun aStopWithoutASessionIsRefusedAndNothingIsWritten() {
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
                        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-stop",""" +
                            """"at":"2026-01-01T00:00:03.000Z","type":"session.cancel"}""",
                    ),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }, outbox) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(
                waitUntil {
                    transport.observations.any { it.contains("\"commandId\":\"$epoch:2\"") }
                },
            )

            // The stop without a session is refused, and nothing is written to the outbox.
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:2\"") && it.contains("\"ok\":false")
                },
            )
            assertTrue(outbox.pending(nodeId, "android-native").isEmpty())
        } finally {
            client.close()
        }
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
        val directory = File.createTempFile("node-receipts", "")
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
    private class ScriptedTransport(private val outbox: AndroidWorkerReceiptOutbox) : NodeTransport {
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
                outbox.pending("node-android-receipt", "android-native").size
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
