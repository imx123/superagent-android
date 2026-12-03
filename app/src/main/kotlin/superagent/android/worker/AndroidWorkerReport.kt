package superagent.android.worker

import java.io.File
import superagent.android.node.NodeConnectionConfig
import superagent.android.node.NodeDigest
import superagent.android.node.NodeJsonWriter
import superagent.android.node.NodeUrls

/**
 * The identity of the worker that made a report.
 *
 * The identity is the canonical binding of the session of the control plane: the session, the
 * assignment, the ticket and the two epochs of the work. It is read from the worker runtime and
 * never from the model, so a report can never name another session than the one it belongs to.
 */
internal data class AndroidWorkerReportIdentity(
    /** The canonical session id of the control plane. */
    val sessionId: String,
    /** The canonical assignment id of the control plane. */
    val assignmentId: String,
    /** The canonical ticket id of the control plane. */
    val ticketId: String,
    /** The epoch of the assignment the report belongs to. */
    val assignmentEpoch: Long,
    /** The epoch of the lifecycle of the session the report belongs to. */
    val sessionLifecycleEpoch: Long,
)

/**
 * The state a report of a worker session can carry.
 *
 * The states are the ones the control plane knows. A state that is not one of them is never
 * read as a state, so a model cannot invent a state of its own.
 */
internal enum class AndroidWorkerReportState(val wire: String) {
    /** The work is going on. */
    PROGRESS("progress"),

    /** The work is done and waits for the control plane. */
    READY("ready"),

    /** The work cannot go on without an answer. */
    BLOCKED("blocked"),

    /** The work failed. */
    FAILED("failed"),

    /** The work was given up. */
    DROPPED("dropped"),
    ;

    companion object {
        /** The state of the given wire value, or null when the value is not a known state. */
        fun of(wire: String): AndroidWorkerReportState? = values().firstOrNull { it.wire == wire }
    }
}

/**
 * The limits of a report.
 *
 * The summary and the question are free text of the model, so both are bounded. A report that
 * does not fit into the limits is refused instead of being cut, so the control plane never
 * receives half a report.
 */
internal object AndroidWorkerReportLimits {
    /** The largest accepted length of the summary of a report. */
    const val MAX_SUMMARY_LENGTH = 2_000

    /** The largest accepted length of the question of a report. */
    const val MAX_QUESTION_LENGTH = 2_000

    /** The largest body of a report that is sent to the control plane. */
    const val MAX_REPORT_BODY_BYTES = 64 * 1024

    /** The largest number of reports that wait in the outbox. */
    const val MAX_PENDING = 256

    /** The number of reports that are returned when no other number is asked for. */
    const val DEFAULT_PENDING_LIMIT = 32
}

/**
 * The report of a worker session, as the model wrote it.
 *
 * The report carries the state of the work, a summary of it and, when the work waits for an
 * answer, the question of the control plane. It carries nothing else: no ticket, no
 * assignment, no path, no credential and no name of a tool.
 */
internal data class AndroidWorkerReport(
    /** The state of the work. */
    val state: AndroidWorkerReportState,
    /** The summary of the work. It is never empty. */
    val summary: String,
    /** The question of the control plane, when the work waits for an answer. */
    val question: String? = null,
) {
    init {
        require(summary.isNotBlank()) { "The summary of a report is not empty" }
        require(summary.length <= AndroidWorkerReportLimits.MAX_SUMMARY_LENGTH) {
            "The summary of a report is too long"
        }
        val asked = question
        if (asked != null) {
            require(asked.isNotBlank()) { "The question of a report is not empty" }
            require(asked.length <= AndroidWorkerReportLimits.MAX_QUESTION_LENGTH) {
                "The question of a report is too long"
            }
        }
    }

    /** The report as the body of a request of the control plane. */
    fun toJsonBody(): String {
        val body = NodeJsonWriter()
        body.put("state", state.wire)
        body.put("summary", summary)
        question?.let { body.put("question", it) }
        return body.build()
    }
}

/**
 * The request of a report, as it is posted to the control plane.
 *
 * The request names the ticket, the assignment and the call of the report, the report itself
 * and the three generations of the control plane. The generations are at the top level of the
 * body, because the control plane reads them there.
 *
 * The identity of the request is never taken from the model. The ticket, the assignment and
 * the call key come from the worker runtime, so a model can never report about another work.
 */
internal data class AndroidWorkerReportRequest(
    /** The canonical ticket id of the control plane. */
    val ticketId: String,
    /** The canonical assignment id of the control plane. */
    val assignmentId: String,
    /** The stable key of the tool call the report belongs to. */
    val callKey: String,
    /** The report of the model. */
    val report: AndroidWorkerReport,
    /** The epoch of the assignment the report belongs to. */
    val assignmentEpoch: Long,
    /** The epoch of the lifecycle of the session the report belongs to. */
    val sessionLifecycleEpoch: Long,
    /** The version of the tool token the report was made under. */
    val toolTokenVersion: Long,
) {
    /**
     * The exact body that is posted to the control plane.
     *
     * The body is built in one place, so the body that is sent and the body that is embedded
     * into a confirmation are the very same bytes.
     */
    fun toJsonBody(): String {
        val report = NodeJsonWriter()
        report.put("state", this.report.state.wire)
        report.put("summary", this.report.summary)
        this.report.question?.let { report.put("question", it) }

        val body = NodeJsonWriter()
        body.put("ticketId", ticketId)
        body.put("assignmentId", assignmentId)
        body.put("callKey", callKey)
        body.put("report", report)
        body.put("assignmentEpoch", assignmentEpoch)
        body.put("sessionLifecycleEpoch", sessionLifecycleEpoch)
        body.put("toolTokenVersion", toolTokenVersion)
        return body.build()
    }

    /**
     * The body of the confirmation of a delivery.
     *
     * The body carries the request of the report as it was sent, so the control plane can
     * match the confirmation with the report it already holds.
     */
    fun toConfirmBody(nodeId: String, backendId: String): String {
        val body = NodeJsonWriter()
        body.put("nodeId", nodeId)
        body.put("backendId", backendId)
        body.put("ticketId", ticketId)
        body.put("assignmentId", assignmentId)
        body.put("callKey", callKey)
        body.putRaw("body", toJsonBody())
        return body.build()
    }
}

/**
 * The stable key of the tool call a report belongs to.
 *
 * The key is the digest of the canonical identity of the worker and of the id of the tool
 * invocation the report belongs to. The identity of the worker is the canonical binding of the
 * session, so two workers never share a key, and the id of the invocation is the one the
 * runtime gave to this very call, so two calls of one session never share a key either.
 *
 * The model never names the key. The model names the state, the summary and the question of
 * the report, and nothing else.
 */
internal object AndroidWorkerReportCallKey {
    /** The number of hex characters of the digest that form the key. */
    const val LENGTH = 32

    /**
     * Derives the key of a tool call.
     *
     * The key is stable for the invocation it belongs to: a report that is sent again after a
     * failure carries the very same key, so the control plane recognizes it as the report it
     * already knows.
     */
    fun derive(identity: AndroidWorkerReportIdentity, invocationId: String): String =
        NodeDigest.sha256Hex(canonicalInput(identity, invocationId)).substring(0, LENGTH)

    /**
     * The exact bytes that are hashed into the key of a tool call.
     *
     * The values are written as a json array in the order the worker knows them: the session,
     * the assignment, the ticket, the epoch of the assignment, the epoch of the lifecycle and
     * the id of the invocation.
     */
    fun canonicalInput(identity: AndroidWorkerReportIdentity, invocationId: String): String = listOf(
        NodeJsonWriter.quote(identity.sessionId),
        NodeJsonWriter.quote(identity.assignmentId),
        NodeJsonWriter.quote(identity.ticketId),
        identity.assignmentEpoch.toString(),
        identity.sessionLifecycleEpoch.toString(),
        NodeJsonWriter.quote(invocationId),
    ).joinToString(separator = ",", prefix = "[", postfix = "]")

    /** True when the text is the key of a tool call. */
    fun isCallKey(value: String): Boolean =
        value.length == LENGTH && value.all { it in '0'..'9' || it in 'a'..'f' }
}

/**
 * The credential of a session, as it is needed to post a report.
 *
 * The credential lives in the memory of the session that owns it. It is never written to a
 * file, never part of a report and never part of an exception.
 */
internal class AndroidWorkerReportCredential(
    /** The bearer of the session of the control plane. */
    val token: String,
    /** The version of the tool token the session holds right now. */
    val toolTokenVersion: Long,
)

/**
 * The integration of the reports of a worker.
 *
 * The integration is the seam between the worker runtime and the node that carries it. The node
 * hands over the durable place of the reports and the check that decides whether a session may
 * still report. The worker runtime never learns the credential of the node and never learns the
 * endpoint of the control plane.
 *
 * The check of the authorization is read only: it never grants anything and never changes the
 * authority of a session. It exists so the node can revoke the reporting of a session locally,
 * without touching the control plane and without changing the sessions themselves.
 */
internal class AndroidWorkerReportIntegration(
    /** The durable place of the reports. Null when the node has no outbox. */
    val outbox: AndroidWorkerReportOutbox? = null,
    /** The node that carries the reports. It is named in the confirmation of a delivery. */
    val nodeId: String = "",
    /** The check that decides whether a session may still report. */
    val isAuthorized: (sessionId: String) -> Boolean = { true },
    val isSessionAllowed: (sessionId: String) -> Boolean = { true },
    val onSessionCreated: (sessionId: String) -> Unit = {},
)

/**
 * The place of the reports of a node on the disk of the device.
 *
 * The reports live in a directory of the app, next to the directory of the terminal receipts of
 * the same node, and never on a shared storage, so a report of one app cannot be read by
 * another app.
 *
 * The directory is scoped by the digest of the origin of the control plane and of the node, so
 * the reports of two deployments and of two nodes never mix. The credential is not part of the
 * scope, so a rotated credential does not hide the reports that were not sent yet.
 */
internal object AndroidWorkerReportScope {
    /** The name of the directory that holds the reports of the nodes. */
    const val DIRECTORY = "worker-reports"

    /**
     * The directory of the reports of the node of the given configuration.
     *
     * The directory is the private directory of the app, so the reports of the node never leave
     * the app.
     */
    fun directoryOf(privateDirectory: File, config: NodeConnectionConfig): File {
        val scope = NodeDigest.sha256Hex(
            listOf(originOf(config), config.nodeId.trim()).joinToString(separator = "|"),
        )
        return File(privateDirectory, DIRECTORY).resolve(scope)
    }

    /**
     * The origin of the control plane of a configuration, in one canonical form.
     *
     * The origin is the part of the endpoint that names the deployment, so two configurations
     * that name the same deployment share one scope. The credential is never part of it.
     */
    fun originOf(config: NodeConnectionConfig): String {
        val origin = runCatching { NodeUrls.base(config).toString().trimEnd('/') }.getOrNull()
        return origin ?: config.endpoint.trim().trimEnd('/').lowercase()
    }
}
