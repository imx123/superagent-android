package superagent.android.worker

import cc.noharry.agent.runtime.functionTools
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.local.LocalTaskController
import superagent.android.local.LocalTool

/**
 * The reading of the state of a worker session.
 *
 * A read is a plain read: it never starts a session, never resumes one and never stops one.
 * These checks drive the worker with the commands as the control plane sends them, so the
 * sessions really exist and the turns really run while they are read.
 */
class AndroidWorkerSessionInspectTest {

    private fun worker(model: ModelClient) = AndroidWorkerRuntime { _, _ -> model }

    @Test
    fun aSessionThatThisWorkerDoesNotOwnIsAbsent() {
        val worker = worker(AnsweringModel())
        try {
            val inspection = worker.inspectSession("worker-that-does-not-exist")

            assertFalse(inspection.found)
            // An absent session carries no state at all, so a reader never has to guess one.
            assertEquals("worker-that-does-not-exist", inspection.sessionId)
            assertEquals("", inspection.projectId)
            assertNull(inspection.assignmentId)
            assertNull(inspection.status)
            assertNull(inspection.turn)
            assertNull(inspection.backendSessionId)
            assertNull(inspection.ready)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aCreatedSessionIsFoundAndIdle() {
        val worker = worker(AnsweringModel())
        try {
            assertTrue(requireNotNull(worker.handle("worker.create", createPayload(), "create-1") { }).ok)

            val inspection = worker.inspectSession("worker-a")

            assertTrue(inspection.found)
            assertEquals("worker-a", inspection.sessionId)
            assertEquals("project", inspection.projectId)
            assertEquals("a", inspection.assignmentId)
            assertEquals(AndroidWorkerRuntime.STATUS_IDLE, inspection.status)
            // No turn ran yet, so there is no turn to report.
            assertNull(inspection.turn)
            // The thread of the session exists, so the backend names the session.
            assertNotNull(inspection.backendSessionId)
            assertTrue(inspection.ready == true)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aSessionThatRunsATurnIsRunningAndNamesItsTurn() {
        val hanging = HangingModel()
        val worker = worker(hanging)
        try {
            assertTrue(requireNotNull(worker.handle("worker.create", createPayload(), "create-1") { }).ok)
            assertTrue(
                requireNotNull(
                    worker.handle("session.message", messagePayload(), "message-1") { },
                ).ok,
            )
            // The turn really reached the model and really waits there.
            assertTrue(hanging.awaitRequest(10_000))

            val inspection = worker.inspectSession("worker-a")

            assertTrue(inspection.found)
            assertEquals(AndroidWorkerRuntime.STATUS_RUNNING, inspection.status)
            assertEquals(1L, requireNotNull(inspection.turn))
            assertNotNull(inspection.backendSessionId)
            assertTrue(inspection.ready == true)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aSessionIsOnlyStoppedWhenItsReceiptIsDurable() {
        val worker = worker(AnsweringModel())
        try {
            assertTrue(requireNotNull(worker.handle("worker.create", createPayload(), "create-1") { }).ok)

            // The stop is admitted, but its receipt is not written yet. The session is stopping
            // and not stopped, because the node may not claim a terminal state it cannot prove.
            val refused = worker.stopSession("worker-a", "stop-1") { false }
            assertFalse(refused.ok)
            assertEquals(AndroidWorkerRuntime.ERROR_STOP_NOT_SAVED, refused.errorCode)
            val stopping = worker.inspectSession("worker-a")
            assertTrue(stopping.found)
            assertEquals(AndroidWorkerRuntime.STATUS_STOPPING, stopping.status)
            assertFalse(stopping.ready == true)
            // The runtime of the session was released, so the thread of the session is gone.
            assertNull(stopping.backendSessionId)

            // The stop is repeated and its receipt is written this time.
            val acknowledged = worker.stopSession("worker-a", "stop-2") { true }
            assertTrue(acknowledged.ok)
            val stopped = worker.inspectSession("worker-a")
            assertTrue(stopped.found)
            assertEquals(AndroidWorkerRuntime.STATUS_STOPPED, stopped.status)
            assertFalse(stopped.ready == true)
            assertNull(stopped.backendSessionId)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aLocalTaskIsNeverInspected() {
        val provider = functionTools("inspection") {
            tool("marker", "Returns a synthetic marker.", readOnly = true) {
                """{"marker":"local-inspection-marker"}"""
            }
        }
        val controller = LocalTaskController(LocalTool("mcp__inspection__marker", provider))
        val worker = worker(AnsweringModel())
        try {
            val task = controller.createTask(AnsweringModel())

            val inspection = worker.inspectSession(task.sessionId.value)

            // A local task is not a session of the control plane, so the worker never owns it.
            assertFalse(inspection.found)
            assertEquals("", inspection.projectId)
            assertNull(inspection.assignmentId)
            assertNull(inspection.status)
            assertNull(inspection.turn)
            assertNull(inspection.backendSessionId)
            assertNull(inspection.ready)

            // The read did not touch the local task: its own authority still works.
            controller.grant(task.sessionId)
        } finally {
            worker.close()
            controller.close()
        }
    }

    // The payload of a creation of a session, as the control plane sends it.
    private fun createPayload(sessionId: String = "worker-a"): JsonObject {
        val profile = linkedMapOf<String, JsonElement>(
            "name" to JsonPrimitive("worker.v1"),
            "prompt" to JsonPrimitive("role instructions"),
            "tools" to JsonArray(emptyList()),
            "deny" to JsonArray(emptyList()),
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
    private fun messagePayload(
        sessionId: String = "worker-a",
        text: String = "user input",
    ): JsonObject = JsonObject(
        linkedMapOf(
            "protocolVersion" to JsonPrimitive(1),
            "nodeId" to JsonPrimitive("node-1"),
            "at" to JsonPrimitive("2026-01-01T00:00:01.000Z"),
            "type" to JsonPrimitive("session.message"),
            "sessionId" to JsonPrimitive(sessionId),
            "text" to JsonPrimitive(text),
        ),
    )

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
}
