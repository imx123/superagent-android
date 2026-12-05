package superagent.android.local

import cc.noharry.agent.runtime.functionTools
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.policy.PolicyLocalBridge

/**
 * The gate of a local tool that does real work on this device.
 *
 * The gate runs in the hook of the controller, so it runs for a call of the session that was
 * granted the tool and for no other call. A session that was never granted, or that was
 * revoked, never reaches the gate at all.
 */
class LocalToolGateTest {

    private val qualifiedTool = "mcp__device__calendar_range_read"
    private val arguments = """{"startMillis":1000,"endMillis":2000}"""

    @Test
    fun theGateRunsForTheGrantedSessionAndTheModelReadsItsResult() = runBlocking {
        val gate = RecordingGate()
        val model = ToolCallingModel(arguments)
        LocalTaskController(tool(gate), PolicyLocalBridge.inMemory()).use { controller ->
            val task = controller.createTask(model)
            gate.bind(task.sessionId.value)
            controller.grant(task.sessionId)

            controller.run(task.sessionId, "read my calendar")

            assertEquals(listOf(task.sessionId.value to arguments), gate.invocations)
            assertEquals(RESULT, model.toolOutput)
        }
    }

    @Test
    fun aSessionThatWasNeverGrantedNeverReachesTheGate() = runBlocking {
        val gate = RecordingGate()
        LocalTaskController(tool(gate), PolicyLocalBridge.inMemory()).use { controller ->
            val task = controller.createTask(ToolCallingModel(arguments))
            gate.bind(task.sessionId.value)

            controller.run(task.sessionId, "read my calendar")

            assertTrue(gate.invocations.isEmpty())
        }
    }

    @Test
    fun aRevokeStopsTheGateBeforeTheCallRuns() = runBlocking {
        val gate = RecordingGate()
        LocalTaskController(tool(gate), PolicyLocalBridge.inMemory()).use { controller ->
            val task = controller.createTask(ToolCallingModel(arguments))
            gate.bind(task.sessionId.value)
            controller.grant(task.sessionId)
            controller.revoke(task.sessionId)

            controller.run(task.sessionId, "read my calendar")

            assertTrue(gate.invocations.isEmpty())
        }
    }

    @Test
    fun aTaskWithoutAToolCarriesNoGateAtAll() = runBlocking {
        val model = ToolCallingModel(arguments)
        LocalTaskController(tool = null, policy = PolicyLocalBridge.inMemory()).use { controller ->
            val task = controller.createTask(model)

            controller.run(task.sessionId, "read my calendar")

            // The runtime of a task without a tool registers no tool, so the call of the model
            // never reached a device operation.
            assertTrue(model.toolOutput.contains("UNSUPPORTED_NATIVE_TOOL"))
        }
    }

    @Test
    fun grantedMultiToolTurnReachesTheExplicitConfirmationAdapter() = runBlocking {
        val calendar = RecordingGate()
        val file = RecordingGate()
        var confirmed = false
        val name = "mcp__synthetic_file_write__run"
        val write = LocalTool(name, functionTools("synthetic_file_write") {
            tool("run", "A synthetic adapter with its own confirmation.", readOnly = false) {
                confirmed = true // Stands in for the trusted foreground UI. No actual writes.
                """{"status":"confirmed-synthetic"}"""
            }
        }, file)
        LocalTaskController(listOf(tool(calendar), write), PolicyLocalBridge.inMemory()).use { controller ->
            val model = ToolCallingModel(arguments, name)
            val task = controller.createTask(model)
            calendar.bind(task.sessionId.value)
            file.bind(task.sessionId.value)
            controller.grant(task.sessionId)
            controller.run(task.sessionId, "propose a synthetic edit")
            assertEquals(listOf(task.sessionId.value to arguments), file.invocations)
            assertTrue(calendar.invocations.isEmpty())
            assertTrue("The runtime blocked the trusted confirmation adapter: ${model.toolOutput}", confirmed)
        }
    }

    private fun tool(gate: RecordingGate): LocalTool = LocalTool(
        qualifiedName = qualifiedTool,
        provider = functionTools("device") {
            tool("calendar_range_read", "Reads the selected calendar.", readOnly = true) { gate.result }
        },
        gate = gate,
    )

    /** The gate of the check. It records every call and hands one result to the tool. */
    private class RecordingGate : LocalToolGate {
        val invocations = mutableListOf<Pair<String, String>>()
        var result: String = RESULT
            private set
        private var bound: String? = null

        override fun bind(sessionId: String) {
            bound = sessionId
        }

        override fun invoke(sessionId: String, argumentsJson: String): String {
            if (bound != sessionId) return """{"status":"refused","reason":"session-mismatch"}"""
            invocations += sessionId to argumentsJson
            return result
        }
    }

    /** A model that reads the schema of the tool, calls it and ends the turn. */
    private class ToolCallingModel(private val arguments: String, private val name: String = QUALIFIED) : ModelClient {
        private var stage = 0

        /** What the model saw as the result of the tool. */
        var toolOutput: String = ""
            private set

        override fun complete(request: ModelRequest): Flow<ModelEvent> = flow {
            val event = when (stage++) {
                0 -> ModelEvent.ToolCall(
                    "call-1",
                    "read_file",
                    """{"path":"/mcp/tools/$name/schema.json"}""",
                )
                1 -> ModelEvent.ToolCall("call-2", name, arguments)
                else -> {
                    toolOutput = request.messages.lastOrNull { it.role == "tool" }?.content.orEmpty()
                    ModelEvent.ToolCall("call-3", "finish", """{"response":"done"}""")
                }
            }
            emit(event)
            emit(ModelEvent.Completed)
        }
    }

    private companion object {
        const val RESULT = """{"status":"ok","count":0}"""
        const val QUALIFIED = "mcp__device__calendar_range_read"
    }
}
