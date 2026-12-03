package superagent.android.node

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import superagent.android.worker.AndroidWorkerCredentialBinding

/**
 * The outcome of one exchange of the credential of a worker.
 *
 * The outcome tells the node what it may do with the binding it asked for. The outcome never
 * carries the answer of the control plane, so a failure of the exchange never leaks the reason
 * of the refusal into a log line, an event or an exception.
 */
internal enum class NodeTokenExchangeOutcome {
    /** The control plane issued a credential for the binding. */
    ISSUED,

    /**
     * The request was refused and will never be accepted for this binding.
     *
     * The exchange of the binding is not tried again.
     */
    REFUSED,

    /**
     * The credential of the node was refused.
     *
     * The failure may pass, so the exchange is tried again later.
     */
    CREDENTIAL,

    /**
     * The binding was refused by the control plane.
     *
     * The exchange of the binding is not tried again, because the refusal will not change.
     */
    FORBIDDEN,

    /**
     * The binding is not known to the control plane.
     *
     * The exchange of the binding is not tried again, because the refusal will not change.
     */
    NOT_FOUND,

    /**
     * The generations of the binding are not the ones the control plane knows.
     *
     * The exchange of the binding is not tried again, because the refusal will not change.
     */
    CONFLICT,

    /**
     * A temporary failure.
     *
     * The failure may pass, so the exchange is tried again later with a longer wait.
     */
    RETRYABLE,
}

/**
 * The result of one exchange of the credential of a worker.
 *
 * The result carries the credential only when the control plane issued one. The credential is
 * never written to a file, never put into an observation and never part of an exception.
 */
internal class NodeTokenExchangeResult(
    val outcome: NodeTokenExchangeOutcome,
    /** The credential the control plane issued, when it issued one. */
    val token: String? = null,
    /** The moment the credential expires, as a number of milliseconds, when it is known. */
    val expiresAt: Long = 0L,
)

/**
 * The answer of the control plane to an exchange of a credential.
 *
 * The reading is a pure function of the status and the body of the answer, so it can be
 * checked without a network and without a control plane.
 *
 * Only the status of the answer and the two fields of the contract are read. The text of a
 * refusal is never read into a message, so a failure never carries the reason of the refusal
 * out of this class.
 */
internal object NodeTokenExchangeResponse {

    /**
     * The result of an answer of the control plane.
     *
     * The answers that will never change for a binding are told apart from the answers that may
     * pass, so the node blocks the exchange of a binding that was refused for good and tries
     * the exchange of a binding again when the failure may pass.
     */
    fun classify(status: Int, body: String): NodeTokenExchangeResult = when (status) {
        200 -> NodeTokenExchangeWire.parse(body)
        400 -> NodeTokenExchangeResult(NodeTokenExchangeOutcome.REFUSED)
        401 -> NodeTokenExchangeResult(NodeTokenExchangeOutcome.CREDENTIAL)
        403 -> NodeTokenExchangeResult(NodeTokenExchangeOutcome.FORBIDDEN)
        404 -> NodeTokenExchangeResult(NodeTokenExchangeOutcome.NOT_FOUND)
        409 -> NodeTokenExchangeResult(NodeTokenExchangeOutcome.CONFLICT)
        else -> NodeTokenExchangeResult(NodeTokenExchangeOutcome.RETRYABLE)
    }
}

/**
 * The wire of the exchange of the credential of a worker.
 *
 * The request names the node, the backend, the work and the generations of the control plane.
 * The answer carries the credential and the moment it expires. The wire carries no secret of
 * the node and no free form content, so the body of a request can be looked at without
 * leaking anything.
 */
internal object NodeTokenExchangeWire {

    /**
     * The body of a request of the control plane.
     *
     * The body names exactly the node, the backend, the ticket, the assignment, the session and
     * the three generations of the control plane. Nothing else is carried, so the request
     * cannot be used to move the work of another node.
     */
    fun request(
        nodeId: String,
        backendId: String,
        binding: AndroidWorkerCredentialBinding,
    ): String {
        val body = NodeJsonWriter()
        body.put("nodeId", nodeId)
        body.put("backendId", backendId)
        body.put("ticketId", binding.ticketId)
        body.put("assignmentId", binding.assignmentId)
        body.put("controlSessionId", binding.sessionId)
        body.put("assignmentEpoch", binding.assignmentEpoch)
        body.put("sessionLifecycleEpoch", binding.sessionLifecycleEpoch)
        body.put("toolTokenVersion", binding.toolTokenVersion)
        return body.build()
    }

    /**
     * The answer of the control plane, when it issued a credential.
     *
     * An answer that carries no credential or no moment is not usable, so it is a temporary
     * failure and the exchange is tried again later. The answer of the control plane is never
     * kept, so a failure never carries the text of the refusal anywhere.
     */
    fun parse(body: String): NodeTokenExchangeResult {
        val root = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject
            ?: return NodeTokenExchangeResult(NodeTokenExchangeOutcome.RETRYABLE)
        val token = root.text("token")?.takeIf { it.isNotEmpty() }
            ?: return NodeTokenExchangeResult(NodeTokenExchangeOutcome.RETRYABLE)
        val expiresAt = root.text("expiresAt")?.let(NodeProcess::instantMillis)
            ?: return NodeTokenExchangeResult(NodeTokenExchangeOutcome.RETRYABLE)
        return NodeTokenExchangeResult(NodeTokenExchangeOutcome.ISSUED, token, expiresAt)
    }

    /** The text of a field, or null when the field is not a text. */
    private fun JsonObject.text(name: String): String? {
        val element = this[name] as? JsonPrimitive ?: return null
        if (!element.isString) return null
        return element.content.trim()
    }

}
