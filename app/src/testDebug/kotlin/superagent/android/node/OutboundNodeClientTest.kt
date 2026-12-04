package superagent.android.node

import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.worker.AndroidWorkerRuntime

/**
 * The foreground client of the node.
 *
 * The transport is replaced by a script, so the handshake, the acknowledgement, the reconnect and
 * the recovery of a broken reading position are checked without a control plane and without a
 * network.
 */
class OutboundNodeClientTest {
    private val credential = "a-long-lived-secret"

    /** The epoch a production control plane writes: an opaque token, not a number. */
    private val epoch = "3f0b1a52-7d84-4c19-9f2a-6e51c8b4d703"

    /** Another epoch of the same control plane, used after the run was restarted. */
    private val otherEpoch = "9a72c14d-0e35-4b68-8d2f-15c3a90e6b42"

    private fun config(nodeId: String) = NodeConnectionConfig(
        endpoint = "https://node.example.test",
        nodeId = nodeId,
        credential = credential,
    )

    private fun frame(id: String, data: String) = NodeFrame(event = "command", id = id, data = data)

    /**
     * The payload the control plane really sends: a plain command without a command id, the name
     * of the command is the id of the frame.
     */
    private fun registerFrame(id: String, nodeId: String) = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-register",""" +
            """"at":"2026-01-01T00:00:00.000Z","type":"node.register"}""",
    )

    private fun heartbeatFrame(id: String) = frame(
        id,
        """{"protocolVersion":1,"idempotencyKey":"logical-heartbeat",""" +
            """"at":"2026-01-01T00:00:01.000Z","type":"node.heartbeat"}""",
    )

    @Test
    fun theNodeRegistersAnswersAHeartbeatAndKeepsItsPosition() {
        val nodeId = "node-android-registration"
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1", nodeId),
                    heartbeatFrame("$epoch:2"),
                ),
            ),
        )
        val states = CopyOnWriteArrayList<String>()
        val client = OutboundNodeClient { states.add(it) }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config(nodeId))

            assertTrue(waitUntil { transport.observations.size >= 4 })

            // The acknowledgement names the frame the control plane sent, because the payload
            // itself carries no command id.
            assertNotNull(
                transport.observations.firstOrNull { it.contains("\"commandId\":\"$epoch:1\"") },
            )
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:1\"") && it.contains("\"ok\":true")
                },
            )
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:2\"") && it.contains("\"ok\":true")
                },
            )
            // The node reports its status after the registration and after the heartbeat.
            assertTrue(transport.observations.count { it.contains("\"kind\":\"event\"") } == 2)
            assertTrue(transport.observations.any { it.contains("\"seq\":1") })
            assertTrue(transport.observations.any { it.contains("\"seq\":2") })

            // The position follows the frames that were answered.
            assertTrue(waitUntil { NodeRunHolder.acquire(config(nodeId)).cursorRaw() == "$epoch:2" })

            // The console text tells the user what happened, without any secret.
            assertTrue(states.contains(NodeStatusText.CONNECTED))
            assertTrue(states.contains(NodeStatusText.REGISTERED))
            assertTrue(states.contains(NodeStatusText.HEARTBEAT))
            assertFalse(states.any { it.contains(credential) || it.contains("node.example.test") })
        } finally {
            client.close()
        }
    }

    @Test
    fun theNodeRegistersAgainAndResumesAfterAReconnect() {
        val nodeId = "node-android-reconnect"
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames("lease-1", listOf(registerFrame("$epoch:1", nodeId))),
        )
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-2",
                listOf(
                    registerFrame("$epoch:2", nodeId),
                    heartbeatFrame("$epoch:3"),
                ),
            ),
        )
        val client = OutboundNodeClient { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config(nodeId))

            // The first lease is answered and the position moves over the registration.
            assertTrue(waitUntil { NodeRunHolder.acquire(config(nodeId)).cursorRaw() == "$epoch:1" })

            // The connection is lost.
            transport.releaseStream()

            assertTrue(waitUntil { transport.openedWith.size >= 2 })
            // The new stream starts where the previous one stopped.
            assertNull(transport.openedWith[0])
            assertEquals("$epoch:1", transport.openedWith[1])

            // The new lease registers again and answers the heartbeat.
            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:3\"") } },
            )
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:3\"") && it.contains("\"ok\":true")
                },
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun theNodeResumesWhereTheControlPlaneAsks() {
        val nodeId = "node-android-cursor-gap"
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Failure(
                NodeTransportException(NodeFailureReason.PROTOCOL, resumeFrom = "$otherEpoch:3"),
            ),
        )
        transport.script(
            ScriptedTransport.Step.Frames("lease-3", listOf(registerFrame("$otherEpoch:4", nodeId))),
        )
        val states = CopyOnWriteArrayList<String>()
        val client = OutboundNodeClient { states.add(it) }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config(nodeId))

            assertTrue(waitUntil { transport.openedWith.size >= 2 })
            assertEquals("$otherEpoch:3", transport.openedWith[1])
            assertTrue(states.contains(NodeStatusText.RESUMING))
            assertTrue(waitUntil {
                transport.observations.any {
                    it.contains("\"commandId\":\"$otherEpoch:4\"") && it.contains("\"ok\":true")
                }
            })
            // The position follows the epoch the control plane named, even with a lower number.
            assertTrue(
                waitUntil { NodeRunHolder.acquire(config(nodeId)).cursorRaw() == "$otherEpoch:4" },
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun theNodeResumesAtTheLowerNumberTheControlPlaneNames() {
        val nodeId = "node-android-lower-cursor"
        val transport = ScriptedTransport()
        // The first run reaches a high number of the epoch.
        transport.script(
            ScriptedTransport.Step.Frames("lease-1", listOf(registerFrame("$epoch:50", nodeId))),
        )
        // The control plane then asks for a lower number of the same epoch.
        transport.script(
            ScriptedTransport.Step.Failure(
                NodeTransportException(NodeFailureReason.PROTOCOL, resumeFrom = "$epoch:2"),
            ),
        )
        transport.script(
            ScriptedTransport.Step.Frames("lease-2", listOf(registerFrame("$epoch:3", nodeId))),
        )
        val client = OutboundNodeClient { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config(nodeId))

            assertTrue(waitUntil { NodeRunHolder.acquire(config(nodeId)).cursorRaw() == "$epoch:50" })

            // The connection is lost, so the node opens the stream again and the control plane
            // answers with a cursor gap.
            transport.releaseStream()

            // The stream is opened with the place the control plane named, even when its number is
            // lower than the one of the previous run.
            assertTrue(waitUntil { transport.openedWith.size >= 3 })
            assertEquals("$epoch:2", transport.openedWith[2])
            assertTrue(waitUntil {
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:3\"") && it.contains("\"ok\":true")
                }
            })
            assertTrue(
                waitUntil { NodeRunHolder.acquire(config(nodeId)).cursorRaw() == "$epoch:3" },
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun aFrameOfAnotherEpochNeverMovesThePositionBack() {
        val nodeId = "node-android-late-old-epoch"
        val transport = ScriptedTransport()
        // The control plane moves the run into another epoch.
        transport.script(
            ScriptedTransport.Step.Failure(
                NodeTransportException(NodeFailureReason.PROTOCOL, resumeFrom = "$otherEpoch:3"),
            ),
        )
        // A frame of the epoch the run came from arrives late and is answered anyway.
        transport.script(
            ScriptedTransport.Step.Frames("lease-5", listOf(registerFrame("$epoch:99", nodeId))),
        )
        val client = OutboundNodeClient { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config(nodeId))

            assertTrue(waitUntil { transport.openedWith.size >= 2 })
            assertEquals("$otherEpoch:3", transport.openedWith[1])
            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:99\"") } },
            )
            // The position stays in the epoch the control plane named.
            assertTrue(
                waitUntil { NodeRunHolder.acquire(config(nodeId)).cursorRaw() == "$otherEpoch:3" },
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun aChangedCertificateStopsTheStreamWithoutRetryOrRegistration() {
        val transport = ScriptedTransport()
        transport.script(ScriptedTransport.Step.Failure(NodeTransportException(NodeFailureReason.TRUST)))
        val states = CopyOnWriteArrayList<String>()
        val client = OutboundNodeClient { states.add(it) }
        client.transportFactory = NodeTransportFactory { transport }
        try {
            client.start(config("node-pin-change"))
            assertTrue(waitUntil { NodeStatusText.TRUST_REJECTED in states })
            Thread.sleep(800) // longer than initial retry
            assertEquals(1, transport.openedWith.size)
            assertTrue(transport.observations.isEmpty())
        } finally { client.close() }
    }

    @Test
    fun aRefusedCredentialStopsTheClient() {
        val nodeId = "node-android-refused"
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Failure(NodeTransportException(NodeFailureReason.CREDENTIAL)),
        )
        val states = CopyOnWriteArrayList<String>()
        val client = OutboundNodeClient { states.add(it) }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config(nodeId))

            assertTrue(waitUntil { states.contains(NodeStatusText.CREDENTIAL_REJECTED) })
            // The client does not keep trying a credential the control plane refused.
            Thread.sleep(1_200)
            assertEquals(1, transport.openedWith.size)
        } finally {
            client.close()
        }
    }

    @Test
    fun aWorkCommandIsRefusedBeforeTheNodeRegistered() {
        val nodeId = "node-android-work-unregistered"
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames("lease-1", listOf(workerCreateFrame("$epoch:1", nodeId))),
        )
        val client = OutboundNodeClient { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config(nodeId))

            assertTrue(
                waitUntil {
                    transport.observations.any { it.contains("\"commandId\":\"$epoch:1\"") }
                },
            )
            // The node never registered, so the work never ran.
            assertTrue(
                transport.observations.any {
                    it.contains("\"code\":\"not-registered\"")
                },
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun aWorkCommandOfAnotherNodeIsRefused() {
        val nodeId = "node-android-work-identity"
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1", nodeId),
                    workerCreateFrame("$epoch:2", "another-node"),
                ),
            ),
        )
        val client = OutboundNodeClient { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config(nodeId))

            assertTrue(
                waitUntil {
                    transport.observations.any { it.contains("\"commandId\":\"$epoch:2\"") }
                },
            )
            assertTrue(
                transport.observations.any { it.contains("\"code\":\"identity-mismatch\"") },
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun theAcknowledgementOfAWorkCommandComesBeforeItsFacts() {
        val nodeId = "node-android-work-order"
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1", nodeId),
                    workerCreateFrame("$epoch:2", nodeId),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config(nodeId))

            assertTrue(
                waitUntil {
                    transport.observations.any { it.contains("\"status\":\"idle\"") }
                },
            )
            // The acknowledgement of the creation is posted before the fact of the session.
            val ack = transport.observations.indexOfFirst {
                it.contains("\"commandId\":\"$epoch:2\"") && it.contains("\"ok\":true")
            }
            val fact = transport.observations.indexOfFirst { it.contains("\"status\":\"idle\"") }
            assertTrue(ack >= 0)
            assertTrue(fact >= 0)
            assertTrue(ack < fact)
        } finally {
            client.close()
        }
    }

    /**
     * The creation of a worker, as the control plane sends it.
     *
     * The body carries the common fields of the wire and the fields of the work.
     */
    private fun workerCreateFrame(id: String, nodeId: String) = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-worker",""" +
            """"at":"2026-01-01T00:00:02.000Z","type":"worker.create",""" +
            """"backendId":"android-native","sessionId":"worker-a","projectId":"project",""" +
            """"assignmentId":"a","ticketId":"t","workspace":"opaque-control-plane-path",""" +
            """"generations":{"assignmentEpoch":0,"sessionLifecycleEpoch":0,"toolTokenVersion":0},""" +
            """"profile":{"name":"worker.v1","permission":"workspace-write","tools":[],"deny":[]},""" +
            """"sessionToken":"opaque memory only","prompt":"work brief"}""",
    )

    /** A model of this device, so the runtime of a session really builds. */
    private class AnsweringModel : ModelClient {
        override fun complete(request: ModelRequest): kotlinx.coroutines.flow.Flow<ModelEvent> =
            kotlinx.coroutines.flow.flow {
                emit(ModelEvent.ToolCall("call-1", "finish", """{"response":"done"}"""))
                emit(ModelEvent.Completed)
            }
    }

    private fun waitUntil(timeoutMillis: Long = 8_000, predicate: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMillis
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return true
            Thread.sleep(20)
        }
        return predicate()
    }

    /** A transport that replays a script instead of talking to a control plane. */
    private class ScriptedTransport : NodeTransport {
        sealed class Step {
            class Frames(val connectionId: String, val frames: List<NodeFrame>) : Step()
            class Failure(val failure: NodeTransportException) : Step()
        }

        private val steps = LinkedBlockingQueue<Step>()
        val observations = CopyOnWriteArrayList<String>()
        val openedWith = CopyOnWriteArrayList<String?>()
        private val gate = AtomicReference<CountDownLatch?>(null)

        fun script(step: Step) {
            steps.put(step)
        }

        /** Ends the stream that is open, so the client reconnects. */
        fun releaseStream() {
            gate.get()?.countDown()
        }

        override fun open(lastEventId: String?): NodeStream {
            openedWith.add(lastEventId)
            val step = steps.poll(5, TimeUnit.SECONDS)
                ?: throw NodeTransportException(NodeFailureReason.NETWORK)
            if (step is Step.Failure) throw step.failure
            val served = step as Step.Frames
            val latch = CountDownLatch(1)
            gate.set(latch)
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
            observations.add(body)
            return NodePostResult.ACCEPTED
        }

        override fun cancel() {
            releaseStream()
        }

        override fun close() {
            releaseStream()
        }
    }
}
