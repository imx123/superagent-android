package superagent.android.node

import kotlinx.serialization.json.JsonObject

/**
 * What the node has to publish after handling one command.
 *
 * The acknowledgement and the status are separate observations, because only the acknowledgement
 * moves the reading cursor of the node.
 */
internal data class NodeCommandActions(
    /** The acknowledgement of the command. */
    val ack: String,
    /** The status of the node, or null when the command does not produce one. */
    val status: String?,
    /** A user facing status text, or null when nothing changed for the user. */
    val notice: String?,
)

/**
 * The work a command of the control plane asks this node to do.
 *
 * The body of the command is kept whole, because the worker runtime reads every field of it. The
 * body can carry a session token, so the printed form of the plan never shows it.
 */
internal class NodeWorkerPlan(
    val type: String,
    val payload: JsonObject,
    val idempotencyKey: String,
) {
    override fun toString(): String =
        "NodeWorkerPlan(type=$type, idempotencyKey=$idempotencyKey, payload=held)"
}

/**
 * What the node does with a command that carries work.
 *
 * The work is either handed to the worker runtime, or refused with an honest reason. A refusal
 * never reaches the worker runtime, so the runtime never sees a command it could not answer.
 */
internal sealed interface NodeWorkDecision {
    /** The command names the work well enough to be run. */
    data class Dispatch(val plan: NodeWorkerPlan) : NodeWorkDecision

    /** The command is refused, and the outcome is the answer to the control plane. */
    data class Refuse(val outcome: NodeCommandOutcome) : NodeWorkDecision
}

/**
 * Turns a decoded command into the observations that answer it.
 *
 * The processor is free of threads and of the network, so the contract with the control plane can
 * be checked without a server.
 *
 * A command runs at most once. A command that arrives again keeps its recorded result, so a brief
 * reconnect cannot run the same logical command a second time. The registration is the exception: it
 * belongs to a lease, so every lease registers again and reports its own status.
 *
 * The commands that carry work are not handled here. They are decided by [decideWork] and are run
 * by the worker runtime, which owns the idempotency of the work. The memory of the finished
 * commands below therefore never holds a work command, so a repeated work command is never masked
 * by another body and a temporary refusal is never kept alive.
 *
 * The node refuses every command it does not support. A refusal names the reason and stops there:
 * the node never invents a worker task, never reports a finished receipt and never claims a
 * capability it does not have.
 */
internal class NodeCommandProcessor(
    private val config: NodeConnectionConfig,
    private val state: NodeRunState,
    /**
     * True when the Android Worker of this node is really there.
     *
     * The node only advertises the interruption of a turn when it owns a worker, because only a
     * worker owns the sessions and the turns of the control plane.
     */
    private val workerAvailable: Boolean = false,
    /**
     * True when this node really owns a place for the receipts of its sessions.
     *
     * The archive of a session writes its receipt before it is confirmed, so a node without
     * that place never advertises the archive.
     */
    private val receiptStoreAvailable: Boolean = false,
    private val bootId: String = NodeProcess.bootId,
) {
    fun handle(envelope: NodeCommandEnvelope, lease: String): NodeCommandActions {
        val isRegistration = NodeCommandDecoder.isRegister(envelope.type)

        // A work command is answered by the worker path of the client, because only the client
        // owns the runtime and the order of the observations. The generic path below must never
        // see one, so the memory of the finished commands can neither mask a work command with
        // another body nor keep a temporary refusal alive.
        if (NodeCommandDecoder.carriesWork(envelope.type)) {
            return NodeCommandActions(
                NodeObservations.ack(
                    envelope.commandId,
                    NodeCommandOutcome(
                        ok = false,
                        errorCode = NodeObservations.ERROR_UNSUPPORTED_CAPABILITY,
                        errorMessage = NodeObservations.MESSAGE_WORK_ELSEWHERE,
                    ),
                ),
                null,
                null,
            )
        }

        // A heartbeat is only answered after a validated registration. The check comes before the
        // memory of earlier commands, so a heartbeat of a new lease is refused until the node
        // registers again.
        if (NodeCommandDecoder.isHeartbeat(envelope.type) && !state.registered()) {
            val refused = NodeCommandOutcome(
                ok = false,
                errorCode = NodeObservations.ERROR_NOT_REGISTERED,
                errorMessage = NodeStatusText.MESSAGE_NOT_REGISTERED,
            )
            return NodeCommandActions(NodeObservations.ack(envelope.commandId, refused), null, null)
        }

        val key = dedupKey(envelope, lease)
        val previous = state.completed(key)
        if (previous != null) {
            // The command already ran. Its recorded result is repeated and nothing runs again.
            // The acknowledgement names the command of this delivery, so the control plane can
            // match it even when it gave the same logical command a new identifier.
            return NodeCommandActions(NodeObservations.ack(envelope.commandId, previous), null, null)
        }

        val outcome = when {
            isRegistration -> register(envelope)
            NodeCommandDecoder.isHeartbeat(envelope.type) -> NodeCommandOutcome(ok = true)
            else -> NodeCommandOutcome(
                ok = false,
                errorCode = NodeObservations.ERROR_UNSUPPORTED_CAPABILITY,
                errorMessage = NodeStatusText.MESSAGE_UNSUPPORTED,
            )
        }
        state.remember(key, outcome)
        val ackBody = NodeObservations.ack(envelope.commandId, outcome)

        if (!outcome.ok) {
            val notice = if (isRegistration) {
                NodeStatusText.REGISTRATION_REFUSED
            } else {
                NodeStatusText.UNSUPPORTED
            }
            return NodeCommandActions(ackBody, null, notice)
        }

        return when {
            isRegistration -> NodeCommandActions(ackBody, statusBody(), NodeStatusText.REGISTERED)
            NodeCommandDecoder.isHeartbeat(envelope.type) ->
                NodeCommandActions(ackBody, statusBody(), NodeStatusText.HEARTBEAT)
            else -> NodeCommandActions(ackBody, null, null)
        }
    }

    /**
     * Decides what the node does with a command that carries work.
     *
     * The common fields of the wire are checked here, because only this side knows the identity of
     * the node. A command of another node would move the work of the wrong node, so it is refused.
     * A command without an idempotency key cannot be recognised again, so it is refused as well.
     * The work of a node that did not register is work the control plane does not know about, so
     * it is refused before it reaches the runtime.
     *
     * The body of the work itself is checked by the worker runtime, which reads every field of it.
     */
    fun decideWork(envelope: NodeCommandEnvelope): NodeWorkDecision {
        if (!NodeCommandDecoder.carriesWork(envelope.type)) {
            return NodeWorkDecision.Refuse(
                NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_UNSUPPORTED_CAPABILITY,
                    errorMessage = NodeStatusText.MESSAGE_UNSUPPORTED,
                ),
            )
        }
        if (!state.registered()) {
            return NodeWorkDecision.Refuse(
                NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_NOT_REGISTERED,
                    errorMessage = NodeStatusText.MESSAGE_NOT_REGISTERED,
                ),
            )
        }
        val payload = envelope.payload
            ?: return NodeWorkDecision.Refuse(invalidWork())

        // The common fields of the wire are part of the body of the command, so they are read
        // there. They have to be there, and they have to name this node.
        val nodeId = NodeWorkerWire.nodeIdOf(payload)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return NodeWorkDecision.Refuse(invalidWork())
        if (nodeId != config.nodeId) {
            return NodeWorkDecision.Refuse(
                NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_IDENTITY_MISMATCH,
                    errorMessage = NodeObservations.MESSAGE_WORK_IDENTITY_MISMATCH,
                ),
            )
        }
        // The envelope and the body name the same command. Two different nodes or two different
        // keys would make the identity of the work unreadable, so such a command is refused.
        val envelopeNodeId = envelope.nodeId?.trim()?.takeIf { it.isNotEmpty() }
        if (envelopeNodeId != null && envelopeNodeId != nodeId) {
            return NodeWorkDecision.Refuse(
                NodeCommandOutcome(
                    ok = false,
                    errorCode = NodeObservations.ERROR_IDENTITY_MISMATCH,
                    errorMessage = NodeObservations.MESSAGE_WORK_IDENTITY_MISMATCH,
                ),
            )
        }
        val idempotencyKey = NodeWorkerWire.idempotencyKeyOf(payload)?.trim()?.takeIf { it.isNotEmpty() }
            ?: return NodeWorkDecision.Refuse(invalidWork())
        val envelopeKey = envelope.idempotencyKey?.trim()?.takeIf { it.isNotEmpty() }
        if (envelopeKey != null && envelopeKey != idempotencyKey) {
            return NodeWorkDecision.Refuse(invalidWork())
        }
        if (NodeCommandDecoder.isSessionCancel(envelope.type)) {
            // A stop names the session it ends, so a stop without a session is not a stop at all.
            val sessionId = NodeWorkerWire.cancelSessionIdOf(payload)?.trim()?.takeIf { it.isNotEmpty() }
            if (sessionId == null) return NodeWorkDecision.Refuse(invalidWork())
        }
        if (NodeCommandDecoder.isSessionInterrupt(envelope.type)) {
            // An interruption names the session whose turn is interrupted, so an interruption
            // without a session is not an interruption at all.
            val sessionId = NodeWorkerWire.sessionIdOf(payload)?.trim()?.takeIf { it.isNotEmpty() }
            if (sessionId == null) return NodeWorkDecision.Refuse(invalidWork())
            // The turn is optional. A turn that is not a number of the control plane is refused
            // here, so the runtime never has to guess which turn a command meant.
            if (NodeWorkerWire.interruptTurnOf(payload) is NodeTurnReference.Invalid) {
                return NodeWorkDecision.Refuse(invalidWork())
            }
        }
        if (NodeCommandDecoder.isSessionInspect(envelope.type)) {
            // An inspection names the session it reads, so an inspection without a session is not
            // an inspection at all.
            val sessionId = NodeWorkerWire.sessionIdOf(payload)?.trim()?.takeIf { it.isNotEmpty() }
            if (sessionId == null) return NodeWorkDecision.Refuse(invalidWork())
            // The router details are optional, but a body that carries them carries the literal
            // `true`. Any other value is refused here, so the node never guesses what the
            // control plane asked for.
            if (!NodeWorkerWire.inspectRouterDetailsOf(payload)) {
                return NodeWorkDecision.Refuse(invalidWork())
            }
        }
        if (NodeCommandDecoder.isSessionArchive(envelope.type)) {
            // An archive names the session it ends for good, so an archive without a session is
            // not an archive at all.
            val sessionId = NodeWorkerWire.sessionIdOf(payload)?.trim()?.takeIf { it.isNotEmpty() }
            if (sessionId == null) return NodeWorkDecision.Refuse(invalidWork())
        }
        if (NodeCommandDecoder.isPermissionSet(envelope.type)) {
            // A permission names the session it narrows, so a permission without a session is
            // not a permission at all.
            val sessionId = NodeWorkerWire.sessionIdOf(payload)?.trim()?.takeIf { it.isNotEmpty() }
            if (sessionId == null) return NodeWorkDecision.Refuse(invalidWork())
            // The mode of a permission has to be a mode of the protocol this node supports. A
            // mode this node does not know is refused here, so the node never records a
            // permission it cannot reason about and never widens a session.
            val permission = NodeWorkerWire.permissionOf(payload)?.trim()?.takeIf { it.isNotEmpty() }
            if (permission == null || !NodeWorkerPermission.isSupported(permission)) {
                return NodeWorkDecision.Refuse(
                    NodeCommandOutcome(
                        ok = false,
                        errorCode = NodeObservations.ERROR_PERMISSION_REFUSED,
                        errorMessage = NodeObservations.MESSAGE_PERMISSION_REFUSED,
                    ),
                )
            }
        }
        return NodeWorkDecision.Dispatch(
            NodeWorkerPlan(
                type = envelope.type,
                payload = payload,
                idempotencyKey = idempotencyKey,
            ),
        )
    }

    /**
     * A registration is only accepted when it names this node.
     *
     * The command carries the node it was issued for; a registration for a different node would
     * move the status of the wrong node, so it is refused.
     */
    private fun register(envelope: NodeCommandEnvelope): NodeCommandOutcome {
        val intended = envelope.nodeId
        if (intended != null && intended != config.nodeId) {
            return NodeCommandOutcome(
                ok = false,
                errorCode = NodeObservations.ERROR_IDENTITY_MISMATCH,
                errorMessage = NodeStatusText.MESSAGE_IDENTITY_MISMATCH,
            )
        }
        state.markRegistered()
        return NodeCommandOutcome(ok = true)
    }

    /**
     * The key a command is remembered under.
     *
     * A command is remembered under the idempotency key it arrived with, so the same logical
     * command is recognised again after a reconnect even when the control plane gives it a new
     * event id. A registration is remembered per lease, because every lease registers again.
     */
    private fun dedupKey(envelope: NodeCommandEnvelope, lease: String): String {
        val original = envelope.idempotencyKey?.takeIf { it.isNotBlank() } ?: envelope.commandId
        return if (NodeCommandDecoder.isRegister(envelope.type)) "register:$lease:$original" else original
    }

    /** The status of this node, with the next sequence number of the run. */
    private fun statusBody(): String = NodeObservations.status(
        nodeId = config.nodeId,
        seq = state.nextStatusSequence(),
        at = NodeProcess.now(),
        bootId = bootId,
        workerAvailable = workerAvailable,
        receiptStoreAvailable = receiptStoreAvailable,
    )

    /** The refusal of a command that does not carry the work it needs. */
    private fun invalidWork(): NodeCommandOutcome = NodeCommandOutcome(
        ok = false,
        errorCode = NodeObservations.ERROR_INVALID_WORK_COMMAND,
        errorMessage = NodeObservations.MESSAGE_INVALID_WORK,
    )
}
