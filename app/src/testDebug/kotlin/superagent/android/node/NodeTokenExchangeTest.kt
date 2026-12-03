package superagent.android.node

import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.worker.AndroidWorkerCredentialBinding
import superagent.android.worker.AndroidWorkerRuntime

/**
 * The exchange of the credential of a worker session.
 *
 * The transport is replaced by a script, so the request of the exchange, the answer of the
 * control plane and the life of the credential are checked without a control plane and without
 * a network.
 */
class NodeTokenExchangeTest {
    private val credential = java.util.UUID.randomUUID().toString()

    /** The epoch a production control plane writes: an opaque token, not a number. */
    private val epoch = "3f0b1a52-7d84-4c19-9f2a-6e51c8b4d703"

    private val nodeId = "node-android-token"

    private val json = Json { ignoreUnknownKeys = true }

    private fun config() = NodeConnectionConfig(
        endpoint = "https://node.example.test",
        nodeId = nodeId,
        credential = credential,
    )

    private val binding = AndroidWorkerCredentialBinding(
        sessionId = "worker-a",
        assignmentId = "a",
        ticketId = "t",
        assignmentEpoch = 3L,
        sessionLifecycleEpoch = 5L,
        toolTokenVersion = 7L,
    )

    @Test
    fun theRequestNamesTheNodeTheBackendTheWorkAndTheGenerations() {
        val body = NodeTokenExchangeWire.request(nodeId, "android-native", binding)
        val root = json.parseToJsonElement(body).jsonObject

        assertEquals(nodeId, root["nodeId"]?.jsonPrimitive?.content)
        assertEquals("android-native", root["backendId"]?.jsonPrimitive?.content)
        assertEquals("t", root["ticketId"]?.jsonPrimitive?.content)
        assertEquals("a", root["assignmentId"]?.jsonPrimitive?.content)
        assertEquals("worker-a", root["controlSessionId"]?.jsonPrimitive?.content)

        assertEquals("3", root["assignmentEpoch"]?.jsonPrimitive?.content)
        assertEquals("5", root["sessionLifecycleEpoch"]?.jsonPrimitive?.content)
        assertEquals("7", root["toolTokenVersion"]?.jsonPrimitive?.content)

        // The request carries no secret of the node and no free form content.
        assertFalse(body.contains(credential))
        assertEquals(8, root.size)
    }

    @Test
    fun theAnswerOfTheControlPlaneIsRead() {
        val result = NodeTokenExchangeResponse.classify(
            200,
            """{"token":"a.b","expiresAt":"2036-01-02T03:04:05.000Z"}""",
        )

        assertEquals(NodeTokenExchangeOutcome.ISSUED, result.outcome)
        assertEquals("a.b", result.token)
        assertTrue(result.expiresAt > 0L)
    }

    @Test
    fun anAnswerWithoutACredentialIsATemporaryFailure() {
        val withoutToken = NodeTokenExchangeResponse.classify(200, """{"expiresAt":"2036-01-02T03:04:05.000Z"}""")
        assertEquals(NodeTokenExchangeOutcome.RETRYABLE, withoutToken.outcome)
        assertNull(withoutToken.token)

        val withoutMoment = NodeTokenExchangeResponse.classify(200, """{"token":"a.b"}""")
        assertEquals(NodeTokenExchangeOutcome.RETRYABLE, withoutMoment.outcome)

        val broken = NodeTokenExchangeResponse.classify(200, "not json")
        assertEquals(NodeTokenExchangeOutcome.RETRYABLE, broken.outcome)
    }

    @Test
    fun theRefusalsOfTheControlPlaneAreToldApart() {
        // The answers that will never change for a binding block the exchange of it.
        assertEquals(
            NodeTokenExchangeOutcome.REFUSED,
            NodeTokenExchangeResponse.classify(400, """{"code":"BAD_REQUEST"}""").outcome,
        )
        assertEquals(
            NodeTokenExchangeOutcome.FORBIDDEN,
            NodeTokenExchangeResponse.classify(403, """{"code":"PERMISSION_REVOKED"}""").outcome,
        )
        assertEquals(
            NodeTokenExchangeOutcome.NOT_FOUND,
            NodeTokenExchangeResponse.classify(404, """{"code":"TARGET_NOT_FOUND"}""").outcome,
        )
        assertEquals(
            NodeTokenExchangeOutcome.CONFLICT,
            NodeTokenExchangeResponse.classify(409, """{"code":"STALE_GENERATION"}""").outcome,
        )
        // The failures that may pass are tried again later.
        assertEquals(
            NodeTokenExchangeOutcome.CREDENTIAL,
            NodeTokenExchangeResponse.classify(401, "").outcome,
        )
        assertEquals(
            NodeTokenExchangeOutcome.RETRYABLE,
            NodeTokenExchangeResponse.classify(503, "").outcome,
        )
        assertEquals(
            NodeTokenExchangeOutcome.RETRYABLE,
            NodeTokenExchangeResponse.classify(429, "").outcome,
        )
    }

    @Test
    fun aCredentialThatExpiredIsExchangedAndTheNewOneIsInstalled() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(registerFrame("$epoch:1"), workerCreateFrame("$epoch:2", expiredToken())),
            ),
        )
        val renewedExpiry = System.currentTimeMillis() / 1000L + 600L
        transport.exchange = NodeTokenExchangeResult(
            outcome = NodeTokenExchangeOutcome.ISSUED,
            token = tokenWithExpiry(renewedExpiry, version = 1),
            expiresAt = renewedExpiry * 1000L,
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            // The credential of the resident worker is exchanged, because it really expired.
            assertTrue(waitUntil { transport.exchanges.isNotEmpty() })
            val request = json.parseToJsonElement(transport.exchanges.first()).jsonObject
            assertEquals(nodeId, request["nodeId"]?.jsonPrimitive?.content)
            assertEquals("android-native", request["backendId"]?.jsonPrimitive?.content)
            assertEquals("t", request["ticketId"]?.jsonPrimitive?.content)
            assertEquals("a", request["assignmentId"]?.jsonPrimitive?.content)
            assertEquals("worker-a", request["controlSessionId"]?.jsonPrimitive?.content)
            assertEquals("0", request["assignmentEpoch"]?.jsonPrimitive?.content)
            assertEquals("0", request["sessionLifecycleEpoch"]?.jsonPrimitive?.content)
            assertEquals("0", request["toolTokenVersion"]?.jsonPrimitive?.content)

            // The request never carries the credential of the node and never a lease.
            assertFalse(transport.exchanges.first().contains(credential))

            // The new credential is valid, so the worker is not exchanged again.
            Thread.sleep(3_000)
            assertEquals(1, transport.exchanges.size)
        } finally {
            client.close()
        }
    }

    @Test
    fun aCredentialThatIsStillValidIsNeverExchanged() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(registerFrame("$epoch:1"), workerCreateFrame("$epoch:2", validToken())),
            ),
        )
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            // The credential of the worker is still valid, so it is never exchanged.
            Thread.sleep(3_000)
            assertTrue(transport.exchanges.isEmpty())
        } finally {
            client.close()
        }
    }

    @Test
    fun aRefusedExchangeBlocksTheBindingAndIsNotTriedAgain() {
        val transport = ScriptedTransport()
        transport.script(
            ScriptedTransport.Step.Frames(
                "lease-1",
                listOf(registerFrame("$epoch:1"), workerCreateFrame("$epoch:2", expiredToken())),
            ),
        )
        transport.exchange = NodeTokenExchangeResult(NodeTokenExchangeOutcome.FORBIDDEN)
        val client = OutboundNodeClient(AndroidWorkerRuntime { _, _ -> AnsweringModel() }) { }
        client.transportFactory = NodeTransportFactory { transport }

        try {
            client.start(config())

            assertTrue(waitUntil { transport.exchanges.isNotEmpty() })
            // The refusal of the control plane will not change, so the exchange of this binding
            // is not tried again.
            Thread.sleep(5_000)
            assertEquals(1, transport.exchanges.size)
        } finally {
            client.close()
        }
    }

    // The creation of a worker, as the control plane sends it.
    private fun workerCreateFrame(id: String, sessionToken: String) = NodeFrame(
        event = "command",
        id = id,
        data = """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-worker",""" +
            """"at":"2026-01-01T00:00:02.000Z","type":"worker.create",""" +
            """"backendId":"android-native","sessionId":"worker-a","projectId":"project",""" +
            """"assignmentId":"a","ticketId":"t","workspace":"opaque-control-plane-path",""" +
            """"generations":{"assignmentEpoch":0,"sessionLifecycleEpoch":0,"toolTokenVersion":0},""" +
            """"profile":{"name":"worker.v1","permission":"workspace-write","tools":[],"deny":[]},""" +
            """"sessionToken":"$sessionToken","prompt":"work brief"}""",
    )

    private fun registerFrame(id: String) = NodeFrame(
        event = "command",
        id = id,
        data = """{"protocolVersion":1,"nodeId":"$nodeId","idempotencyKey":"logical-register",""" +
            """"at":"2026-01-01T00:00:00.000Z","type":"node.register"}""",
    )

    /**
     * A credential of the control plane that really expired.
     *
     * The credential is a two part token: the claims of the session and the signature of the
     * control plane. Only the claims are read here, for the bookkeeping of the expiry.
     */
    private fun expiredToken(): String = tokenWithExpiry(System.currentTimeMillis() / 1000L - 3600L)

    /** A credential of the control plane that is still valid. */
    private fun validToken(): String = tokenWithExpiry(System.currentTimeMillis() / 1000L + 3600L)

    /** A two part token whose claims carry the moment of its expiry. */
    private fun tokenWithExpiry(expiryInSeconds: Long, version: Int = 0): String {
        val claims = """{"v":1,"tv":$version,"sid":"worker-a","aid":"a","pid":"t","role":"worker","backend":"android","nodeId":"$nodeId","exp":$expiryInSeconds}"""
        val encoded = Base64.getUrlEncoder().withoutPadding().encodeToString(claims.toByteArray())
        return "$encoded.signature"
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
     * A transport that replays a script instead of talking to a control plane.
     *
     * The transport records the exchanges of the credentials, so the request and the life of the
     * credential can be checked.
     */
    private class ScriptedTransport : NodeTransport {
        sealed class Step {
            class Frames(val connectionId: String, val frames: List<NodeFrame>) : Step()
        }

        private val steps = LinkedBlockingQueue<Step>()
        val observations = CopyOnWriteArrayList<String>()
        val exchanges = CopyOnWriteArrayList<String>()

        /** The answer the transport gives to an exchange of a credential. */
        var exchange: NodeTokenExchangeResult = NodeTokenExchangeResult(NodeTokenExchangeOutcome.RETRYABLE)

        fun script(step: Step) {
            steps.put(step)
        }

        override fun open(lastEventId: String?): NodeStream {
            val step = steps.poll(5, TimeUnit.SECONDS)
                ?: throw NodeTransportException(NodeFailureReason.NETWORK)
            val served = step as Step.Frames
            val latch = java.util.concurrent.CountDownLatch(1)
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

        override fun exchangeWorkerToken(body: String): NodeTokenExchangeResult {
            exchanges.add(body)
            return exchange
        }

        override fun cancel() {}

        override fun close() {}
    }
}
