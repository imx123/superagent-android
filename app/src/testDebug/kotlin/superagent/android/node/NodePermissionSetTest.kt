package superagent.android.node

import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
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
 * The permission of a session, as the control plane asks this node for it.
 *
 * The remote policy may narrow the permission of a session and never widen it, so the checks
 * below drive the client of the node with a script instead of a control plane: the command
 * arrives, the permission is measured against the authority of the session and the answer of the
 * command is checked.
 *
 * The node changes nothing else. It never changes a setting of the user, it never touches a
 * local task, it never lifts a durable local revoke and it never unlocks a tool.
 */
class NodePermissionSetTest {
    private val credential = java.util.UUID.randomUUID().toString()

    /** The epoch a production control plane writes: an opaque token, not a number. */
    private val epoch = "3f0b1a52-7d84-4c19-9f2a-6e51c8b4d703"

    private val nodeId = "node-android-permission"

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
     * The permission of the profile is the authority of the session, so the creation decides
     * what a later permission may narrow.
     */
    private fun workerCreateFrame(id: String, permission: String) = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-worker",""" +
            """"at":"2026-01-01T00:00:02.000Z","type":"worker.create",""" +
            """"backendId":"android-native","sessionId":"worker-a","projectId":"project",""" +
            """"assignmentId":"a","ticketId":"t","workspace":"opaque-control-plane-path",""" +
            """"generations":{"assignmentEpoch":0,"sessionLifecycleEpoch":0,"toolTokenVersion":0},""" +
            """"profile":{"name":"worker.v1","permission":"$permission","tools":[],"deny":[]},""" +
            """"sessionToken":"opaque memory only","prompt":"work brief"}""",
    )

    /** The permission of a session, as the control plane sends it. */
    private fun permissionSetFrame(
        id: String,
        permission: String,
        sessionId: String = "worker-a",
        idempotencyKey: String = "logical-permission",
    ) = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"$idempotencyKey",""" +
            """"at":"2026-01-01T00:00:04.000Z","type":"permission.set",""" +
            """"sessionId":"$sessionId","permission":"$permission"}""",
    )

    /** The archive of a session, as the control plane sends it. */
    private fun sessionArchiveFrame(id: String) = frame(
        id,
        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-archive",""" +
            """"at":"2026-01-01T00:00:03.000Z","type":"session.archive","sessionId":"worker-a"}""",
    )

    @Test
    fun thePermissionOfAKnownSessionIsNarrowedAndAcknowledged() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2", "workspace-write"),
                    permissionSetFrame("$epoch:3", "read-only"),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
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
        } finally {
            client.close()
        }
    }

    @Test
    fun aPermissionThatWouldWidenTheSessionIsRefused() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2", "read-only"),
                    permissionSetFrame("$epoch:3", "workspace-write"),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:3\"") } },
            )
            // The remote policy may narrow the permission of a session, never widen it.
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:3\"") &&
                        it.contains("\"code\":\"permission-refused\"")
                },
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun aNarrowingStaysANarrowing() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2", "workspace-write"),
                    permissionSetFrame("$epoch:3", "read-only"),
                    permissionSetFrame("$epoch:4", "workspace-write", idempotencyKey = "logical-permission-2"),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            // The first permission narrows the session.
            assertTrue(
                waitUntil {
                    transport.observations.any {
                        it.contains("\"commandId\":\"$epoch:3\"") && it.contains("\"ok\":true")
                    }
                },
            )
            // The second one would widen it again, so it is refused.
            assertTrue(
                waitUntil {
                    transport.observations.any {
                        it.contains("\"commandId\":\"$epoch:4\"") && it.contains("\"ok\":false")
                    }
                },
            )
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:4\"") &&
                        it.contains("\"code\":\"permission-refused\"")
                },
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun aModeThatIsNotOneOfTheProtocolIsRefused() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2", "workspace-write"),
                    permissionSetFrame("$epoch:3", "full-access"),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:3\"") } },
            )
            // A mode this node does not know is never read as another mode.
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:3\"") &&
                        it.contains("\"code\":\"permission-refused\"")
                },
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun thePermissionOfASessionThisNodeDoesNotOwnIsRefused() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    permissionSetFrame("$epoch:2", "read-only", sessionId = "worker-b"),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:2\"") } },
            )
            // The session is really not here, so its permission is not changed.
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:2\"") && it.contains("\"code\":\"unknown-session\"")
                },
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun thePermissionOfATerminalSessionIsRefused() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2", "workspace-write"),
                    sessionArchiveFrame("$epoch:3"),
                    permissionSetFrame("$epoch:4", "read-only"),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }, outbox) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:4\"") } },
            )
            // The work of a session that ended is never resumed, so it takes no permission.
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:4\"") && it.contains("\"code\":\"session-stopped\"")
                },
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun aPermissionWithoutASessionIsRefused() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    frame(
                        "$epoch:2",
                        """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-permission",""" +
                            """"at":"2026-01-01T00:00:04.000Z","type":"permission.set",""" +
                            """"permission":"read-only"}""",
                    ),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(
                waitUntil { transport.observations.any { it.contains("\"commandId\":\"$epoch:2\"") } },
            )
            // The permission without a session is refused before the runtime sees it.
            assertTrue(
                transport.observations.any {
                    it.contains("\"commandId\":\"$epoch:2\"") &&
                        it.contains("\"code\":\"invalid-work-command\"")
                },
            )
        } finally {
            client.close()
        }
    }

    @Test
    fun thePermissionIsNeverPublishedAsAFactOfTheSession() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(
                    registerFrame("$epoch:1"),
                    workerCreateFrame("$epoch:2", "workspace-write"),
                    permissionSetFrame("$epoch:3", "read-only"),
                ),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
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

            // The permission of a session is not a fact of the session: the node answers the
            // command and publishes nothing else, so the work of the session never travels.
            val afterCreate = transport.observations.indexOfFirst {
                it.contains("\"commandId\":\"$epoch:2\"")
            }
            val afterPermission = transport.observations.indexOfFirst {
                it.contains("\"commandId\":\"$epoch:3\"")
            }
            assertTrue(afterCreate >= 0)
            assertTrue(afterPermission > afterCreate)
            // The only fact between the two commands is the fact of the creation itself.
            val facts = transport.observations
                .subList(afterCreate + 1, afterPermission)
                .filter { !it.contains("\"kind\":\"ack\"") }
            assertEquals(1, facts.size)
            // The mode of the permission never travels, and the answer of the command is the
            // only thing the node publishes for it.
            assertTrue(transport.observations.none { it.contains("read-only") })
        } finally {
            client.close()
        }
    }

    @Test
    fun theLadderOfThePermissionsOnlyGoesDown() {
        assertTrue(NodeWorkerPermission.narrows("workspace-write", "read-only"))
        assertTrue(NodeWorkerPermission.narrows("workspace-write", "workspace-write"))
        assertTrue(NodeWorkerPermission.narrows("read-only", "read-only"))
        assertEquals(false, NodeWorkerPermission.narrows("read-only", "workspace-write"))
        // A mode that is not on the ladder is never read as another mode.
        assertEquals(false, NodeWorkerPermission.narrows("full-access", "read-only"))
        assertEquals(false, NodeWorkerPermission.narrows("workspace-write", "full-access"))
        assertTrue(NodeWorkerPermission.isSupported("read-only"))
        assertTrue(NodeWorkerPermission.isSupported("workspace-write"))
        assertEquals(false, NodeWorkerPermission.isSupported("full-access"))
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
        val directory = File.createTempFile("node-permission", "")
        assertTrue(directory.delete())
        assertTrue(directory.mkdirs())
        directory.deleteOnExit()
        return directory
    }

    /** A transport that replays a script instead of talking to a control plane. */
    private class ScriptedTransport : NodeTransport {
        sealed class Step {
            class Frames(val connectionId: String, val frames: List<NodeFrame>) : Step()
        }

        private val steps = LinkedBlockingQueue<Step>()
        val observations = CopyOnWriteArrayList<String>()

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
            observations.add(body)
            return NodePostResult.ACCEPTED
        }

        override fun postWorkerTerminalReceipt(body: String): NodeReceiptPostResult =
            NodeReceiptPostResult.ACCEPTED

        override fun cancel() {}

        override fun close() {}
    }
}
