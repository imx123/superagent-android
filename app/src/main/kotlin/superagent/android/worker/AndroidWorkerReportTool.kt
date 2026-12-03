package superagent.android.worker

import cc.noharry.agent.runtime.functionTools
import cc.noharry.agent.spi.ToolProvider
import java.util.ArrayDeque
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The report tool of a worker session.
 *
 * The tool is the only business operation a worker session owns. It reports the state of the
 * work to the control plane and it does nothing else: it names no file of the device, it runs
 * no command of the device and it hands no credential of the node to anybody.
 *
 * The model names the state of the work, a summary of it and, when the work waits for an
 * answer, the question of the control plane. Everything else of the report is the identity of
 * the worker runtime: the ticket, the assignment, the generations and the key of the call.
 */
internal object AndroidWorkerReportTool {

    /** The name of the provider of the report tool. */
    const val PROVIDER_NAME = "worker"

    /** The name of the report tool, without its provider. */
    const val TOOL_NAME = "control_report"

    /** The name of the report tool, as the runtime names it. */
    const val QUALIFIED_NAME = "mcp__worker__control_report"

    /** The text the model reads about the tool. */
    const val DESCRIPTION =
        "Report the state of this work to the control plane. " +
            "The arguments are a json object with the field \"state\" (" +
            "\"progress\", \"ready\", \"blocked\", \"failed\" or \"dropped\"), the field \"summary\" " +
            "with a short text of what happened and, when the work waits for an answer, the " +
            "field \"question\". No other field is read."

    /** The result of a report that is queued durably. */
    const val RESULT_NOT_SAVED = """{"status":"failed","reason":"not-saved"}"""

    /** The largest number of results that wait for the tool that made them. */
    const val MAX_PENDING_RESULTS = 8

    /**
     * The names a role profile may use for the report tool.
     *
     * A profile of the control plane names the tools of its role. The report tool is named
     * `control_report`, and the qualified name of the runtime is accepted as well, so a
     * profile that names the tool the way the runtime names it grants the same operation.
     */
    val PROFILE_NAMES = setOf(TOOL_NAME, QUALIFIED_NAME, "report")

    /** True when the name of a tool of a role profile is the name of the report tool. */
    fun isProfileName(name: String): Boolean = name in PROFILE_NAMES

    /**
     * True when a call of the runtime is a call of the report tool.
     *
     * The runtime names the tool of a provider with the name of the provider in front of it,
     * so the name of a call carries the prefix of the provider. The call is recognized by its
     * last part, so the report tool is found under every name the runtime gives it.
     */
    fun isCall(toolName: String): Boolean =
        toolName == TOOL_NAME || toolName == QUALIFIED_NAME || toolName.endsWith("__$TOOL_NAME")

    /**
     * The provider of the report tool.
     *
     * The provider is built for one session, so the tool of a session can never be used by
     * another session: the gate behind it knows the identity of its own session and nothing
     * else.
     */
    fun provider(gate: AndroidWorkerReportGate): ToolProvider = functionTools(PROVIDER_NAME) {
        tool(TOOL_NAME, DESCRIPTION, """{"type":"object","required":["state","summary"],"additionalProperties":false,"properties":{"state":{"enum":["progress","ready","blocked","failed","dropped"]},"summary":{"type":"string"},"question":{"type":"string"}}}""", readOnly = false) {
            gate.takeResult()
        }
    }

    /**
     * Reads the report of the model.
     *
     * Only the three fields of the report are read. A field that is not one of them is refused,
     * so a model can never smuggle a ticket, an assignment, a path or the name of a tool into a
     * report. The result is null when the arguments are not a usable report.
     */
    fun parse(argumentsJson: String): AndroidWorkerReport? {
        val root = try {
            Json.parseToJsonElement(argumentsJson) as? JsonObject
        } catch (failure: Exception) {
            null
        } ?: return null
        if (root.keys.any { it != "state" && it != "summary" && it != "question" }) return null
        val state = AndroidWorkerReportState.of(root.text("state") ?: return null) ?: return null
        val summary = root.text("summary") ?: return null
        val question = root.text("question")
        return try {
            AndroidWorkerReport(state = state, summary = summary, question = question)
        } catch (failure: IllegalArgumentException) {
            null
        }
    }

    /** The text of a field, or null when the field is not a text. */
    private fun JsonObject.text(name: String): String? {
        val element = this[name] as? JsonPrimitive ?: return null
        if (!element.isString) return null
        return element.content
    }
}

/**
 * The result of one attempt of the model to report.
 *
 * The result says whether the report was queued durably. A report that was not queued is
 * refused, so the model is never told that a report was made when it was not.
 */
internal class AndroidWorkerReportCapture(
    /** True when the report is written to the outbox. */
    val queued: Boolean,
    /** The key of the call the report belongs to, when the report was queued. */
    val callKey: String?,
    /** The reason why the report was refused. It names no secret and no path. */
    val reason: String,
) {
    companion object {
        /** The report was written to the outbox. */
        fun queued(callKey: String): AndroidWorkerReportCapture =
            AndroidWorkerReportCapture(queued = true, callKey = callKey, reason = "")

        /** The report was refused. */
        fun refused(reason: String): AndroidWorkerReportCapture =
            AndroidWorkerReportCapture(queued = false, callKey = null, reason = reason)
    }
}

/**
 * The reasons why a report is refused.
 *
 * The reasons never name a session, a ticket, a file or a credential. They exist so the worker
 * runtime can tell the two refusals apart that need a different answer: a report that was not
 * saved has to be made again, a report of a session that may not report any more never has to
 * be made again.
 */
internal object AndroidWorkerReportRefusalReason {
    /** The node has no durable place for the reports. */
    const val NO_OUTBOX = "no-outbox"

    /** The session may not report any more. */
    const val REVOKED = "revoked"

    /** The arguments of the model are not a usable report. */
    const val INVALID_ARGUMENTS = "invalid-arguments"

    /** The report could not be written to the disk. */
    const val NOT_SAVED = "not-saved"
}

/**
 * The gate of the report tool of one session.
 *
 * The gate is the only place where a report is made. It reads the arguments of the model, it
 * writes the report to the outbox and it hands the result of the report to the tool.
 *
 * The identity of the report is the identity of the session, so the model never names the work
 * it reports about. The key of the call is derived from that identity and from the id of the
 * invocation the runtime gave to this very call, so the key is stable for the call and is
 * different for every other call.
 */
internal class AndroidWorkerReportGate(
    /** The canonical identity of the session the gate belongs to. */
    private val identity: AndroidWorkerReportIdentity,
    /** The name of the thread of the runtime. It is fresh for every session of every process. */
    private val threadId: String,
    /** The durable place of the reports. */
    private val outbox: () -> AndroidWorkerReportOutbox?,
    /** The node that carries the reports. */
    private val nodeId: () -> String,
    /** The backend of the node. */
    private val backendId: String,
    /** The check that decides whether the session may still report. */
    private val isAuthorized: () -> Boolean,
    /** The version of the tool token the session holds right now. */
    private val currentToolTokenVersion: () -> Long,
) {
    /** The results of the reports that wait for the tool that made them. */
    private val results = ArrayDeque<String>()

    /**
     * Makes the report of one invocation of the tool.
     *
     * The report is written to the outbox before this returns, so a report that is queued is
     * really on the disk and survives a crash of the process. A report that cannot be written
     * is refused, so the model is never told that a report was made when it was not.
     */
    fun capture(argumentsJson: String, invocationId: String): AndroidWorkerReportCapture {
        val store = outbox() ?: return AndroidWorkerReportCapture.refused(
            AndroidWorkerReportRefusalReason.NO_OUTBOX,
        )
        if (!isAuthorized()) {
            return AndroidWorkerReportCapture.refused(AndroidWorkerReportRefusalReason.REVOKED)
        }
        val report = AndroidWorkerReportTool.parse(argumentsJson)
            ?: return AndroidWorkerReportCapture.refused(
                AndroidWorkerReportRefusalReason.INVALID_ARGUMENTS,
            )
        val callKey = AndroidWorkerReportCallKey.derive(identity, "$threadId/$invocationId")
        val record = AndroidWorkerReportRecord(
            callKey = callKey,
            sessionId = identity.sessionId,
            nodeId = nodeId(),
            backendId = backendId,
            ticketId = identity.ticketId,
            assignmentId = identity.assignmentId,
            assignmentEpoch = identity.assignmentEpoch,
            sessionLifecycleEpoch = identity.sessionLifecycleEpoch,
            toolTokenVersion = currentToolTokenVersion(),
            report = report,
        )
        try {
            store.append(record)
        } catch (failure: Exception) {
            // The disk refused the report. The report is not made, so the model is told that
            // the report did not happen.
            return AndroidWorkerReportCapture.refused(AndroidWorkerReportRefusalReason.NOT_SAVED)
        }
        remember("""{"status":"queued","callKey":"$callKey"}""")
        return AndroidWorkerReportCapture.queued(callKey)
    }

    /**
     * The result of the report that the tool of the runtime is about to return.
     *
     * The result of the report that was queued right before is used when it is there. A tool
     * that runs without a report in front of it still says that a report is queued, because
     * the report of the model was written to the outbox before the tool was allowed to run.
     */
    fun takeResult(): String {
        synchronized(results) {
            return results.pollFirst() ?: AndroidWorkerReportTool.RESULT_NOT_SAVED
        }
    }

    /** Keeps the result of a report until the tool returns it. */
    private fun remember(result: String) {
        synchronized(results) {
            while (results.size >= AndroidWorkerReportTool.MAX_PENDING_RESULTS) {
                results.pollFirst()
            }
            results.addLast(result)
        }
    }
}
