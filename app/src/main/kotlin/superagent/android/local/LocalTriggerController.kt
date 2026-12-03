package superagent.android.local

import cc.noharry.agent.TurnResult
import cc.noharry.agent.spi.model.ModelClient

/** A fixed app-owned scheduling rule created by the trusted configuration surface. */
internal data class LocalTriggerRule(
    val id: String,
    val prompt: String,
    val allowConfiguredTool: Boolean = false,
) {
    init {
        require(TRIGGER_ID.matches(id))
        require(prompt.isNotBlank() && prompt.length <= MAX_PROMPT_LENGTH)
    }

    private companion object {
        val TRIGGER_ID = Regex("[A-Za-z0-9._-]{1,96}")
        const val MAX_PROMPT_LENGTH = 8_192
    }
}

/** The runner receives only this read interface. It cannot create or authorize a rule. */
internal fun interface LocalTriggerRuleReader {
    fun rule(id: String): LocalTriggerRule?
}

internal sealed interface LocalTriggerResult {
    data object UnknownRule : LocalTriggerResult
    data object Duplicate : LocalTriggerResult

    /** The model of this device is not configured, so the rule could not run. */
    data object ModelUnavailable : LocalTriggerResult

    /** The rule asks for a tool that the local task does not carry. */
    data object ToolUnavailable : LocalTriggerResult

    data class Completed(val task: LocalTask, val result: TurnResult) : LocalTriggerResult
}

/**
 * The headless entry point for app-owned scheduling. A firing carries a rule ID and its own event ID.
 * All executable text and tool authorization come from the configured rule.
 *
 * The model is asked for only when the rule is known and when the rule may run, so a rule that
 * may not run never touches the model of this device.
 */
internal class LocalTriggerController(
    private val tasks: LocalTaskController,
    private val rules: LocalTriggerRuleReader,
    private val model: () -> ModelClient?,
) {
    private val admitted = LinkedHashSet<Pair<String, String>>()
    private val lock = Any()

    suspend fun fireScheduledRule(ruleId: String, occurrenceId: String): LocalTriggerResult {
        val rule = rules.rule(ruleId) ?: return LocalTriggerResult.UnknownRule
        if (rule.id != ruleId || !EVENT_ID.matches(occurrenceId)) return LocalTriggerResult.UnknownRule
        // A rule that asks for a tool never runs with a task that carries no tool, so the
        // permission of the rule is never silently dropped.
        if (rule.allowConfiguredTool && !tasks.hasTool) return LocalTriggerResult.ToolUnavailable
        val client = model() ?: return LocalTriggerResult.ModelUnavailable
        val event = ruleId to occurrenceId
        synchronized(lock) {
            if (!admitted.add(event)) return LocalTriggerResult.Duplicate
            if (admitted.size > MAX_RECENT_OCCURRENCES) admitted.remove(admitted.first())
        }
        val task = tasks.createTask(client)
        if (rule.allowConfiguredTool) tasks.grant(task.sessionId)
        return LocalTriggerResult.Completed(task, tasks.run(task.sessionId, rule.prompt))
    }

    private companion object {
        val EVENT_ID = Regex("[A-Za-z0-9._-]{1,128}")
        const val MAX_RECENT_OCCURRENCES = 512
    }
}
