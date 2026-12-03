package superagent.android.debug.acceptance

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** The state of the whole run, exactly as the host names it. */
internal enum class AcceptancePhase {
    /** The host has not started the diagnostics yet. */
    WAITING,

    /** The host is running the diagnostics. */
    RUNNING,

    /** The host finished the diagnostics and every step passed. */
    PASSED,

    /** The host finished the diagnostics and at least one step failed. */
    FAILED,
}

/** The state of one step of the run. */
internal enum class AcceptanceStepPhase {
    /** The step did not start yet. */
    PENDING,

    /** The step is running. */
    RUNNING,

    /** The step passed. */
    PASSED,

    /** The step failed. */
    FAILED,

    /**
     * The step needs a person, for example a lock of the screen or a forced kill of the app.
     *
     * A manual step is never a pass. It is shown as untested until the host has evidence of
     * it, so the summary can never claim a behaviour that was not observed.
     */
    MANUAL,
}

/** One step of the acceptance, exactly as the host named it. */
internal data class AcceptanceStep(
    /** The name of the step, a label and nothing more. */
    val id: String,
    /** The state of the step. */
    val phase: AcceptanceStepPhase,
    /** The text of the host, a label and nothing more. */
    val detail: String?,
)

/** The status of the run, exactly as the host answered it. */
internal data class AcceptanceStatus(
    /** The id of the run this status belongs to. */
    val runId: String,
    /** The state of the run. */
    val phase: AcceptancePhase,
    /** The steps of the run, in the order of the host. */
    val steps: List<AcceptanceStep>,
)

/** The decision about a run after a status was read. */
internal enum class AcceptanceOutcome {
    /** The run is not over yet. */
    CONTINUE,

    /** Every step of the run passed. */
    PASSED,

    /** The host says the run passed, but at least one step still needs a person. */
    PASSED_WITH_MANUAL,

    /** The run failed. */
    FAILED,
}

/**
 * The reader of the status of a run.
 *
 * The contract is exact: the answer of the host is an object with the fields `runId`, `state`
 * and `steps`, the state is one of four words and every step is an object with the fields `id`
 * and `state` and an optional `detail`. A field that is not part of the contract, a missing
 * field and a value outside of the vocabulary are all refused, because a status that is read
 * loosely is a status that is drawn wrongly.
 *
 * The content of the answer is never treated as a command. The id of a step and its detail are
 * labels that the screen renders as text, and nothing in this class or in the screen turns them
 * into an action, an url or a file.
 */
internal object AcceptanceStatusProtocol {

    /** The largest answer that is read. */
    const val MAX_BODY_BYTES = 256 * 1024

    /** The largest number of steps of one run. */
    const val MAX_STEPS = 64

    /** The longest id of a step. */
    const val MAX_STEP_ID_LENGTH = 128

    /** The longest detail of a step. */
    const val MAX_DETAIL_LENGTH = 2000

    private val TOP_FIELDS = setOf("runId", "state", "steps")
    private val STEP_FIELDS = setOf("id", "state", "detail")

    /**
     * Reads the status of a run.
     *
     * The run of the answer has to be the run of the pairing code, so an answer about another
     * run is refused instead of being shown as the state of this one.
     */
    fun parse(text: String, expectedRunId: String): AcceptanceStatus {
        val root = parseObject(text)
            ?: throw AcceptanceError("protocol_violation", "主机返回的不是合法的 JSON 对象。")
        for (key in root.keys) {
            if (key !in TOP_FIELDS) {
                throw AcceptanceError("protocol_violation", "主机返回里有未知字段 $key。")
            }
        }
        val runId = root.requiredString("runId")
        if (runId != expectedRunId) {
            throw AcceptanceError("run_mismatch", "主机返回的是另一次验收运行的状态。")
        }
        val phase = parsePhase(root.requiredString("state"))
        val stepsElement = root["steps"]
            ?: throw AcceptanceError("protocol_violation", "主机返回缺少 steps。")
        val stepsArray = stepsElement as? JsonArray
            ?: throw AcceptanceError("protocol_violation", "主机返回的 steps 不是数组。")
        if (stepsArray.size > MAX_STEPS) {
            throw AcceptanceError("protocol_violation", "主机返回的步骤太多。")
        }
        return AcceptanceStatus(runId, phase, stepsArray.map { parseStep(it) })
    }

    /**
     * The decision about a run after a status was read.
     *
     * A failed step overrules the state of the run, so a run that says it passed while one of
     * its steps failed is read as a failure. A manual step keeps the run from being a plain
     * pass, because a step that needs a person was never observed by the host.
     */
    fun decide(status: AcceptanceStatus): AcceptanceOutcome {
        if (status.steps.any { it.phase == AcceptanceStepPhase.FAILED }) {
            return AcceptanceOutcome.FAILED
        }
        return when (status.phase) {
            AcceptancePhase.FAILED -> AcceptanceOutcome.FAILED
            AcceptancePhase.PASSED ->
                if (status.steps.any { it.phase == AcceptanceStepPhase.MANUAL }) {
                    AcceptanceOutcome.PASSED_WITH_MANUAL
                } else {
                    AcceptanceOutcome.PASSED
                }
            AcceptancePhase.WAITING, AcceptancePhase.RUNNING -> AcceptanceOutcome.CONTINUE
        }
    }

    /** The steps of a run that were not observed as passed. */
    fun unverified(status: AcceptanceStatus): List<AcceptanceStep> =
        status.steps.filter { it.phase != AcceptanceStepPhase.PASSED }

    // -------------------------------------------------------------- parsing

    private fun parsePhase(value: String): AcceptancePhase = when (value) {
        "waiting" -> AcceptancePhase.WAITING
        "running" -> AcceptancePhase.RUNNING
        "passed" -> AcceptancePhase.PASSED
        "failed" -> AcceptancePhase.FAILED
        else -> throw AcceptanceError("protocol_violation", "主机返回了未知的状态 $value。")
    }

    private fun parseStepPhase(value: String): AcceptanceStepPhase = when (value) {
        "pending" -> AcceptanceStepPhase.PENDING
        "running" -> AcceptanceStepPhase.RUNNING
        "passed" -> AcceptanceStepPhase.PASSED
        "failed" -> AcceptanceStepPhase.FAILED
        "manual" -> AcceptanceStepPhase.MANUAL
        else -> throw AcceptanceError("protocol_violation", "主机返回了未知的步骤状态 $value。")
    }

    private fun parseStep(element: JsonElement): AcceptanceStep {
        val step = element as? JsonObject
            ?: throw AcceptanceError("protocol_violation", "主机返回的步骤不是一个对象。")
        for (key in step.keys) {
            if (key !in STEP_FIELDS) {
                throw AcceptanceError("protocol_violation", "主机返回的步骤里有未知字段 $key。")
            }
        }
        val id = step.requiredString("id")
        if (id.isEmpty() || id.length > MAX_STEP_ID_LENGTH) {
            throw AcceptanceError("protocol_violation", "主机返回的步骤 ID 不合法。")
        }
        val phase = parseStepPhase(step.requiredString("state"))
        val detail = when (val raw = step["detail"]) {
            null -> null
            is JsonPrimitive ->
                if (!raw.isString) {
                    throw AcceptanceError("protocol_violation", "主机返回的步骤 detail 不是字符串。")
                } else {
                    raw.content.take(MAX_DETAIL_LENGTH)
                }
            else -> throw AcceptanceError("protocol_violation", "主机返回的步骤 detail 不是字符串。")
        }
        return AcceptanceStep(id, phase, detail)
    }

    private fun parseObject(text: String): JsonObject? {
        val element = try {
            Json.parseToJsonElement(text)
        } catch (failure: Exception) {
            return null
        }
        return element as? JsonObject
    }

    private fun JsonObject.requiredString(name: String): String {
        val primitive = this[name] as? JsonPrimitive
            ?: throw AcceptanceError("protocol_violation", "主机返回缺少字段 $name。")
        if (!primitive.isString) {
            throw AcceptanceError("protocol_violation", "主机返回的字段 $name 不是字符串。")
        }
        return primitive.content
    }
}
