package superagent.android.worker

import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The report tool of a worker session.
 *
 * The checks drive the worker with the commands as the control plane sends them, so the model of
 * the device really calls the tool and the report really lands in the outbox. They check the
 * three things that matter: the model only names the state, the summary and the question of the
 * report, the identity of the report comes from the worker runtime, and a session that may not
 * report never gets a report.
 */
class AndroidWorkerReportToolTest {

    @Test
    fun aReportOfTheModelIsQueuedWithTheIdentityOfTheSession() = runBlocking {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        val model = ReportingModel("""{"state":"progress","summary":"half way"}""")
        val worker = worker(model)
        worker.attachReports(AndroidWorkerReportIntegration(outbox = outbox, nodeId = "node-1"))
        try {
            assertTrue(requireNotNull(worker.handle("worker.create", createPayload(), "create-1") { }).ok)
            assertTrue(
                requireNotNull(worker.handle("session.message", messagePayload(), "message-1") { }).ok,
            )
            withTimeout(10_000) { worker.awaitTurns("worker-a") }

            // The report is on the disk before the model is told that it was reported.
            val pending = outbox.pending("node-1", "android-native")
            assertEquals(1, pending.size)
            val record = pending[0]
            // The identity of the report is the identity of the session, never the arguments of
            // the model.
            assertEquals("worker-a", record.sessionId)
            assertEquals("t", record.ticketId)
            assertEquals("a", record.assignmentId)
            assertEquals(AndroidWorkerReportState.PROGRESS, record.report.state)
            assertEquals("half way", record.report.summary)
            assertNull(record.report.question)
            assertEquals("node-1", record.nodeId)
            assertEquals("android-native", record.backendId)
            // The key of the call is the key of the runtime, not something the model chose.
            assertTrue(AndroidWorkerReportCallKey.isCallKey(record.callKey))

            // The local result says that the report is queued.
            assertTrue(model.toolOutput.contains("queued"))
        } finally {
            worker.close()
        }
    }

    @Test
    fun aQuestionOfTheModelIsCarried() = runBlocking {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        val worker = worker(ReportingModel("""{"state":"blocked","summary":"waiting","question":"which branch?"}"""))
        worker.attachReports(AndroidWorkerReportIntegration(outbox = outbox, nodeId = "node-1"))
        try {
            assertTrue(requireNotNull(worker.handle("worker.create", createPayload(), "create-1") { }).ok)
            assertTrue(
                requireNotNull(worker.handle("session.message", messagePayload(), "message-1") { }).ok,
            )
            withTimeout(10_000) { worker.awaitTurns("worker-a") }

            val record = outbox.pending("node-1", "android-native").single()
            assertEquals(AndroidWorkerReportState.BLOCKED, record.report.state)
            assertEquals("which branch?", record.report.question)
        } finally {
            worker.close()
        }
    }

    /**
     * The model may only name the state, the summary and the question of the report. A field
     * that is not one of them is refused, so a model can never smuggle a ticket, an assignment
     * or a path into a report.
     */
    @Test
    fun aReportThatNamesAnotherFieldIsRefused() = runBlocking {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        val worker = worker(
            ReportingModel("""{"state":"progress","summary":"half way","ticketId":"another"}"""),
        )
        worker.attachReports(AndroidWorkerReportIntegration(outbox = outbox, nodeId = "node-1"))
        try {
            assertTrue(requireNotNull(worker.handle("worker.create", createPayload(), "create-1") { }).ok)
            assertTrue(
                requireNotNull(worker.handle("session.message", messagePayload(), "message-1") { }).ok,
            )
            withTimeout(10_000) { worker.awaitTurns("worker-a") }

            assertTrue(outbox.pending("node-1", "android-native").isEmpty())
        } finally {
            worker.close()
        }
    }

    @Test
    fun aReportWithoutASummaryIsRefused() = runBlocking {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        val worker = worker(ReportingModel("""{"state":"progress","summary":"  "}"""))
        worker.attachReports(AndroidWorkerReportIntegration(outbox = outbox, nodeId = "node-1"))
        try {
            assertTrue(requireNotNull(worker.handle("worker.create", createPayload(), "create-1") { }).ok)
            assertTrue(
                requireNotNull(worker.handle("session.message", messagePayload(), "message-1") { }).ok,
            )
            withTimeout(10_000) { worker.awaitTurns("worker-a") }

            assertTrue(outbox.pending("node-1", "android-native").isEmpty())
        } finally {
            worker.close()
        }
    }

    @Test
    fun aStateThatIsNotKnownIsRefused() = runBlocking {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        val worker = worker(ReportingModel("""{"state":"invented","summary":"half way"}"""))
        worker.attachReports(AndroidWorkerReportIntegration(outbox = outbox, nodeId = "node-1"))
        try {
            assertTrue(requireNotNull(worker.handle("worker.create", createPayload(), "create-1") { }).ok)
            assertTrue(
                requireNotNull(worker.handle("session.message", messagePayload(), "message-1") { }).ok,
            )
            withTimeout(10_000) { worker.awaitTurns("worker-a") }

            assertTrue(outbox.pending("node-1", "android-native").isEmpty())
        } finally {
            worker.close()
        }
    }

    /**
     * A session whose role profile does not ask for the report keeps no report tool, so the
     * model of that session can never report.
     */
    @Test
    fun aSessionWithoutTheReportInItsProfileNeverReports() = runBlocking {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        val worker = worker(ReportingModel("""{"state":"progress","summary":"half way"}"""))
        worker.attachReports(AndroidWorkerReportIntegration(outbox = outbox, nodeId = "node-1"))
        try {
            assertTrue(
                requireNotNull(
                    worker.handle(
                        "worker.create",
                        createPayload(profileTools = listOf("something_else")),
                        "create-1",
                    ) { },
                ).ok,
            )
            assertTrue(
                requireNotNull(worker.handle("session.message", messagePayload(), "message-1") { }).ok,
            )
            withTimeout(10_000) { worker.awaitTurns("worker-a") }

            assertTrue(outbox.pending("node-1", "android-native").isEmpty())
        } finally {
            worker.close()
        }
    }

    /** A role profile that forbids the report keeps the report tool away from the session. */
    @Test
    fun aSessionThatForbidsTheReportNeverReports() = runBlocking {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        val worker = worker(ReportingModel("""{"state":"progress","summary":"half way"}"""))
        worker.attachReports(AndroidWorkerReportIntegration(outbox = outbox, nodeId = "node-1"))
        try {
            assertTrue(
                requireNotNull(
                    worker.handle(
                        "worker.create",
                        createPayload(
                            profileTools = listOf("control_report"),
                            profileDeny = listOf("control_report"),
                        ),
                        "create-1",
                    ) { },
                ).ok,
            )
            assertTrue(
                requireNotNull(worker.handle("session.message", messagePayload(), "message-1") { }).ok,
            )
            withTimeout(10_000) { worker.awaitTurns("worker-a") }

            assertTrue(outbox.pending("node-1", "android-native").isEmpty())
        } finally {
            worker.close()
        }
    }

    /**
     * The node can revoke the reporting of a session locally. The revocation is read only: it
     * never touches the sessions and never touches the control plane.
     */
    @Test
    fun aSessionThatWasRevokedLocallyNeverReports() = runBlocking {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        val revoked = mutableSetOf<String>()
        val worker = worker(ReportingModel("""{"state":"progress","summary":"half way"}"""))
        worker.attachReports(
            AndroidWorkerReportIntegration(
                outbox = outbox,
                nodeId = "node-1",
                isAuthorized = { sessionId -> sessionId !in revoked },
            ),
        )
        try {
            assertTrue(requireNotNull(worker.handle("worker.create", createPayload(), "create-1") { }).ok)
            revoked += "worker-a"
            assertTrue(
                requireNotNull(worker.handle("session.message", messagePayload(), "message-1") { }).ok,
            )
            withTimeout(10_000) { worker.awaitTurns("worker-a") }

            assertTrue(outbox.pending("node-1", "android-native").isEmpty())
        } finally {
            worker.close()
        }
    }

    /**
     * A node without a durable place for the reports never tells a session that it reported,
     * because the report could not be kept.
     */
    @Test
    fun aWorkerWithoutAnOutboxNeverReports() = runBlocking {
        val worker = worker(ReportingModel("""{"state":"progress","summary":"half way"}"""))
        try {
            assertTrue(requireNotNull(worker.handle("worker.create", createPayload(), "create-1") { }).ok)
            assertTrue(
                requireNotNull(worker.handle("session.message", messagePayload(), "message-1") { }).ok,
            )
            withTimeout(10_000) { worker.awaitTurns("worker-a") }

            assertNull(worker.reportOutbox())
        } finally {
            worker.close()
        }
    }

    /** The worker of a check. */
    private fun worker(model: ModelClient) = AndroidWorkerRuntime { _, _ -> model }

    // The payload of a creation of a session, as the control plane sends it.
    private fun createPayload(
        sessionId: String = "worker-a",
        profileTools: List<String> = listOf("control_report"),
        profileDeny: List<String> = emptyList(),
    ): JsonObject {
        val profile = linkedMapOf<String, JsonElement>(
            "name" to JsonPrimitive("worker.v1"),
            "prompt" to JsonPrimitive("role instructions"),
            "tools" to JsonArray(profileTools.map { JsonPrimitive(it) }),
            "deny" to JsonArray(profileDeny.map { JsonPrimitive(it) }),
            "permission" to JsonPrimitive("workspace-write"),
            "model" to JsonPrimitive("local-model"),
        )
        return JsonObject(
            linkedMapOf(
                "protocolVersion" to JsonPrimitive(1),
                "nodeId" to JsonPrimitive("node-1"),
                "at" to JsonPrimitive("2026-01-01T00:00:00.000Z"),
                "type" to JsonPrimitive("worker.create"),
                "backendId" to JsonPrimitive("android-native"),
                "sessionId" to JsonPrimitive(sessionId),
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
                "sessionToken" to JsonPrimitive("opaque memory only"),
                "prompt" to JsonPrimitive("work brief"),
            ),
        )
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
    private class ReportingModel(private val arguments: String) : ModelClient {
        private var stage = 0

        /** What the model saw as the result of the tool. */
        var toolOutput: String = ""
            private set

        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val event = when (stage++) {
                0 -> ModelEvent.ToolCall(
                    "call-1",
                    "read_file",
                    """{"path":"/mcp/tools/${AndroidWorkerReportTool.QUALIFIED_NAME}/schema.json"}""",
                )
                1 -> ModelEvent.ToolCall("call-2", AndroidWorkerReportTool.QUALIFIED_NAME, arguments)
                else -> {
                    toolOutput = request.messages.lastOrNull { it.role == "tool" }?.content.orEmpty()
                    ModelEvent.ToolCall("call-3", "finish", """{"response":"done"}""")
                }
            }
            emit(event)
            emit(ModelEvent.Completed)
        }
    }

    /** A directory of the test that is removed when the test is done. */
    private fun temporaryDirectory(): File {
        val directory = File.createTempFile("report-tool", "")
        assertTrue(directory.delete())
        assertTrue(directory.mkdirs())
        directory.deleteOnExit()
        return directory
    }
}
