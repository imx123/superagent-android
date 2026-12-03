package superagent.android.node

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The contract of the node with the control plane.
 *
 * These checks drive the command processor and the run state directly, so the contract is
 * verified without a control plane.
 */
class NodeCommandProcessorTest {
    private val config = NodeConnectionConfig(
        endpoint = "https://node.example.test",
        nodeId = "node-android-1",
        credential = "a-long-lived-secret",
    )

    private fun envelope(
        commandId: String,
        type: String,
        idempotencyKey: String? = null,
        nodeId: String? = null,
    ) = NodeCommandEnvelope(
        commandId = commandId,
        type = type,
        idempotencyKey = idempotencyKey,
        nodeId = nodeId,
        registrationId = null,
    )

    private fun processor(state: NodeRunState = NodeRunState()) =
        NodeCommandProcessor(config, state)

    /**
     * A work command, as the control plane sends it.
     *
     * The body is the whole json of the command, because the worker runtime reads every field of
     * it. The common fields of the wire live at the top of the body.
     */
    private fun workEnvelope(
        commandId: String,
        type: String = NodeCommandDecoder.TYPE_WORKER_CREATE,
        nodeId: String = config.nodeId,
        idempotencyKey: String? = "logical-work",
    ) = NodeCommandEnvelope(
        commandId = commandId,
        type = type,
        idempotencyKey = idempotencyKey,
        nodeId = nodeId,
        registrationId = null,
        payload = JsonObject(
            mapOf(
                "nodeId" to JsonPrimitive(nodeId),
                "idempotencyKey" to JsonPrimitive(idempotencyKey ?: ""),
                "backendId" to JsonPrimitive("android-native"),
                "sessionId" to JsonPrimitive("worker-a"),
                "assignmentId" to JsonPrimitive("a"),
                "ticketId" to JsonPrimitive("t"),
                "workspace" to JsonPrimitive("opaque-path"),
                "generations" to JsonObject(
                    mapOf(
                        "assignmentEpoch" to JsonPrimitive(0),
                        "sessionLifecycleEpoch" to JsonPrimitive(0),
                        "toolTokenVersion" to JsonPrimitive(0),
                    ),
                ),
                "profile" to JsonObject(
                    mapOf(
                        "name" to JsonPrimitive("worker.v1"),
                        "permission" to JsonPrimitive("workspace-write"),
                        "tools" to JsonArray(emptyList()),
                        "deny" to JsonArray(emptyList()),
                    ),
                ),
                "sessionToken" to JsonPrimitive("opaque memory only"),
                "prompt" to JsonPrimitive("work brief"),
            ),
        ),
    )

    @Test
    fun aWorkCommandOfARegisteredNodeIsDispatched() {
        val state = NodeRunState()
        val client = processor(state)
        client.handle(envelope("command-0", NodeCommandDecoder.TYPE_REGISTER), lease = "lease-1")

        val decision = client.decideWork(workEnvelope("command-1"))

        assertTrue(decision is NodeWorkDecision.Dispatch)
        val plan = (decision as NodeWorkDecision.Dispatch).plan
        assertEquals(NodeCommandDecoder.TYPE_WORKER_CREATE, plan.type)
        assertEquals("logical-work", plan.idempotencyKey)
        // The body of the plan can carry a session token, so it is never printed.
        assertFalse(plan.toString().contains("opaque memory only"))
    }

    @Test
    fun aWorkCommandBeforeTheRegistrationIsRefused() {
        val decision = processor().decideWork(workEnvelope("command-1"))

        assertTrue(decision is NodeWorkDecision.Refuse)
        val outcome = (decision as NodeWorkDecision.Refuse).outcome
        assertFalse(outcome.ok)
        assertEquals(NodeObservations.ERROR_NOT_REGISTERED, outcome.errorCode)
    }

    @Test
    fun aWorkCommandOfAnotherNodeIsRefused() {
        val state = NodeRunState()
        val client = processor(state)
        client.handle(envelope("command-0", NodeCommandDecoder.TYPE_REGISTER), lease = "lease-1")

        val decision = client.decideWork(workEnvelope("command-1", nodeId = "another-node"))

        assertTrue(decision is NodeWorkDecision.Refuse)
        val outcome = (decision as NodeWorkDecision.Refuse).outcome
        assertFalse(outcome.ok)
        assertEquals(NodeObservations.ERROR_IDENTITY_MISMATCH, outcome.errorCode)
    }

    @Test
    fun aWorkCommandWithoutAnIdempotencyKeyIsRefused() {
        val state = NodeRunState()
        val client = processor(state)
        client.handle(envelope("command-0", NodeCommandDecoder.TYPE_REGISTER), lease = "lease-1")

        val decision = client.decideWork(workEnvelope("command-1", idempotencyKey = null))

        assertTrue(decision is NodeWorkDecision.Refuse)
        val outcome = (decision as NodeWorkDecision.Refuse).outcome
        assertFalse(outcome.ok)
        assertEquals(NodeObservations.ERROR_INVALID_WORK_COMMAND, outcome.errorCode)
    }

    @Test
    fun aStopOfASessionIsDispatched() {
        val state = NodeRunState()
        val client = processor(state)
        client.handle(envelope("command-0", NodeCommandDecoder.TYPE_REGISTER), lease = "lease-1")

        val decision = client.decideWork(
            workEnvelope("command-1", type = NodeCommandDecoder.TYPE_SESSION_CANCEL),
        )

        assertTrue(decision is NodeWorkDecision.Dispatch)
        val plan = (decision as NodeWorkDecision.Dispatch).plan
        assertEquals(NodeCommandDecoder.TYPE_SESSION_CANCEL, plan.type)
        assertEquals("worker-a", NodeWorkerWire.cancelSessionIdOf(plan.payload))
    }

    @Test
    fun aStopWithoutASessionIsRefused() {
        val state = NodeRunState()
        val client = processor(state)
        client.handle(envelope("command-0", NodeCommandDecoder.TYPE_REGISTER), lease = "lease-1")

        val payload = JsonObject(
            mapOf(
                "nodeId" to JsonPrimitive(config.nodeId),
                "idempotencyKey" to JsonPrimitive("logical-stop"),
            ),
        )
        val decision = client.decideWork(
            NodeCommandEnvelope(
                commandId = "command-1",
                type = NodeCommandDecoder.TYPE_SESSION_CANCEL,
                idempotencyKey = "logical-stop",
                nodeId = config.nodeId,
                registrationId = null,
                payload = payload,
            ),
        )

        assertTrue(decision is NodeWorkDecision.Refuse)
        val outcome = (decision as NodeWorkDecision.Refuse).outcome
        assertFalse(outcome.ok)
        assertEquals(NodeObservations.ERROR_INVALID_WORK_COMMAND, outcome.errorCode)
    }

    @Test
    fun aStopBeforeTheRegistrationIsRefused() {
        val decision = processor().decideWork(
            workEnvelope("command-1", type = NodeCommandDecoder.TYPE_SESSION_CANCEL),
        )

        assertTrue(decision is NodeWorkDecision.Refuse)
        val outcome = (decision as NodeWorkDecision.Refuse).outcome
        assertFalse(outcome.ok)
        assertEquals(NodeObservations.ERROR_NOT_REGISTERED, outcome.errorCode)
    }

    @Test
    fun anArchiveOfASessionIsDispatched() {
        val state = NodeRunState()
        val client = processor(state)
        client.handle(envelope("command-0", NodeCommandDecoder.TYPE_REGISTER), lease = "lease-1")

        val decision = client.decideWork(
            workEnvelope("command-1", type = NodeCommandDecoder.TYPE_SESSION_ARCHIVE),
        )

        assertTrue(decision is NodeWorkDecision.Dispatch)
        val plan = (decision as NodeWorkDecision.Dispatch).plan
        assertEquals(NodeCommandDecoder.TYPE_SESSION_ARCHIVE, plan.type)
        assertEquals("worker-a", NodeWorkerWire.sessionIdOf(plan.payload))
    }

    @Test
    fun anArchiveWithoutASessionIsRefused() {
        val state = NodeRunState()
        val client = processor(state)
        client.handle(envelope("command-0", NodeCommandDecoder.TYPE_REGISTER), lease = "lease-1")

        val payload = JsonObject(
            mapOf(
                "nodeId" to JsonPrimitive(config.nodeId),
                "idempotencyKey" to JsonPrimitive("logical-archive"),
            ),
        )
        val decision = client.decideWork(
            NodeCommandEnvelope(
                commandId = "command-1",
                type = NodeCommandDecoder.TYPE_SESSION_ARCHIVE,
                idempotencyKey = "logical-archive",
                nodeId = config.nodeId,
                registrationId = null,
                payload = payload,
            ),
        )

        assertTrue(decision is NodeWorkDecision.Refuse)
        val outcome = (decision as NodeWorkDecision.Refuse).outcome
        assertFalse(outcome.ok)
        assertEquals(NodeObservations.ERROR_INVALID_WORK_COMMAND, outcome.errorCode)
    }

    @Test
    fun aPermissionOfASessionIsDispatched() {
        val state = NodeRunState()
        val client = processor(state)
        client.handle(envelope("command-0", NodeCommandDecoder.TYPE_REGISTER), lease = "lease-1")

        val decision = client.decideWork(permissionEnvelope("command-1", "read-only"))

        assertTrue(decision is NodeWorkDecision.Dispatch)
        val plan = (decision as NodeWorkDecision.Dispatch).plan
        assertEquals(NodeCommandDecoder.TYPE_PERMISSION_SET, plan.type)
        assertEquals("read-only", NodeWorkerWire.permissionOf(plan.payload))
    }

    @Test
    fun aPermissionWithoutASessionIsRefused() {
        val state = NodeRunState()
        val client = processor(state)
        client.handle(envelope("command-0", NodeCommandDecoder.TYPE_REGISTER), lease = "lease-1")

        val decision = client.decideWork(
            NodeCommandEnvelope(
                commandId = "command-1",
                type = NodeCommandDecoder.TYPE_PERMISSION_SET,
                idempotencyKey = "logical-permission",
                nodeId = config.nodeId,
                registrationId = null,
                payload = JsonObject(
                    mapOf(
                        "nodeId" to JsonPrimitive(config.nodeId),
                        "idempotencyKey" to JsonPrimitive("logical-permission"),
                        "permission" to JsonPrimitive("read-only"),
                    ),
                ),
            ),
        )

        assertTrue(decision is NodeWorkDecision.Refuse)
        val outcome = (decision as NodeWorkDecision.Refuse).outcome
        assertFalse(outcome.ok)
        assertEquals(NodeObservations.ERROR_INVALID_WORK_COMMAND, outcome.errorCode)
    }

    @Test
    fun aPermissionWithAModeTheProtocolDoesNotKnowIsRefused() {
        val state = NodeRunState()
        val client = processor(state)
        client.handle(envelope("command-0", NodeCommandDecoder.TYPE_REGISTER), lease = "lease-1")

        val decision = client.decideWork(permissionEnvelope("command-1", "full-access"))

        assertTrue(decision is NodeWorkDecision.Refuse)
        val outcome = (decision as NodeWorkDecision.Refuse).outcome
        assertFalse(outcome.ok)
        assertEquals(NodeObservations.ERROR_PERMISSION_REFUSED, outcome.errorCode)
    }

    @Test
    fun aPermissionBeforeTheRegistrationIsRefused() {
        val decision = processor().decideWork(permissionEnvelope("command-1", "read-only"))

        assertTrue(decision is NodeWorkDecision.Refuse)
        val outcome = (decision as NodeWorkDecision.Refuse).outcome
        assertFalse(outcome.ok)
        assertEquals(NodeObservations.ERROR_NOT_REGISTERED, outcome.errorCode)
    }

    /**
     * A permission of a session, as the control plane sends it.
     */
    private fun permissionEnvelope(commandId: String, permission: String) = NodeCommandEnvelope(
        commandId = commandId,
        type = NodeCommandDecoder.TYPE_PERMISSION_SET,
        idempotencyKey = "logical-permission",
        nodeId = config.nodeId,
        registrationId = null,
        payload = JsonObject(
            mapOf(
                "nodeId" to JsonPrimitive(config.nodeId),
                "idempotencyKey" to JsonPrimitive("logical-permission"),
                "sessionId" to JsonPrimitive("worker-a"),
                "permission" to JsonPrimitive(permission),
            ),
        ),
    )

    @Test
    fun registrationIsAcknowledgedAndReportsTheStatusOfTheNode() {
        val state = NodeRunState()
        val actions = processor(state).handle(
            envelope("command-1", NodeCommandDecoder.TYPE_REGISTER, nodeId = config.nodeId),
            lease = "lease-1",
        )

        assertTrue(actions.ack.contains("\"kind\":\"ack\""))
        assertTrue(actions.ack.contains("\"commandId\":\"command-1\""))
        assertTrue(actions.ack.contains("\"ok\":true"))
        assertTrue(state.registered())

        val status = requireNotNull(actions.status)
        assertTrue(status.contains("\"type\":\"node.status\""))
        assertTrue(status.contains("\"backend\":\"android\""))
        assertTrue(status.contains("\"backendId\":\"android-native\""))
        // The node advertises the two work commands it really answers.
        assertTrue(
            status.contains(
                "\"capabilities\":[\"worker.create\",\"session.message\",\"session.cancel\"]",
            ),
        )
        assertTrue(status.contains("\"online\":true"))
        assertTrue(status.contains("\"seq\":1"))
    }

    @Test
    fun theStatusNamesTheCommandsTheNodeReallyAnswers() {
        val plain = statusOf(workerAvailable = false, receiptStoreAvailable = false)
        assertTrue(plain.contains("\"session.cancel\""))
        assertFalse(plain.contains("\"session.archive\""))
        assertFalse(plain.contains("\"permission.set\""))

        val withWorker = statusOf(workerAvailable = true, receiptStoreAvailable = false)
        // The worker of the node is really there, so the node names the commands of the worker.
        assertTrue(withWorker.contains("\"session-inspect\""))
        assertTrue(withWorker.contains("\"permission.set\""))
        // The node owns no place for the receipts, so it never names the archive.
        assertFalse(withWorker.contains("\"session.archive\""))

        val withBoth = statusOf(workerAvailable = true, receiptStoreAvailable = true)
        assertTrue(withBoth.contains("\"session.archive\""))
        assertTrue(withBoth.contains("\"permission.set\""))
        // The node names nothing it cannot do: it reviews no diff of a desktop workspace, it
        // resumes no session of a past run and it reports no evidence of a delivery.
        assertFalse(withBoth.contains("git"))
        assertFalse(withBoth.contains("resume"))
        assertFalse(withBoth.contains("delivery"))
    }

    /** The status of the node, as the registration reports it. */
    private fun statusOf(workerAvailable: Boolean, receiptStoreAvailable: Boolean): String {
        val client = NodeCommandProcessor(
            config,
            NodeRunState(),
            workerAvailable = workerAvailable,
            receiptStoreAvailable = receiptStoreAvailable,
        )
        val actions = client.handle(
            envelope("command-0", NodeCommandDecoder.TYPE_REGISTER),
            lease = "lease-1",
        )
        return requireNotNull(actions.status)
    }

    @Test
    fun theStatusSequenceIsFreshForEveryRegistration() {
        val state = NodeRunState()
        val client = processor(state)

        val first = client.handle(
            envelope("command-1", NodeCommandDecoder.TYPE_REGISTER),
            lease = "lease-1",
        )
        val second = client.handle(
            envelope("command-2", NodeCommandDecoder.TYPE_REGISTER),
            lease = "lease-2",
        )

        assertTrue(requireNotNull(first.status).contains("\"seq\":1"))
        assertTrue(requireNotNull(second.status).contains("\"seq\":2"))
        assertNotEquals(first.status, second.status)
    }

    @Test
    fun aHeartbeatIsRefusedBeforeTheNodeIsRegistered() {
        val state = NodeRunState()
        val actions = processor(state).handle(
            envelope("command-1", NodeCommandDecoder.TYPE_HEARTBEAT),
            lease = "lease-1",
        )

        assertTrue(actions.ack.contains("\"ok\":false"))
        assertTrue(actions.ack.contains("\"code\":\"not-registered\""))
        assertNull(actions.status)
        assertFalse(state.registered())
    }

    @Test
    fun aHeartbeatAfterTheRegistrationIsAcknowledged() {
        val state = NodeRunState()
        val client = processor(state)
        client.handle(envelope("command-1", NodeCommandDecoder.TYPE_REGISTER), lease = "lease-1")

        val actions = client.handle(
            envelope("command-2", NodeCommandDecoder.TYPE_HEARTBEAT),
            lease = "lease-1",
        )

        assertTrue(actions.ack.contains("\"ok\":true"))
        assertNotNull(actions.status)
    }

    @Test
    fun anUnsupportedCommandIsRefusedWithoutBeingExecuted() {
        val state = NodeRunState()
        val actions = processor(state).handle(
            envelope("command-1", "node.task.run"),
            lease = "lease-1",
        )

        assertTrue(actions.ack.contains("\"ok\":false"))
        assertTrue(actions.ack.contains("\"code\":\"unsupported-capability\""))
        assertNull(actions.status)
        assertFalse(state.registered())
    }

    @Test
    fun aCommandTheAndroidNodeDoesNotImplementIsRefusedWithItsOwnReason() {
        // The node reviews no diff of a desktop workspace, it resumes no session of a past run
        // and it reports no evidence of a delivery, so every one of those commands is refused
        // with the reason of the node and never answered with a guess.
        for (type in listOf("session.resume", "git.review", "session.delivery")) {
            val state = NodeRunState()
            val actions = processor(state).handle(
                envelope("command-1", type),
                lease = "lease-1",
            )

            assertTrue(actions.ack.contains("\"ok\":false"))
            assertTrue(actions.ack.contains("\"code\":\"unsupported-capability\""))
            assertNull(actions.status)
            assertFalse(state.registered())
        }
    }

    @Test
    fun aRegistrationForAnotherNodeIsRefused() {
        val state = NodeRunState()
        val actions = processor(state).handle(
            envelope("command-1", NodeCommandDecoder.TYPE_REGISTER, nodeId = "another-node"),
            lease = "lease-1",
        )

        assertTrue(actions.ack.contains("\"ok\":false"))
        assertTrue(actions.ack.contains("\"code\":\"identity-mismatch\""))
        assertNull(actions.status)
        assertFalse(state.registered())
    }

    @Test
    fun aRepeatedCommandKeepsItsResultAndIsNotExecutedAgain() {
        val state = NodeRunState()
        val client = processor(state)
        val command = envelope(
            commandId = "command-1",
            type = NodeCommandDecoder.TYPE_HEARTBEAT,
            idempotencyKey = "logical-1",
        )
        client.handle(envelope("command-0", NodeCommandDecoder.TYPE_REGISTER), lease = "lease-1")

        val first = client.handle(command, lease = "lease-1")
        val second = client.handle(command, lease = "lease-1")

        assertEquals(first.ack, second.ack)
        assertNull(second.status)
    }

    @Test
    fun aRepeatedCommandWithAnotherIdKeepsTheRecordedResult() {
        val state = NodeRunState()
        val client = processor(state)
        client.handle(envelope("command-0", NodeCommandDecoder.TYPE_REGISTER), lease = "lease-1")

        val first = client.handle(
            envelope("command-1", NodeCommandDecoder.TYPE_HEARTBEAT, idempotencyKey = "logical-1"),
            lease = "lease-1",
        )
        val second = client.handle(
            envelope("command-2", NodeCommandDecoder.TYPE_HEARTBEAT, idempotencyKey = "logical-1"),
            lease = "lease-1",
        )

        assertTrue(first.ack.contains("\"ok\":true"))
        // The recorded result is reused, and the answer names the command of this delivery.
        assertTrue(second.ack.contains("\"ok\":true"))
        assertTrue(second.ack.contains("\"commandId\":\"command-2\""))
        assertNull(second.status)
    }

    @Test
    fun theOutcomeMemoryIsBounded() {
        val state = NodeRunState()
        val client = processor(state)
        client.handle(envelope("command-0", NodeCommandDecoder.TYPE_REGISTER), lease = "lease-1")

        repeat(NodeRunState.MAX_TRACKED_COMMANDS + 32) { index ->
            client.handle(
                envelope(
                    commandId = "command-$index",
                    type = NodeCommandDecoder.TYPE_HEARTBEAT,
                    idempotencyKey = "logical-$index",
                ),
                lease = "lease-1",
            )
        }

        assertNull(state.completed("logical-0"))
        assertNotNull(state.completed("logical-${NodeRunState.MAX_TRACKED_COMMANDS + 31}"))
    }
}
