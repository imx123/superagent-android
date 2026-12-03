package superagent.android.local

import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf

/**
 * The deterministic local model of the local triggers.
 *
 * The model answers every turn with the same synthetic answer and it never leaves the device,
 * so a check of the timed entry runs without a remote model and without a provisioned route.
 * Only a rule that the debug surface of this app created asks for this model: the production
 * surface always uses the model that was provisioned on this device.
 *
 * The model asks for no tool at all, so a task that runs it reaches no device operation.
 */
internal class LocalTriggerFixtureModel : ModelClient {
    override fun complete(request: ModelRequest): Flow<ModelEvent> = flowOf(
        ModelEvent.ToolCall(CALL_ID, "finish", """{"response":"$RESPONSE"}"""),
        ModelEvent.Completed,
    )

    private companion object {
        /** The id of the call of the fixture. */
        const val CALL_ID = "local-trigger-fixture"

        /** The synthetic answer of the fixture. */
        const val RESPONSE = "local trigger fixture"
    }
}
