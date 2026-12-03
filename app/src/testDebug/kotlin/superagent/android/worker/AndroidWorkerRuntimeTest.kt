package superagent.android.worker

import cc.noharry.agent.runtime.functionTools
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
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
 * The contract of the canonical worker of the Android node.
 *
 * The checks drive the worker with the commands as the control plane sends them, so the runtime
 * of the worker is really built and really runs a turn without a device and without a network.
 */
class AndroidWorkerRuntimeTest {

    private val events = Collections.synchronizedList(mutableListOf<AndroidWorkerEvent>())
    private val model = FixtureModel()
    private val otherModel = OtherFixtureModel()

    /**
     * The worker of a check.
     *
     * The resolver of the check knows two routes of this device. The route of the worker and the
     * route of the named provider of the same model are one route, so a control that names the
     * provider of the model of the session stays on the route of the session.
     */
    private fun worker(
        resolve: (String?, String?) -> ModelClient? = { provider, name ->
            when {
                name == "local-model" && (provider == null || provider == "local-provider") -> model
                name == "other-model" && provider == "other" -> otherModel
                else -> null
            }
        },
    ) = AndroidWorkerRuntime(resolve)

    @Test
    fun aCommandOutsideThisSliceIsNotHandled() {
        val worker = worker()
        try {
            val outcome = worker.handle("node.heartbeat", createPayload(), "key-1") { events += it }
            assertNull(outcome)
            assertTrue(events.isEmpty())
        } finally {
            worker.close()
        }
    }

    @Test
    fun theCreationOfASessionIsAcknowledgedAfterTheRuntimeExists() {
        val worker = worker()
        try {
            val outcome = worker.handle("worker.create", createPayload(), "create-1") { events += it }
            assertNotNull(outcome)
            assertTrue(outcome!!.ok)
            assertEquals(1, events.size)
            val created = events[0]
            // The control plane knows no custom kind for a created session, the creation is
            // observed as the state of the session.
            assertNull(created.kind)
            assertEquals("idle", created.status)
            assertEquals("worker-a", created.sessionId)
            assertEquals("a", created.assignmentId)
            assertEquals("project", created.projectId)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aMessageRunsTheRealRuntimeAndObservesTheTurn() = runBlocking {
        val worker = worker()
        try {
            assertTrue(worker.handle("worker.create", createPayload(), "create-1") { events += it }!!.ok)
            val queued = worker.handle(
                "session.message",
                messagePayload(inputIds = listOf("in-1")),
                "message-1",
            ) { events += it }
            assertNotNull(queued)
            assertTrue(queued!!.ok)
            withTimeout(10_000) { worker.awaitTurns("worker-a") }

            // The runtime really called the model with the text of the message and with the
            // instructions of the command.
            assertEquals(1, model.requests.size)
            val request = model.requests[0]
            assertTrue(request.messages.any { it.content.contains("user input") })
            assertTrue(request.system.orEmpty().contains("work brief"))

            val kinds = events.map { it.kind }
            assertEquals(listOf(null, "turn-start", "turn-end"), kinds)

            val start = events[1]
            assertEquals("running", start.status)
            assertEquals(1L, start.number("turn"))
            assertEquals(listOf("in-1"), start.strings("inputIds"))

            val end = events[2]
            assertEquals("idle", end.status)
            assertEquals(1L, end.number("turn"))
            assertEquals("completed", end.text("status"))
        } finally {
            worker.close()
        }
    }

    @Test
    fun aTurnThatFailsStillEndsWithATypedEnd() = runBlocking {
        val failing = FailingModel()
        val worker = worker { _, _ -> failing }
        try {
            assertTrue(worker.handle("worker.create", createPayload(), "create-1") { events += it }!!.ok)
            assertTrue(worker.handle("session.message", messagePayload(), "message-1") { events += it }!!.ok)
            withTimeout(10_000) { worker.awaitTurns("worker-a") }

            val kinds = events.map { it.kind }
            assertEquals(listOf(null, "turn-start", "turn-end"), kinds)
            val end = events[2]
            assertEquals("idle", end.status)
            assertEquals(1L, end.number("turn"))
            // The turn ends in every case, so the ledger of the control plane is always cleared.
            // The state of a turn that failed is one of the states of the wire.
            assertTrue(end.text("status") in setOf("error", "aborted", "blocked", "interrupted", "max-tokens"))
        } finally {
            worker.close()
        }
    }

    @Test
    fun theTurnNumberOfASessionGrowsWithEveryTurn() = runBlocking {
        val worker = worker()
        try {
            worker.handle("worker.create", createPayload(), "create-1") { events += it }
            worker.handle("session.message", messagePayload(text = "first"), "message-1") { events += it }
            withTimeout(10_000) { worker.awaitTurns("worker-a") }
            worker.handle("session.message", messagePayload(text = "second"), "message-2") { events += it }
            withTimeout(10_000) { worker.awaitTurns("worker-a") }

            val numbers = events.filter { it.kind == "turn-start" }.map { it.number("turn") }
            assertEquals(listOf(1L, 2L), numbers)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aRepeatedPromptKeyNeverRunsTwice() = runBlocking {
        val worker = worker()
        try {
            worker.handle("worker.create", createPayload(), "create-1") { events += it }
            val first = worker.handle("session.message", messagePayload(), "message-1") { events += it }
            withTimeout(10_000) { worker.awaitTurns("worker-a") }
            val second = worker.handle("session.message", messagePayload(), "message-1") { events += it }
            withTimeout(10_000) { worker.awaitTurns("worker-a") }

            assertTrue(first!!.ok)
            assertTrue(second!!.ok)
            assertEquals(1, model.requests.size)
            assertEquals(1, events.count { it.kind == "turn-start" })
        } finally {
            worker.close()
        }
    }

    @Test
    fun aKeyThatCarriesAnotherCommandIsRefused() = runBlocking {
        val worker = worker()
        try {
            worker.handle("worker.create", createPayload(), "create-1") { events += it }
            val first = worker.handle("session.message", messagePayload(), "message-1") { events += it }
            val second = worker.handle("session.message", messagePayload(text = "another text"), "message-1") {
                events += it
            }
            assertTrue(first!!.ok)
            assertFalse(second!!.ok)
            assertEquals("idempotency-conflict", second.errorCode)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aSessionIdentityIsNeverBoundTwice() {
        val worker = worker()
        try {
            assertTrue(worker.handle("worker.create", createPayload(), "create-1") { events += it }!!.ok)
            val other = worker.handle(
                "worker.create",
                createPayload(assignmentId = "a-2"),
                "create-2",
            ) { events += it }
            assertFalse(other!!.ok)
            assertEquals("identity-conflict", other.errorCode)
            assertEquals(1, events.size)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aGenerationThatDoesNotMatchTheBindingIsRefused() {
        val worker = worker()
        try {
            worker.handle("worker.create", createPayload(), "create-1") { events += it }
            val outcome = worker.handle(
                "worker.create",
                createPayload(assignmentEpoch = JsonPrimitive(99)),
                "create-2",
            ) { events += it }
            assertFalse(outcome!!.ok)
            assertEquals("generation-mismatch", outcome.errorCode)
            assertTrue(model.requests.isEmpty())
        } finally {
            worker.close()
        }
    }

    @Test
    fun aGenerationThatIsNotAnIntegerIsRefused() {
        val worker = worker()
        try {
            val outcome = worker.handle(
                "worker.create",
                createPayload(assignmentEpoch = JsonPrimitive("0")),
                "create-1",
            ) { events += it }
            assertFalse(outcome!!.ok)
            assertEquals("invalid-payload", outcome.errorCode)
            assertTrue(model.requests.isEmpty())
        } finally {
            worker.close()
        }
    }

    @Test
    fun aModelThatIsNotConfiguredOnThisDeviceIsRefused() {
        val worker = worker { _, _ -> null }
        try {
            val outcome = worker.handle("worker.create", createPayload(), "create-1") { events += it }
            assertFalse(outcome!!.ok)
            assertEquals("model-unavailable", outcome.errorCode)
            // The refusal never carries the route of the model.
            assertFalse(outcome.errorMessage!!.contains("http"))
            assertTrue(events.isEmpty())
        } finally {
            worker.close()
        }
    }

    @Test
    fun aBackendThatIsNotThisOneIsRefused() {
        val worker = worker()
        try {
            val outcome = worker.handle(
                "worker.create",
                createPayload(backendId = "android-remote"),
                "create-1",
            ) { events += it }
            assertFalse(outcome!!.ok)
            assertEquals("backend-mismatch", outcome.errorCode)
            assertTrue(events.isEmpty())
        } finally {
            worker.close()
        }
    }

    @Test
    fun aModelChangeInTheMiddleOfASessionIsRefused() = runBlocking {
        val worker = worker()
        try {
            worker.handle("worker.create", createPayload(), "create-1") { events += it }
            val outcome = worker.handle(
                "session.message",
                messagePayload(routerModel = mapOf("provider" to "other", "model" to "other-model")),
                "message-1",
            ) { events += it }
            assertFalse(outcome!!.ok)
            assertEquals("model-change-refused", outcome.errorCode)
            assertTrue(model.requests.isEmpty())
        } finally {
            worker.close()
        }
    }

    @Test
    fun aRouteOfTheModelOfTheSessionIsNotRefused() = runBlocking {
        val worker = worker()
        try {
            worker.handle("worker.create", createPayload(), "create-1") { events += it }
            val outcome = worker.handle(
                "session.message",
                messagePayload(routerModel = mapOf("provider" to "local-provider", "model" to "local-model")),
                "message-1",
            ) { events += it }
            assertTrue(outcome!!.ok)
            withTimeout(10_000) { worker.awaitTurns("worker-a") }
            assertEquals(1, model.requests.size)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aWrongProviderWithTheModelOfTheSessionIsRefused() = runBlocking {
        val worker = worker()
        try {
            worker.handle("worker.create", createPayload(), "create-1") { events += it }
            val outcome = worker.handle(
                "session.message",
                messagePayload(routerModel = mapOf("provider" to "wrong-provider", "model" to "local-model")),
                "message-1",
            ) { events += it }
            assertFalse(outcome!!.ok)
            assertEquals("model-unavailable", outcome.errorCode)
            // The turn never ran, so the model of the device never saw a request.
            assertTrue(model.requests.isEmpty())
        } finally {
            worker.close()
        }
    }

    @Test
    fun aMessageOfAnUnknownSessionIsRefused() {
        val worker = worker()
        try {
            val outcome = worker.handle("session.message", messagePayload(), "message-1") { events += it }
            assertFalse(outcome!!.ok)
            assertEquals("unknown-session", outcome.errorCode)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aMalformedCommandIsRefused() {
        val worker = worker()
        try {
            val outcome = worker.handle("worker.create", JsonObject(emptyMap()), "create-1") { events += it }
            assertFalse(outcome!!.ok)
            assertEquals("invalid-payload", outcome.errorCode)
            assertTrue(model.requests.isEmpty())
        } finally {
            worker.close()
        }
    }

    @Test
    fun aRotatedSessionTokenIsTheSameCommand() {
        val worker = worker()
        try {
            val first = worker.handle(
                "worker.create",
                createPayload(sessionToken = "opaque memory only"),
                "create-1",
            ) { events += it }
            val second = worker.handle(
                "worker.create",
                createPayload(sessionToken = "a rotated opaque token"),
                "create-1",
            ) { events += it }
            assertTrue(first!!.ok)
            assertTrue(second!!.ok)
            // The session was built once, a retransmission never builds a second runtime.
            assertEquals(1, events.size)
        } finally {
            worker.close()
        }
    }

    @Test
    fun anEmptyProjectIdIsAccepted() {
        val worker = worker()
        try {
            val outcome = worker.handle(
                "worker.create",
                createPayload(projectId = ""),
                "create-1",
            ) { events += it }
            assertTrue(outcome!!.ok)
            assertEquals("", events[0].projectId)
        } finally {
            worker.close()
        }
    }

    @Test
    fun closingTheWorkerNeverTouchesALocalTask() = runBlocking {
        val tool = LocalTool(
            qualifiedName = "mcp__isolation__marker",
            provider = functionTools("isolation") {
                tool("marker", "Returns a synthetic marker.", readOnly = true) { """{"marker":"local"}""" }
            },
        )
        val controller = LocalTaskController(tool)
        val worker = worker()
        try {
            val task = controller.createTask(FixtureModel())
            worker.handle("worker.create", createPayload(), "create-1") { events += it }
            worker.close()

            // The local task still runs, the worker never owned it.
            val result = controller.run(task.sessionId, "still alive")
            assertNotNull(result)
        } finally {
            controller.close()
        }
    }

    @Test
    fun aStopCancelsTheTurnThatIsInFlight() {
        val hanging = HangingModel()
        val worker = worker { _, _ -> hanging }
        try {
            assertTrue(worker.handle("worker.create", createPayload(), "create-1") { events += it }!!.ok)
            assertTrue(
                worker.handle("session.message", messagePayload(), "message-1") { events += it }!!.ok,
            )
            // The turn really reached the model and really waits there.
            assertTrue(hanging.awaitRequest(10_000))

            val outcome = worker.stopSession("worker-a", "stop-1") { true }
            assertTrue(outcome.ok)

            // The turn was cancelled for real, the model of the device saw the cancellation and
            // the runtime of the session was released.
            assertTrue(hanging.awaitCancellation(10_000))
        } finally {
            worker.close()
        }
    }

    @Test
    fun aStopCarriesTheBindingOfTheSessionItStops() {
        val worker = worker()
        try {
            worker.handle(
                "worker.create",
                createPayload(
                    sessionId = "worker-a",
                    projectId = "project",
                    assignmentId = "a",
                    ticketId = "t",
                    assignmentEpoch = JsonPrimitive(7),
                    sessionLifecycleEpoch = JsonPrimitive(9),
                ),
                "create-1",
            ) { events += it }

            val written = mutableListOf<AndroidWorkerStopped>()
            val outcome = worker.stopSession("worker-a", "stop-1") { stopped ->
                written += stopped
                true
            }

            assertTrue(outcome.ok)
            assertEquals(1, written.size)
            val stopped = written[0]
            // The binding is the binding of the session of this worker, never a binding of a
            // request.
            assertEquals("worker-a", stopped.sessionId)
            assertEquals("project", stopped.projectId)
            assertEquals("a", stopped.assignmentId)
            assertEquals("t", stopped.ticketId)
            assertEquals(7L, stopped.assignmentEpoch)
            assertEquals(9L, stopped.sessionLifecycleEpoch)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aStopOfAnUnknownSessionIsRefused() {
        val worker = worker()
        try {
            val outcome = worker.stopSession("worker-that-does-not-exist", "stop-1") { true }
            assertFalse(outcome.ok)
            assertEquals("unknown-session", outcome.errorCode)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aStopThatIsNotSavedIsRefusedAndCanBeRepeated() {
        val worker = worker()
        try {
            worker.handle("worker.create", createPayload(), "create-1") { events += it }

            val attempts = mutableListOf<AndroidWorkerStopped>()
            // The first attempt writes nothing, so the stop is not confirmed.
            val refused = worker.stopSession("worker-a", "stop-1") { stopped ->
                attempts += stopped
                false
            }
            assertFalse(refused.ok)
            assertEquals("stop-not-saved", refused.errorCode)
            assertEquals(1, attempts.size)

            // The second attempt writes the record, so the stop is confirmed. The binding of the
            // retry is the binding of the first attempt, and the session is not built again.
            val confirmed = worker.stopSession("worker-a", "stop-2") { stopped ->
                attempts += stopped
                true
            }
            assertTrue(confirmed.ok)
            assertEquals(2, attempts.size)
            assertEquals(attempts[0], attempts[1])

            // The retry never created a session again, so the model of the device never saw a
            // second request and the events of the session never grew.
            assertTrue(model.requests.isEmpty())
            assertEquals(1, events.size)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aStopThatThrowsIsRefusedAndCanBeRepeated() {
        val worker = worker()
        try {
            worker.handle("worker.create", createPayload(), "create-1") { events += it }

            val refused = worker.stopSession("worker-a", "stop-1") { throw IllegalStateException("no storage") }
            assertFalse(refused.ok)
            assertEquals("stop-not-saved", refused.errorCode)

            val confirmed = worker.stopSession("worker-a", "stop-2") { true }
            assertTrue(confirmed.ok)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aRepeatedStopNeverRunsTheSideEffectAgain() {
        val worker = worker()
        try {
            worker.handle("worker.create", createPayload(), "create-1") { events += it }

            val written = mutableListOf<AndroidWorkerStopped>()
            val first = worker.stopSession("worker-a", "stop-1") { stopped ->
                written += stopped
                true
            }
            assertTrue(first.ok)

            // The same key arrives again, and so does another key. The stop is already durable,
            // so neither of them writes the record again.
            val repeated = worker.stopSession("worker-a", "stop-1") { stopped ->
                written += stopped
                true
            }
            val other = worker.stopSession("worker-a", "stop-2") { stopped ->
                written += stopped
                true
            }
            assertTrue(repeated.ok)
            assertTrue(other.ok)
            assertEquals(1, written.size)
        } finally {
            worker.close()
        }
    }

    @Test
    fun aStoppedSessionTakesNoMessageAndIsNeverCreatedAgain() {
        val worker = worker()
        try {
            worker.handle("worker.create", createPayload(), "create-1") { events += it }
            assertTrue(worker.stopSession("worker-a", "stop-1") { true }.ok)

            val message = worker.handle("session.message", messagePayload(), "message-1") { events += it }
            assertFalse(message!!.ok)
            assertEquals("session-stopped", message.errorCode)

            // A creation never brings a stopped session back to life.
            val created = worker.handle("worker.create", createPayload(), "create-2") { events += it }
            assertFalse(created!!.ok)
            assertEquals("session-stopped", created.errorCode)

            // The model of the device never saw a request.
            assertTrue(model.requests.isEmpty())
        } finally {
            worker.close()
        }
    }

    @Test
    fun aStopOfOneSessionLeavesTheOtherSessionAndTheLocalTaskAlone() = runBlocking {
        val tool = LocalTool(
            qualifiedName = "mcp__isolation__marker",
            provider = functionTools("isolation") {
                tool("marker", "Returns a synthetic marker.", readOnly = true) { """{"marker":"local"}""" }
            },
        )
        val controller = LocalTaskController(tool)
        val worker = worker()
        try {
            val task = controller.createTask(FixtureModel())
            assertTrue(
                worker.handle("worker.create", createPayload(sessionId = "worker-a"), "create-a") { events += it }!!.ok,
            )
            assertTrue(
                worker.handle("worker.create", createPayload(sessionId = "worker-b"), "create-b") { events += it }!!.ok,
            )

            assertTrue(worker.stopSession("worker-a", "stop-1") { true }.ok)

            // The other session of the same worker still runs its turn.
            assertTrue(
                worker.handle("session.message", messagePayload(sessionId = "worker-b"), "message-b") { events += it }!!.ok,
            )
            withTimeout(10_000) { worker.awaitTurns("worker-b") }
            assertEquals(1, model.requests.size)

            // The local task still runs, the worker never owned it.
            val result = controller.run(task.sessionId, "still alive")
            assertNotNull(result)
        } finally {
            controller.close()
            worker.close()
        }
    }

    @Test
    fun aCloseAtTheSameTimeAsAStopIsSafe() {
        val hanging = HangingModel()
        val worker = worker { _, _ -> hanging }
        try {
            worker.handle("worker.create", createPayload(), "create-1") { events += it }
            worker.handle("session.message", messagePayload(), "message-1") { events += it }
            assertTrue(hanging.awaitRequest(10_000))

            // The close of the worker and the stop of the session run at the same time. Neither
            // of them may crash, and the stop either confirms or refuses honestly.
            val closer = Thread { worker.close() }
            val stopper = Thread { worker.stopSession("worker-a", "stop-1") { true } }
            closer.start()
            stopper.start()
            closer.join(20_000)
            stopper.join(20_000)

            assertFalse(closer.isAlive)
            assertFalse(stopper.isAlive)
        } finally {
            worker.close()
        }
    }

    // The payload of a creation of a session, as the control plane sends it.
    private fun createPayload(
        backendId: String? = "android-native",
        sessionId: String = "worker-a",
        projectId: String = "project",
        assignmentId: String = "a",
        ticketId: String = "t",
        workspace: String = "opaque-control-plane-path",
        logicalWorkspaceKey: String? = "standalone/t",
        assignmentEpoch: JsonElement = JsonPrimitive(0),
        sessionLifecycleEpoch: JsonElement = JsonPrimitive(0),
        toolTokenVersion: JsonElement = JsonPrimitive(0),
        profileName: String = "worker.v1",
        profilePrompt: String = "role instructions",
        profileTools: List<String> = listOf("report"),
        profileDeny: List<String> = emptyList(),
        profileModel: String? = "local-model",
        permission: String = "workspace-write",
        prompt: String = "work brief",
        sessionToken: String = "opaque memory only",
    ): JsonObject {
        val profile = linkedMapOf<String, JsonElement>(
            "name" to JsonPrimitive(profileName),
            "prompt" to JsonPrimitive(profilePrompt),
            "tools" to JsonArray(profileTools.map { JsonPrimitive(it) }),
            "deny" to JsonArray(profileDeny.map { JsonPrimitive(it) }),
            "permission" to JsonPrimitive(permission),
        )
        if (profileModel != null) profile["model"] = JsonPrimitive(profileModel)

        val fields = linkedMapOf<String, JsonElement>(
            "protocolVersion" to JsonPrimitive(1),
            "nodeId" to JsonPrimitive("node-1"),
            "at" to JsonPrimitive("2026-01-01T00:00:00.000Z"),
            "type" to JsonPrimitive("worker.create"),
            "sessionId" to JsonPrimitive(sessionId),
            "projectId" to JsonPrimitive(projectId),
            "assignmentId" to JsonPrimitive(assignmentId),
            "ticketId" to JsonPrimitive(ticketId),
            "workspace" to JsonPrimitive(workspace),
            "generations" to JsonObject(
                linkedMapOf(
                    "assignmentEpoch" to assignmentEpoch,
                    "sessionLifecycleEpoch" to sessionLifecycleEpoch,
                    "toolTokenVersion" to toolTokenVersion,
                ),
            ),
            "profile" to JsonObject(profile),
            "sessionToken" to JsonPrimitive(sessionToken),
            "prompt" to JsonPrimitive(prompt),
        )
        if (backendId != null) fields["backendId"] = JsonPrimitive(backendId)
        if (logicalWorkspaceKey != null) fields["logicalWorkspaceKey"] = JsonPrimitive(logicalWorkspaceKey)
        return JsonObject(fields)
    }

    // The payload of a message of a session, as the control plane sends it.
    private fun messagePayload(
        sessionId: String = "worker-a",
        text: String = "user input",
        inputIds: List<String>? = null,
        routerModel: Map<String, String>? = null,
        sessionToken: String? = null,
    ): JsonObject {
        val fields = linkedMapOf<String, JsonElement>(
            "protocolVersion" to JsonPrimitive(1),
            "nodeId" to JsonPrimitive("node-1"),
            "at" to JsonPrimitive("2026-01-01T00:00:00.000Z"),
            "type" to JsonPrimitive("session.message"),
            "sessionId" to JsonPrimitive(sessionId),
            "text" to JsonPrimitive(text),
        )
        if (inputIds != null) fields["inputIds"] = JsonArray(inputIds.map { JsonPrimitive(it) })
        if (routerModel != null) {
            fields["routerModel"] = JsonObject(
                linkedMapOf(
                    "provider" to JsonPrimitive(routerModel.getValue("provider")),
                    "model" to JsonPrimitive(routerModel.getValue("model")),
                ),
            )
        }
        if (sessionToken != null) fields["sessionToken"] = JsonPrimitive(sessionToken)
        return JsonObject(fields)
    }

    /** The number of a body of an observation. */
    private fun AndroidWorkerEvent.number(name: String): Long {
        val value = requireNotNull(data)[name] as? JsonPrimitive
        return requireNotNull(value).content.toLong()
    }

    /** The texts of a body of an observation. */
    private fun AndroidWorkerEvent.strings(name: String): List<String> {
        val value = requireNotNull(data)[name] as? JsonArray
        return requireNotNull(value).map { item ->
            val primitive = item as? JsonPrimitive
            requireNotNull(primitive).content
        }
    }

    /** The text of a body of an observation. */
    private fun AndroidWorkerEvent.text(name: String): String {
        val value = requireNotNull(data)[name] as? JsonPrimitive
        return requireNotNull(value).content
    }

    /**
     * A model that answers with the end of a turn.
     *
     * The model records the requests it received, so a check can see that the runtime really
     * asked the model of the device.
     */
    private class FixtureModel : ModelClient {
        val requests: MutableList<ModelRequest> = Collections.synchronizedList(mutableListOf())

        override fun complete(request: ModelRequest): kotlinx.coroutines.flow.Flow<ModelEvent> =
            kotlinx.coroutines.flow.flow {
                requests += request
                emit(ModelEvent.ToolCall("call-1", "finish", """{"response":"done"}"""))
                emit(ModelEvent.Completed)
            }
    }

    /** A model of another route of this device. */
    private class OtherFixtureModel : ModelClient {
        override fun complete(request: ModelRequest): kotlinx.coroutines.flow.Flow<ModelEvent> =
            kotlinx.coroutines.flow.flow {
                emit(ModelEvent.Completed)
            }
    }

    /** A model that fails, so a turn ends with an error. */
    private class FailingModel : ModelClient {
        override fun complete(request: ModelRequest): kotlinx.coroutines.flow.Flow<ModelEvent> =
            kotlinx.coroutines.flow.flow {
                throw IllegalStateException("the model of the device failed")
            }
    }

    /**
     * A model that waits for ever, so a turn of a session really stays in flight.
     *
     * The model reports when it was asked and when it was cancelled, so a check can see that a
     * stop really cancelled a turn that was running, and not only that the stop was answered.
     */
    private class HangingModel : ModelClient {
        private val asked = CountDownLatch(1)
        private val cancelled = CountDownLatch(1)

        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            asked.countDown()
            try {
                // The model waits for ever, so the turn stays in flight until it is cancelled.
                awaitCancellation()
            } finally {
                // The flow is cancelled, so the request of the model really ended.
                cancelled.countDown()
            }
        }

        /** True when the model was asked within the bound. */
        fun awaitRequest(timeoutMs: Long): Boolean = asked.await(timeoutMs, TimeUnit.MILLISECONDS)

        /** True when the request of the model really ended within the bound. */
        fun awaitCancellation(timeoutMs: Long): Boolean =
            cancelled.await(timeoutMs, TimeUnit.MILLISECONDS)
    }
}
