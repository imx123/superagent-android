package superagent.android.worker

import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import kotlin.io.encoding.Base64
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.node.NodeFailureReason
import superagent.android.node.NodePostResult
import superagent.android.node.NodeStream
import superagent.android.node.NodeTransport
import superagent.android.node.NodeTransportException
import superagent.android.node.NodeWorkerReportOutcome
import superagent.android.node.NodeWorkerReportResult

/**
 * The delivery of the reports of a worker.
 *
 * The uploader sends the reports that wait in the outbox, it confirms a delivery whose answer
 * was lost and it keeps a report that the control plane refused. The checks drive the worker
 * with the commands as the control plane sends them, so the reports really are made by the
 * model of the device and really wait on the disk before they are sent.
 */
class AndroidWorkerReportUploaderTest {

    private val json = Json { ignoreUnknownKeys = false }

    @Test
    fun aReportIsSentWithTheBearerOfItsSessionAndLeavesTheOutboxWhenItIsTaken() = runBlocking {
        val fixture = fixture(NodeWorkerReportOutcome.ACCEPTED, NodeWorkerReportOutcome.ACCEPTED)
        try {
            val pending = fixture.outbox.pending("node-1", "android-native")
            assertEquals(1, pending.size)

            fixture.uploader.drainOnce()

            // The report was sent with the bearer of the session it belongs to.
            assertEquals(1, fixture.transport.reports.size)
            assertEquals(fixture.token, fixture.transport.bearers.single())
            val sent = json.parseToJsonElement(fixture.transport.reports.single()).jsonObject
            assertEquals("t", sent["ticketId"]?.jsonPrimitive?.content)
            assertEquals("a", sent["assignmentId"]?.jsonPrimitive?.content)
            assertEquals(pending.single().callKey, sent["callKey"]?.jsonPrimitive?.content)
            assertEquals(
                "progress",
                sent["report"]?.jsonObject?.get("state")?.jsonPrimitive?.content,
            )
            // The three generations are at the top level of the body.
            assertEquals("0", sent["assignmentEpoch"]?.jsonPrimitive?.content)
            assertEquals("0", sent["sessionLifecycleEpoch"]?.jsonPrimitive?.content)
            assertEquals("0", sent["toolTokenVersion"]?.jsonPrimitive?.content)

            // A report the control plane took leaves the outbox.
            assertTrue(fixture.outbox.pending("node-1", "android-native").isEmpty())
        } finally {
            fixture.close()
        }
    }

    /**
     * A delivery whose answer was lost leaves the control plane in an unknown state. The report
     * is confirmed before it is sent again, so a lost answer never applies a report twice.
     */
    @Test
    fun anAmbiguousDeliveryIsConfirmedBeforeItIsSentAgain() = runBlocking {
        val fixture = fixture(NodeWorkerReportOutcome.AMBIGUOUS, NodeWorkerReportOutcome.ACCEPTED)
        try {
            fixture.uploader.drainOnce()

            // The report was sent once and then confirmed, never sent a second time.
            assertEquals(1, fixture.transport.reports.size)
            assertEquals(2, fixture.transport.confirmations.size)

            // The confirmation carries the long lived identity of the node and the request of
            // the report as it was sent.
            val confirm = json.parseToJsonElement(fixture.transport.confirmations.last()).jsonObject
            assertEquals("node-1", confirm["nodeId"]?.jsonPrimitive?.content)
            assertEquals("android-native", confirm["backendId"]?.jsonPrimitive?.content)
            assertEquals("t", confirm["ticketId"]?.jsonPrimitive?.content)
            assertEquals("a", confirm["assignmentId"]?.jsonPrimitive?.content)
            assertEquals(
                json.parseToJsonElement(fixture.transport.reports.single()),
                confirm["body"],
            )

            // The control plane holds the report, so it leaves the outbox.
            assertTrue(fixture.outbox.pending("node-1", "android-native").isEmpty())
        } finally {
            fixture.close()
        }
    }

    /**
     * A report the control plane does not hold waits for the next round. It keeps its original
     * payload, so the next try carries the very same bytes.
     */
    @Test
    fun aReportTheControlPlaneDoesNotHoldKeepsItsOriginalPayload() = runBlocking {
        val fixture = fixture(NodeWorkerReportOutcome.AMBIGUOUS, NodeWorkerReportOutcome.NOT_ACCEPTED)
        try {
            fixture.uploader.drainOnce()

            val pending = fixture.outbox.pending("node-1", "android-native")
            assertEquals(1, pending.size)
            assertEquals("progress", pending.single().report.state.wire)
            assertEquals("half way", pending.single().report.summary)
        } finally {
            fixture.close()
        }
    }

    /** A report the control plane refused for good is never sent again. */
    @Test
    fun aRefusedReportIsMovedIntoTheDeadLetters() = runBlocking {
        val fixture = fixture(NodeWorkerReportOutcome.REJECTED, NodeWorkerReportOutcome.ACCEPTED)
        try {
            val callKey = fixture.outbox.pending("node-1", "android-native").single().callKey

            fixture.uploader.drainOnce()

            assertTrue(fixture.outbox.pending("node-1", "android-native").isEmpty())
            // A refused report is never confirmed, because it will never be taken.
            assertEquals(1, fixture.transport.confirmations.size)
            // The report is kept apart, so it stops being sent.
            val dead = File(
                File(fixture.directory, AndroidWorkerReportOutbox.DEAD_LETTER_DIRECTORY),
                callKey + ".json",
            )
            assertTrue(dead.isFile)
        } finally {
            fixture.close()
        }
    }

    /**
     * A report of a session without a credential waits for the credential. The report is never
     * sent without the bearer of its session.
     */
    @Test
    fun aReportOfASessionWithoutACredentialWaits() = runBlocking {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        val worker = AndroidWorkerRuntime { _, _ -> ReportingModel() }
        worker.attachReports(AndroidWorkerReportIntegration(outbox = outbox, nodeId = "node-1"))
        val transport = FakeTransport(NodeWorkerReportOutcome.ACCEPTED, NodeWorkerReportOutcome.ACCEPTED)
        val uploader = AndroidWorkerReportUploader(outbox, worker, "node-1", { transport })
        try {
            // The session is created without a credential, so the report waits for one.
            assertTrue(requireNotNull(worker.handle("worker.create", createPayload(token = sessionToken()), "create-1") { }).ok)
            assertTrue(requireNotNull(worker.handle("session.message", messagePayload(), "message-1") { }).ok)
            withTimeout(10_000) { worker.awaitTurns("worker-a") }
            assertEquals(1, outbox.pending("node-1", "android-native").size)
            worker.forgetCredentials()

            uploader.drainOnce()

            // Nothing was sent, because there is no bearer of the session.
            assertTrue(transport.reports.isEmpty())
            // The report is still waiting in the outbox.
            assertEquals(1, outbox.pending("node-1", "android-native").size)
        } finally {
            worker.close()
        }
    }

    /**
     * The worker, the outbox and the transport of a check.
     */
    private class Fixture(
        val directory: File,
        val outbox: AndroidWorkerReportOutbox,
        val worker: AndroidWorkerRuntime,
        val transport: FakeTransport,
        val uploader: AndroidWorkerReportUploader,
        val token: String,
    ) {
        fun close() {
            worker.close()
        }
    }

    /** Builds a worker that really made a report and waits for it in the outbox. */
    private suspend fun fixture(
        report: NodeWorkerReportOutcome,
        confirm: NodeWorkerReportOutcome,
    ): Fixture {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        val worker = AndroidWorkerRuntime { _, _ -> ReportingModel() }
        worker.attachReports(AndroidWorkerReportIntegration(outbox = outbox, nodeId = "node-1"))
        val token = sessionToken()
        assertTrue(requireNotNull(worker.handle("worker.create", createPayload(token = token), "create-1") { }).ok)
        assertTrue(requireNotNull(worker.handle("session.message", messagePayload(), "message-1") { }).ok)
        withTimeout(10_000) { worker.awaitTurns("worker-a") }
        val transport = FakeTransport(report, confirm)
        val uploader = AndroidWorkerReportUploader(outbox, worker, "node-1", { transport })
        return Fixture(directory, outbox, worker, transport, uploader, token)
    }

    /**
     * The bearer of a session of the control plane.
     *
     * The bearer is opaque to the node: it is read out of its claims and it is never written to
     * the disk.
     */
    private fun sessionToken(): String {
        val claims = """{"v":1,"role":"worker","backend":"android","nodeId":"node-1",""" +
            """"sid":"worker-a","aid":"a","tv":0,"exp":4102444800}"""
        val encoded = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT)
            .encode(claims.toByteArray())
        return "$encoded.signature"
    }

    /** A transport that answers what the check needs and remembers what it was asked. */
    private class FakeTransport(
        private val report: NodeWorkerReportOutcome,
        private val confirm: NodeWorkerReportOutcome,
    ) : NodeTransport {
        /** The bodies of the reports that were sent. */
        val reports = mutableListOf<String>()

        /** The bearers the reports were sent with. */
        val bearers = mutableListOf<String>()

        /** The bodies of the confirmations that were sent. */
        val confirmations = mutableListOf<String>()

        override fun open(lastEventId: String?): NodeStream =
            throw NodeTransportException(NodeFailureReason.NETWORK)

        override fun postObservation(connectionId: String, body: String): NodePostResult =
            NodePostResult.ACCEPTED

        override fun postWorkerReport(body: String, sessionBearer: String): NodeWorkerReportResult {
            reports += body
            bearers += sessionBearer
            return NodeWorkerReportResult(report)
        }

        override fun confirmWorkerReport(body: String): NodeWorkerReportResult {
            confirmations += body
            return NodeWorkerReportResult(if (reports.isEmpty()) NodeWorkerReportOutcome.NOT_ACCEPTED else confirm)
        }

        override fun cancel() {}
    }

    // The payload of a creation of a session, as the control plane sends it.
    private fun createPayload(token: String?): JsonObject {
        val profile = linkedMapOf<String, JsonElement>(
            "name" to JsonPrimitive("worker.v1"),
            "prompt" to JsonPrimitive("role instructions"),
            "tools" to JsonArray(listOf(JsonPrimitive("control_report"))),
            "deny" to JsonArray(emptyList()),
            "permission" to JsonPrimitive("workspace-write"),
            "model" to JsonPrimitive("local-model"),
        )
        val fields = linkedMapOf<String, JsonElement>(
            "protocolVersion" to JsonPrimitive(1),
            "nodeId" to JsonPrimitive("node-1"),
            "at" to JsonPrimitive("2026-01-01T00:00:00.000Z"),
            "type" to JsonPrimitive("worker.create"),
            "backendId" to JsonPrimitive("android-native"),
            "sessionId" to JsonPrimitive("worker-a"),
            "projectId" to JsonPrimitive("project"),
            "assignmentId" to JsonPrimitive("a"),
            "ticketId" to JsonPrimitive("t"),
            "workspace" to JsonPrimitive("opaque-control-plane-path"),
            "generations" to JsonObject(
                linkedMapOf(
                    "assignmentEpoch" to JsonPrimitive(0),
                    "sessionLifecycleEpoch" to JsonPrimitive(0),
                    "toolTokenVersion" to JsonPrimitive(0),
                ),
            ),
            "profile" to JsonObject(profile),
            "prompt" to JsonPrimitive("work brief"),
        )
        if (token != null) fields["sessionToken"] = JsonPrimitive(token)
        return JsonObject(fields)
    }

    // The payload of a message of a session, as the control plane sends it.
    private fun messagePayload(sessionId: String = "worker-a"): JsonObject = JsonObject(
        linkedMapOf(
            "protocolVersion" to JsonPrimitive(1),
            "nodeId" to JsonPrimitive("node-1"),
            "at" to JsonPrimitive("2026-01-01T00:00:01.000Z"),
            "type" to JsonPrimitive("session.message"),
            "sessionId" to JsonPrimitive(sessionId),
            "text" to JsonPrimitive("user input"),
        ),
    )

    /**
     * A model of this device that reads the schema of the report tool, calls it and ends the
     * turn, so the runtime really runs the tool.
     */
    private class ReportingModel : ModelClient {
        private var stage = 0

        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val event = when (stage++) {
                0 -> ModelEvent.ToolCall(
                    "call-1",
                    "read_file",
                    """{"path":"/mcp/tools/${AndroidWorkerReportTool.QUALIFIED_NAME}/schema.json"}""",
                )
                1 -> ModelEvent.ToolCall(
                    "call-2",
                    AndroidWorkerReportTool.QUALIFIED_NAME,
                    """{"state":"progress","summary":"half way"}""",
                )
                else -> ModelEvent.ToolCall("call-3", "finish", """{"response":"done"}""")
            }
            emit(event)
            emit(ModelEvent.Completed)
        }
    }

    /** A directory of the test that is removed when the test is done. */
    private fun temporaryDirectory(): File {
        val directory = File.createTempFile("report-uploader", "")
        assertTrue(directory.delete())
        assertTrue(directory.mkdirs())
        directory.deleteOnExit()
        return directory
    }
}
