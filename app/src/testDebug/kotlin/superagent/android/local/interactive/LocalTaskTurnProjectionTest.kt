package superagent.android.local.interactive

import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import java.io.IOException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.local.LocalTaskController
import superagent.android.policy.PolicyLocalBridge

/**
 * The mapping of a finished turn onto what the screen shows.
 *
 * The turn of the first check is a real turn of the runtime, so the prose the screen shows is
 * read from a real result object and never from a stand-in of the test.
 */
class LocalTaskTurnProjectionTest {

    @Test
    fun aRealTurnIsShownAsTheProseTheModelAnswered() = runBlocking {
        val answer = "这是本机模型的回答。"
        val model = object : ModelClient {
            override fun complete(request: ModelRequest): Flow<ModelEvent> = flowOf(
                ModelEvent.ToolCall("local-task-check", "finish", """{"response":"$answer"}"""),
                ModelEvent.Completed,
            )
        }
        LocalTaskController(tool = null, policy = PolicyLocalBridge.inMemory()).use { controller ->
            val task = controller.createTask(model)

            val outcome = LocalTaskTurnProjection.of(controller.run(task.sessionId, "你好"))

            assertTrue(outcome is LocalTaskRunOutcome.Succeeded)
            assertEquals(answer, (outcome as LocalTaskRunOutcome.Succeeded).text)
        }
    }

    @Test
    fun aCompletedTurnWithoutProseIsAShortFailure() {
        val outcome = LocalTaskTurnProjection.ofCompleted(null)

        assertTrue(outcome is LocalTaskRunOutcome.Failed)
        assertEquals(LocalTaskTurnProjection.EMPTY_ANSWER, (outcome as LocalTaskRunOutcome.Failed).message)
    }

    @Test
    fun aTurnThatDidNotCompleteIsAShortFailureThatNeverAsksForTheSettings() {
        val failure = LocalTaskTurnProjection.ofCompleted(null) as LocalTaskRunOutcome.Failed
        assertFalse(failure.needsModelConfiguration)

        for (state in listOf("ABORTED", "blocked", "INTERRUPTED", "max_tokens", "maxTokenBudget", "unknown-state")) {
            val message = LocalTaskTurnProjection.failureMessage(state)
            assertTrue(message.isNotBlank())
            assertFalse(message.contains("Bearer", ignoreCase = true))
        }
        assertEquals("模型端点中止了这次回答，请稍后重试。", LocalTaskTurnProjection.failureMessage("ABORTED"))
    }

    @Test
    fun aFailureIsMappedByItsKindAndNeverShowsItsMessage() {
        val unreachable = LocalTaskTurnProjection.ofFailure(IOException("https://user:pass@host Bearer abc"))
        val broken = LocalTaskTurnProjection.ofFailure(IllegalStateException("sealed blob material"))
        val other = LocalTaskTurnProjection.ofFailure(RuntimeException("server body dump"))

        listOf(unreachable, broken, other).forEach { outcome ->
            val failure = outcome as LocalTaskRunOutcome.Failed
            assertFalse(failure.message.contains("Bearer"))
            assertFalse(failure.message.contains("pass"))
            assertFalse(failure.message.contains("blob"))
            assertFalse(failure.message.contains("dump"))
        }
    }

}
