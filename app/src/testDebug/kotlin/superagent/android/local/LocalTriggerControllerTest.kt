package superagent.android.local

import cc.noharry.agent.TurnStatus
import cc.noharry.agent.runtime.functionTools
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test

class LocalTriggerControllerTest {
    @Test
    fun appScheduleRunsOnlyAConfiguredRuleOncePerOccurrence() = runBlocking {
        val tool = LocalTool("mcp__test__marker", functionTools("test") {
            tool("marker", "Returns a synthetic value.", readOnly = true) { "{}" }
        })
        LocalTaskController(tool).use { tasks ->
            val rule = LocalTriggerRule("morning", "Run the approved morning task")
            val prompts = mutableListOf<String>()
            val model = object : ModelClient {
                override fun complete(request: ModelRequest) = flowOf(
                    ModelEvent.ToolCall("finish", "finish", """{"response":"done"}"""),
                    ModelEvent.Completed,
                ).also {
                    prompts += request.messages.last { it.role == "user" }.content
                }
            }
            val trigger = LocalTriggerController(tasks, LocalTriggerRuleReader { id ->
                rule.takeIf { id == it.id }
            }) { model }
            assertEquals(LocalTriggerResult.UnknownRule, trigger.fireScheduledRule("unknown", "tick-1"))
            assertEquals(LocalTriggerResult.UnknownRule, trigger.fireScheduledRule("morning", "text supplied by someone else"))
            val completed = trigger.fireScheduledRule("morning", "tick-1") as LocalTriggerResult.Completed
            assertEquals(TurnStatus.COMPLETED, completed.result.status)
            assertNotNull(completed.task.sessionId)
            assertEquals(LocalTriggerResult.Duplicate, trigger.fireScheduledRule("morning", "tick-1"))
            assertEquals(listOf(rule.prompt), prompts)
        }
    }
    @Test
    fun scheduledFixtureCompletesWithoutAnyBackendTools() = runBlocking {
        LocalTaskController(tool = null).use { tasks ->
            val rule = LocalTriggerRule("fixture", "Run the local test fixture")
            val trigger = LocalTriggerController(tasks, LocalTriggerRuleReader { rule }) { LocalTriggerFixtureModel() }
            val completed = trigger.fireScheduledRule(rule.id, "fixture-1") as LocalTriggerResult.Completed
            assertEquals(TurnStatus.COMPLETED, completed.result.status)
        }
    }
}
