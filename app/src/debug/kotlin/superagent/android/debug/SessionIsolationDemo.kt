package superagent.android.debug

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.functionTools
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import superagent.android.local.LocalSessionId
import superagent.android.local.LocalTaskController
import superagent.android.local.LocalTool
import superagent.android.local.UnknownLocalSession
import superagent.android.policy.PolicyLocalBridge

internal data class IsolationCheck(val name: String, val passed: Boolean, val detail: String = "")

internal object SessionIsolationDemo {
    private const val providerName = "isolation"
    private const val toolName = "marker"
    private const val qualifiedTool = "mcp__isolation__marker"
    private const val marker = "local-isolation-marker"

    suspend fun run(policy: PolicyLocalBridge = PolicyLocalBridge.inMemory()): List<IsolationCheck> {
        val executions = AtomicInteger()
        val provider = functionTools(providerName) {
            tool(toolName, "Returns a synthetic marker.", readOnly = true) {
                executions.incrementAndGet()
                """{"marker":"$marker"}"""
            }
        }

        val controller = LocalTaskController(LocalTool(qualifiedTool, provider), policy)
        try {
            val firstModel = FixtureModel()
            val secondModel = FixtureModel()
            val first = controller.createTask(firstModel)
            val second = controller.createTask(secondModel)
            val missing = LocalSessionId("unknown")
            val results = mutableListOf(
                IsolationCheck("本地任务和会话 ID 独立", first.id != second.id && first.sessionId != second.sessionId),
                IsolationCheck(
                    "未知会话拒绝授权、撤权与运行",
                    runCatching { controller.grant(missing) }.exceptionOrNull() is UnknownLocalSession &&
                        runCatching { controller.revoke(missing) }.exceptionOrNull() is UnknownLocalSession &&
                        runCatching { controller.run(missing, "Unknown session") }.exceptionOrNull() is UnknownLocalSession,
                ),
            )

            suspend fun checkTurn(name: String, session: LocalSessionId, model: FixtureModel, allowed: Boolean) {
                val before = executions.get()
                model.startTurn()
                val result = controller.run(session, "Check the scoped permission.")
                val modelSawExpectedResult = if (allowed) model.sawMarker else model.sawDenial
                val expectedExecutions = if (allowed) 1 else 0
                val actualExecutions = executions.get() - before
                val passed = result.status == TurnStatus.COMPLETED &&
                    modelSawExpectedResult && actualExecutions == expectedExecutions
                val detail = if (passed) "" else {
                    "status=${result.status}, error=${result.error}, expectedExecutions=$expectedExecutions, " +
                        "actualExecutions=$actualExecutions, modelRounds=${model.rounds}, toolOutput=${model.lastToolOutput}"
                }
                results += IsolationCheck(name, passed, detail)
            }

            checkTurn("会话 A 默认拒绝", first.sessionId, firstModel, allowed = false)
            controller.grant(first.sessionId)
            checkTurn("会话 A 获准执行", first.sessionId, firstModel, allowed = true)
            checkTurn("会话 B 仍拒绝", second.sessionId, secondModel, allowed = false)
            controller.grant(second.sessionId)
            controller.revoke(first.sessionId)
            checkTurn("会话 A 撤权后拒绝", first.sessionId, firstModel, allowed = false)
            checkTurn("会话 B 保留自身授权", second.sessionId, secondModel, allowed = true)
            return results
        } finally {
            controller.close()
        }
    }

    private class FixtureModel : ModelClient {
        private var stage = 0
        private var nextCall = 0
        val rounds: Int get() = stage
        var lastToolOutput: String = ""
            private set
        var sawMarker = false
            private set
        var sawDenial = false
            private set

        fun startTurn() {
            stage = 0
            lastToolOutput = ""
            sawMarker = false
            sawDenial = false
        }

        override fun complete(request: ModelRequest): Flow<ModelEvent> {
            val callId = "local-isolation-${++nextCall}"
            val event = when (stage++) {
                0 -> ModelEvent.ToolCall(callId, "read_file", """{"path":"/mcp/tools/$qualifiedTool/schema.json"}""")
                1 -> ModelEvent.ToolCall(callId, qualifiedTool, "{}")
                else -> {
                    val toolOutput = request.messages.lastOrNull { it.role == "tool" }?.content.orEmpty()
                    lastToolOutput = toolOutput.take(300)
                    sawMarker = marker in toolOutput
                    sawDenial = "HOOK_DENIED" in toolOutput
                    ModelEvent.ToolCall(callId, "finish", """{"response":"check complete"}""")
                }
            }
            return flowOf(event, ModelEvent.Completed)
        }
    }
}
