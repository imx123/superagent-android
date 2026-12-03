package superagent.android.node

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import superagent.android.worker.AndroidWorkerEvent
import superagent.android.worker.AndroidWorkerInspection
import superagent.android.worker.AndroidWorkerRuntime

/**
 * The identifier of one streamed frame: `<serverEpoch>:<sequence>`.
 *
 * The epoch is an opaque token the control plane generates, for example a UUID. It carries no
 * order and no meaning for the node: two epochs are only the same epoch when their tokens are
 * the same text. The node never compares the epochs by size or by time.
 *
 * The sequence is a plain decimal number that stays inside the safe integer range of the
 * control plane, so it is compared as a number inside one epoch only.
 */
internal data class NodeEventId(val epoch: String, val sequence: Long) {
    override fun toString(): String = "$epoch:$sequence"

    companion object {
        /** The largest sequence the control plane can carry without losing precision. */
        const val MAX_SAFE_SEQUENCE = 9_007_199_254_740_991L

        /** The longest epoch token the node reads. */
        private const val MAX_EPOCH_LENGTH = 256

        /** Parses `<epoch>:<sequence>`. Returns null when the value is not a usable event id. */
        fun parse(raw: String): NodeEventId? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val separator = trimmed.indexOf(':')
            if (separator <= 0) return null
            val epoch = trimmed.substring(0, separator)
            val sequence = trimmed.substring(separator + 1)
            if (!isLegalEpoch(epoch)) return null
            val value = parseSequence(sequence) ?: return null
            return NodeEventId(epoch, value)
        }

        /**
         * Parses a resume cursor of the control plane.
         *
         * The cursor of a production control plane always names the epoch and the sequence, so a
         * bare number is not a cursor and is refused.
         */
        fun parseResume(raw: String): NodeEventId? = parse(raw)

        /**
         * True when the text names the epoch and the sequence of one frame.
         *
         * The epoch of a production control plane is an opaque token, for example a UUID, so it
         * carries more than the digits of a number. A text whose epoch is only a number is left
         * alone, because a time of the day or a ratio of the body reads the same way.
         */
        fun looksLikeEventId(text: String): Boolean {
            val eventId = parse(text) ?: return false
            return eventId.epoch.any { it !in '0'..'9' }
        }

        /**
         * An epoch is an opaque token of the control plane.
         *
         * A UUID of the control plane fits into this rule, and so does every other token it may
         * write. Only the empty text, a text that is too long and the characters that a header or
         * a line of the wire cannot carry are refused: the control characters and the space.
         */
        private fun isLegalEpoch(epoch: String): Boolean {
            if (epoch.isEmpty() || epoch.length > MAX_EPOCH_LENGTH) return false
            return epoch.all { it.code in 0x21..0x7E }
        }

        /**
         * A sequence is a plain decimal number.
         *
         * A sign, a decimal point, an exponent, an empty text and a leading zero are all refused,
         * because the control plane never writes them. A number beyond the safe integer range is
         * refused as well, so two nodes never read a different number from the same text.
         */
        private fun parseSequence(raw: String): Long? {
            if (raw.isEmpty()) return null
            if (!raw.all { it in '0'..'9' }) return null
            if (raw.length > 1 && raw[0] == '0') return null
            if (raw.length > 19) return null
            val value = raw.toLongOrNull() ?: return null
            if (value > MAX_SAFE_SEQUENCE) return null
            return value
        }
    }
}

/** One server sent event. */
internal data class NodeFrame(val event: String?, val id: String?, val data: String)

/** Raised when the stream violates the wire contract. Treated as a recoverable transport error. */
internal class NodeProtocolException(message: String) : java.io.IOException(message)

/**
 * A line oriented reader for the `text/event-stream` body.
 *
 * The reader is bounded on purpose: a frame larger than [maxFrameBytes] is refused instead of
 * being buffered, so a hostile or broken peer cannot grow the process heap.
 */
internal class NodeFrameReader(private val maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES) {
    private var eventName: String? = null
    private var frameId: String? = null
    private val data = StringBuilder()

    /** Feeds one line. Returns a frame when the line terminates an event, otherwise null. */
    fun accept(line: String): NodeFrame? {
        if (line.isEmpty()) {
            if (eventName == null && frameId == null && data.isEmpty()) return null
            val frame = NodeFrame(eventName, frameId, data.toString().removeSuffix("\n"))
            reset()
            return frame
        }
        if (line.startsWith(":")) return null
        val separator = line.indexOf(':')
        val field: String
        val value: String
        if (separator < 0) {
            field = line
            value = ""
        } else {
            field = line.substring(0, separator)
            value = line.substring(separator + 1).removePrefix(" ")
        }
        when (field) {
            "event" -> eventName = value
            "id" -> if (!value.contains(NULL_CHARACTER)) frameId = value
            "data" -> {
                data.append(value).append('\n')
                if (data.length > maxFrameBytes) {
                    throw NodeProtocolException("The command frame exceeds the accepted size")
                }
            }
        }
        return null
    }

    fun reset() {
        eventName = null
        frameId = null
        data.setLength(0)
    }

    companion object {
        const val DEFAULT_MAX_FRAME_BYTES = 64 * 1024

        /** The event stream specification forbids a NUL character inside an event id. */
        private val NULL_CHARACTER: Char = 0.toChar()
    }
}

/**
 * A decoded command envelope.
 *
 * Only the fields the node acts on are kept. The raw payload is deliberately dropped so that it
 * can never be logged or written to the wire again by accident.
 *
 * The one exception is a command that carries work for this node. Such a command keeps its whole
 * json body, because the worker runtime needs every field of it. The payload is therefore never
 * part of the printed form of the envelope, and it lives only in the memory of the run.
 */
internal data class NodeCommandEnvelope(
    val commandId: String,
    val type: String,
    val idempotencyKey: String?,
    val nodeId: String?,
    val registrationId: String?,
    /** The whole json body of a work command, or null for every other command. */
    val payload: JsonObject? = null,
) {
    /**
     * The printed form of the envelope.
     *
     * The payload of a work command can carry the material of a worker session, so it is never
     * printed. The envelope can therefore be put into a log line without leaking the work.
     */
    override fun toString(): String =
        "NodeCommandEnvelope(commandId=$commandId, type=$type, idempotencyKey=$idempotencyKey, " +
            "nodeId=$nodeId, registrationId=$registrationId, payload=${if (payload == null) "none" else "held"})"
}

/**
 * Decodes the command envelope carried by a `command` frame.
 *
 * The envelope of the control plane is read through a small set of field aliases, so a node keeps
 * working when the control plane renames a field of the envelope.
 */
internal object NodeCommandDecoder {
    const val TYPE_REGISTER = "node.register"
    const val TYPE_HEARTBEAT = "node.heartbeat"

    /**
     * The command that asks this node to become a worker for an assignment.
     *
     * The name is the one of the control plane. The body of such a command is kept whole, because
     * the worker runtime needs every field of it.
     */
    const val TYPE_WORKER_CREATE = "worker.create"

    /**
     * The command that asks this node to run one turn of a session.
     *
     * Like the creation of a worker, the body of the command is kept whole.
     */
    const val TYPE_SESSION_MESSAGE = "session.message"

    /**
     * The command that asks this node to stop a session it runs.
     *
     * The body of the command is kept whole, because the worker runtime reads the session of the
     * command out of it. The command names a session of this node, so it is a command that
     * carries work.
     */
    const val TYPE_SESSION_CANCEL = "session.cancel"

    /**
     * The command that asks this node to interrupt the turn that runs right now.
     *
     * The name is the one of the control plane. The body of the command is kept whole, because
     * the worker runtime reads the session and the turn of the command out of it. The command
     * names a session of this node, so it is a command that carries work.
     */
    const val TYPE_SESSION_INTERRUPT = "session.interrupt"

    /**
     * The command that asks this node to read the state of a session it runs.
     *
     * The name is the one of the control plane. The body of the command is kept whole, because
     * the command names the session it reads and the common fields of the wire are checked in
     * it. A read never changes anything, so the command never starts a session, never resumes
     * one and never stops one.
     */
    const val TYPE_SESSION_INSPECT = "session.inspect"

    /**
     * The command that asks this node to archive a session it runs.
     *
     * The archive ends the session for good: the worker of the session is stopped and the
     * session takes no message any more. The body of the command is kept whole, because the
     * worker runtime reads the session of the command out of it.
     */
    const val TYPE_SESSION_ARCHIVE = "session.archive"

    /**
     * The command that asks this node to narrow the permission of a session it runs.
     *
     * The permission of a session is the authority the control plane gave it, so the command may
     * only narrow it. The body of the command is kept whole, because the command names the
     * session it names and the mode it asks for.
     */
    const val TYPE_PERMISSION_SET = "permission.set"

    private val COMMAND_ID_NAMES = arrayOf("commandId", "command_id", "id")
    private val TYPE_NAMES = arrayOf("type", "commandType", "command_type", "kind", "name")
    private val IDEMPOTENCY_NAMES = arrayOf("idempotencyKey", "idempotency_key")
    private val NODE_ID_NAMES = arrayOf("nodeId", "node_id")
    private val REGISTRATION_ID_NAMES = arrayOf("registrationId", "registration_id", "leaseId", "lease_id")

    /** The places a field may live, outermost first. */
    private val NESTED_NAMES = arrayOf("payload", "data", "command", "args", "arguments")

    /**
     * Decodes an envelope that carries its own command id.
     *
     * The older shape of the wire put the command id inside the payload. It is still read, so a
     * control plane that speaks it keeps working.
     */
    fun decode(data: String): NodeCommandEnvelope? = decode(data, null)

    /**
     * Decodes an envelope, using the id of the frame as the command id.
     *
     * The current shape of the wire carries the command id in the id of the server sent event and
     * leaves the payload itself without one. The frame id is authoritative when it is given, so
     * the acknowledgement always names the frame the control plane can match.
     */
    fun decode(data: String, frameId: String?): NodeCommandEnvelope? {
        val root = runCatching { Json.parseToJsonElement(data) }.getOrNull() as? JsonObject ?: return null
        val scopes = ArrayList<JsonObject>(NESTED_NAMES.size + 1)
        scopes += root
        for (name in NESTED_NAMES) {
            val nested = root[name] as? JsonObject ?: continue
            scopes += nested
        }
        // The frame id of the server sent event is authoritative when it is known. The payload of
        // the current wire carries no command id of its own, so the id of the frame is the only
        // name the acknowledgement can use.
        val commandId = frameId?.trim()?.takeIf { it.isNotEmpty() }
            ?: firstText(scopes, COMMAND_ID_NAMES)
            ?: return null
        val type = firstText(scopes, TYPE_NAMES) ?: return null
        val normalized = type.trim().lowercase()
        return NodeCommandEnvelope(
            commandId = commandId,
            type = normalized,
            idempotencyKey = firstText(scopes, IDEMPOTENCY_NAMES),
            nodeId = firstText(scopes, NODE_ID_NAMES),
            registrationId = firstText(scopes, REGISTRATION_ID_NAMES),
            // Only the commands that carry work keep their body. Every other command drops it,
            // so a payload can never reach a log line or a durable place by accident.
            payload = if (carriesWork(normalized)) root else null,
        )
    }

    fun isRegister(type: String): Boolean = type == TYPE_REGISTER

    fun isHeartbeat(type: String): Boolean = type == TYPE_HEARTBEAT

    /** True for the command that asks this node to become a worker. */
    fun isWorkerCreate(type: String): Boolean = type == TYPE_WORKER_CREATE

    /** True for the command that asks this node to run one turn of a session. */
    fun isSessionMessage(type: String): Boolean = type == TYPE_SESSION_MESSAGE

    /** True for the command that asks this node to stop a session it runs. */
    fun isSessionCancel(type: String): Boolean = type == TYPE_SESSION_CANCEL

    /** True for the command that asks this node to interrupt the turn that runs right now. */
    fun isSessionInterrupt(type: String): Boolean = type == TYPE_SESSION_INTERRUPT

    /** True for the command that asks this node to read the state of a session it runs. */
    fun isSessionInspect(type: String): Boolean = type == TYPE_SESSION_INSPECT

    /** True for the command that asks this node to archive a session it runs. */
    fun isSessionArchive(type: String): Boolean = type == TYPE_SESSION_ARCHIVE

    /** True for the command that asks this node to narrow the permission of a session it runs. */
    fun isPermissionSet(type: String): Boolean = type == TYPE_PERMISSION_SET

    /**
     * True for a command whose body the worker runtime needs.
     *
     * The stop of a session carries work as well: the runtime owns the session and only it may
     * end it, so the body of the command has to reach it whole. The interruption of a turn names
     * a session and a turn of it, so its body has to reach the runtime as well. The inspection
     * names the session it reads, so its body has to reach the runtime as well. The archive names
     * the session it ends for good and the permission names the session it narrows, so both
     * keep their body as well.
     */
    fun carriesWork(type: String): Boolean =
        isWorkerCreate(type) ||
            isSessionMessage(type) ||
            isSessionCancel(type) ||
            isSessionInterrupt(type) ||
            isSessionInspect(type) ||
            isSessionArchive(type) ||
            isPermissionSet(type)

    private fun firstText(scopes: List<JsonObject>, names: Array<String>): String? {
        for (scope in scopes) {
            for (name in names) {
                val value = scope.textValue(name) ?: continue
                if (value.isNotEmpty()) return value
            }
        }
        return null
    }
}

/**
 * Reads a text field of a JSON object.
 *
 * A null value is not a text value, so it never becomes the empty string.
 */
private fun JsonObject.textValue(name: String): String? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (element is JsonNull) return null
    return element.content.trim()
}

/** The outcome of running one command. */
internal data class NodeCommandOutcome(
    val ok: Boolean,
    val errorCode: String? = null,
    val errorMessage: String? = null,
)

/** Builds the observation bodies that are posted back to the control plane. */
internal object NodeObservations {
    const val KIND_ACK = "ack"
    const val KIND_EVENT = "event"
    const val ERROR_UNSUPPORTED_CAPABILITY = "unsupported-capability"
    const val ERROR_NOT_REGISTERED = "not-registered"
    const val ERROR_IDENTITY_MISMATCH = "identity-mismatch"

    /** The reason a work command was refused before the worker runtime saw it. */
    const val ERROR_INVALID_WORK_COMMAND = "invalid-work-command"

    /**
     * The reason a stop was refused because the node could not confirm it.
     *
     * The node never claims a stop it cannot prove, so a stop that failed outside of the known
     * refusals of the worker is answered with this refusal.
     */
    const val ERROR_STOP_NOT_CONFIRMED = "stop-not-confirmed"

    /**
     * The reason an interruption was refused because the node could not confirm it.
     *
     * The node never claims an interruption it cannot prove, so an interruption that failed
     * outside of the known refusals of the worker is answered with this refusal.
     */
    const val ERROR_INTERRUPT_NOT_CONFIRMED = "interrupt-not-confirmed"

    /**
     * The reason an inspection was refused because the node could not read the session.
     *
     * The node never claims a state it could not read, so a read that failed outside of the
     * known refusals of the worker is answered with this refusal.
     */
    const val ERROR_INSPECT_NOT_CONFIRMED = "inspect-not-confirmed"

    /**
     * The reason an archive was refused because the node could not confirm it.
     *
     * The archive of a session writes a terminal receipt before it is confirmed, so an archive
     * that could not write its receipt is answered with this refusal. The node never claims an
     * archive it cannot deliver.
     */
    const val ERROR_ARCHIVE_NOT_CONFIRMED = "archive-not-confirmed"

    /**
     * The reason a permission was refused because the node may not narrow it that way.
     *
     * The remote policy may narrow the permission of a session, never widen it. A mode that is
     * not a mode of the protocol is refused with the same reason, because a mode this node does
     * not know can neither be narrowed nor compared.
     */
    const val ERROR_PERMISSION_REFUSED = "permission-refused"

    /**
     * The reason a permission was refused because the node does not know the permission of the
     * session.
     *
     * The node only narrows a permission it can measure against the authority of the session,
     * so a session whose permission is unknown here is refused instead of being changed.
     */
    const val ERROR_PERMISSION_NOT_CONFIRMED = "permission-not-confirmed"

    /**
     * The reason a command named a session this node does not own.
     *
     * The message never names the session, the ticket or the assignment.
     */
    const val MESSAGE_SESSION_NOT_OWNED = "The node does not own this session."

    /**
     * The message of a refused archive.
     *
     * The message never names the session, the file, the disk or the reason of the failure.
     */
    const val MESSAGE_ARCHIVE_NOT_CONFIRMED = "The archive of the session could not be confirmed."

    /**
     * The message of a refused permission.
     *
     * The message never names the session, the mode or the reason of the failure.
     */
    const val MESSAGE_PERMISSION_REFUSED = "The permission of the session was not changed."

    /**
     * The message of a permission the node could not read.
     *
     * The message never names the session, the mode or the reason of the failure.
     */
    const val MESSAGE_PERMISSION_NOT_CONFIRMED = "The permission of the session could not be read."

    /**
     * The message of a permission of a session that ended.
     *
     * The work of a session that ended is never resumed, so such a session takes no permission.
     */
    const val MESSAGE_SESSION_TERMINAL = "The session ended and takes no permission."

    /** The message of the refusal of a work command that does not carry its fields. */
    const val MESSAGE_INVALID_WORK = "The command does not carry the fields of the work it names."

    /** The message of the refusal of a work command that names another node. */
    const val MESSAGE_WORK_IDENTITY_MISMATCH = "The command names another node."

    /**
     * The message of the refusal of a work command that reached the generic path.
     *
     * The work commands are answered by the worker path of the client, so the generic path of the
     * node never answers one of them.
     */
    const val MESSAGE_WORK_ELSEWHERE = "The command is answered by the worker path of the node."

    /**
     * The message of a refused stop.
     *
     * The node refuses a stop it could not confirm, because it may not claim a terminal event it
     * cannot deliver. The message never names the file, the disk or the reason of the failure.
     */
    const val MESSAGE_STOP_NOT_CONFIRMED = "The stop of the session could not be confirmed."

    /**
     * The message of a refused interruption.
     *
     * The message never names the session, the turn or the reason of the failure.
     */
    const val MESSAGE_INTERRUPT_NOT_CONFIRMED = "The interruption of the turn could not be confirmed."

    /**
     * The message of a refused inspection.
     *
     * The message never names the session, the turn or the reason of the failure.
     */
    const val MESSAGE_INSPECT_NOT_CONFIRMED = "The state of the session could not be read."

    const val PROTOCOL_VERSION = 1
    const val BACKEND = "android"
    const val BACKEND_ID = "android-native"
    const val BACKEND_VERSION = "0.1.0"
    const val ROLE = "pm"

    /** The role of a node that runs the work of the control plane. */
    const val ROLE_WORKER = "worker"

    /** The event of the status of a worker session. */
    const val TYPE_SESSION_STATUS = "session.status"

    /**
     * The state of a session that this node really archived.
     *
     * The state is the one of the receipt of the control plane, so a reader of the wire reads
     * the same word in both places. A session that was archived is not stopped: the archive
     * ended it for good.
     */
    const val STATUS_ARCHIVED = "archived"

    /** The event of one fact of a worker session. */
    const val TYPE_SESSION_EVENT = "session.event"

    /** The event of the inspection of a worker session. */
    const val TYPE_SESSION_INSPECTED = "session.inspected"

    /**
     * The capabilities this node really has.
     *
     * The node accepts the two work commands of the control plane and the command that stops a
     * session of this node. Every other command, including the ones this node does not
     * implement at all, is refused with an honest reason, so the list never names a command the
     * node cannot answer.
     */
    private val CAPABILITIES = listOf(
        NodeCommandDecoder.TYPE_WORKER_CREATE,
        NodeCommandDecoder.TYPE_SESSION_MESSAGE,
        NodeCommandDecoder.TYPE_SESSION_CANCEL,
    )

    /**
     * The capability of the interruption of a turn.
     *
     * The interruption is only advertised when the Android Worker is really there. The node can
     * only interrupt a turn of a worker session when it owns a worker, so a node without one
     * never names this capability.
     */
    private const val CAPABILITY_SESSION_INTERRUPT = "turn-interrupt"

    /**
     * The capability of the inspection of a session.
     *
     * The inspection is only advertised when the Android Worker is really there. The node can
     * only read a session of a worker when it owns a worker, so a node without one never names
     * this capability.
     */
    private const val CAPABILITY_SESSION_INSPECT = "session-inspect"

    /** The acknowledgement of one command. */
    fun ack(commandId: String, outcome: NodeCommandOutcome): String {
        val body = NodeJsonWriter()
        body.put("kind", KIND_ACK)
        body.put("commandId", commandId)
        body.put("ok", outcome.ok)
        val code = outcome.errorCode
        val message = outcome.errorMessage
        if (!outcome.ok && code != null && message != null) {
            val error = NodeJsonWriter()
            error.put("code", code)
            error.put("message", message)
            body.put("error", error)
        }
        return body.build()
    }

    /** The status of the node, with the sequence number of the run. */
    fun status(
        nodeId: String,
        seq: Long,
        at: String,
        bootId: String,
        workerAvailable: Boolean = false,
        receiptStoreAvailable: Boolean = false,
    ): String {
        val status = NodeJsonWriter()
        status.put("nodeId", nodeId)
        status.put("backend", BACKEND)
        status.put("backendId", BACKEND_ID)
        status.put("version", BACKEND_VERSION)
        status.put("online", true)
        status.put("at", at)
        status.putRaw("capabilities", capabilities(workerAvailable, receiptStoreAvailable))
        status.put("bootId", bootId)

        val event = NodeJsonWriter()
        event.put("type", "node.status")
        event.put("protocolVersion", PROTOCOL_VERSION.toLong())
        event.put("nodeId", nodeId)
        event.put("sessionId", "")
        event.put("projectId", "")
        event.put("role", ROLE)
        event.put("seq", seq)
        event.put("at", at)
        event.put("status", status)

        val body = NodeJsonWriter()
        body.put("kind", KIND_EVENT)
        body.put("event", event)
        return body.build()
    }

    /**
     * The status of a worker session, as one observation.
     *
     * The session, the project and the assignment are the identity of the work, so they are
     * always part of the observation. The sequence number is the one of the node, so every
     * observation of the run carries a number of its own that never repeats and never goes back.
     */
    fun workerStatus(
        nodeId: String,
        sessionId: String,
        projectId: String,
        assignmentId: String,
        status: String,
        seq: Long,
        at: String,
    ): String {
        val event = NodeJsonWriter()
        event.put("type", TYPE_SESSION_STATUS)
        event.put("protocolVersion", PROTOCOL_VERSION.toLong())
        event.put("nodeId", nodeId)
        event.put("sessionId", sessionId)
        event.put("projectId", projectId)
        event.put("assignmentId", assignmentId)
        event.put("role", ROLE_WORKER)
        event.put("seq", seq)
        event.put("at", at)
        event.put("status", status)
        return eventBody(event)
    }

    /**
     * One fact of a worker session, as one observation.
     *
     * The data of the fact is written as it is, so nothing of it is lost on the way.
     */
    fun workerEvent(
        nodeId: String,
        sessionId: String,
        projectId: String,
        assignmentId: String,
        kind: String,
        data: JsonObject?,
        seq: Long,
        at: String,
    ): String {
        val event = NodeJsonWriter()
        event.put("type", TYPE_SESSION_EVENT)
        event.put("protocolVersion", PROTOCOL_VERSION.toLong())
        event.put("nodeId", nodeId)
        event.put("sessionId", sessionId)
        event.put("projectId", projectId)
        event.put("assignmentId", assignmentId)
        event.put("role", ROLE_WORKER)
        event.put("seq", seq)
        event.put("at", at)
        event.put("kind", kind)
        if (data != null) event.putRaw("data", data.toString())
        return eventBody(event)
    }

    /**
     * The inspection of a worker session, as one observation.
     *
     * The inspection is an ordinary event of the run: it carries the role of the worker and the
     * sequence number of the node, so the order of the published observations is the order of
     * their sequence numbers. The request id is the idempotency key of the command, so the
     * control plane can match the observation with the read it asked for.
     *
     * The state of the session is written as it is. A session that is absent carries no state at
     * all, so a reader never has to guess a state, a turn or a name of the backend.
     */
    fun sessionInspected(
        nodeId: String,
        requestId: String,
        inspection: AndroidWorkerInspection,
        seq: Long,
        at: String,
    ): String {
        val state = NodeJsonWriter()
        state.put("sessionId", inspection.sessionId)
        state.put("found", inspection.found)
        inspection.status?.let { state.put("status", it) }
        inspection.turn?.let { state.put("turn", it) }
        inspection.backendSessionId?.let { state.put("backendSessionId", it) }
        inspection.ready?.let { state.put("ready", it) }

        val event = NodeJsonWriter()
        event.put("protocolVersion", PROTOCOL_VERSION.toLong())
        event.put("nodeId", nodeId)
        event.put("sessionId", inspection.sessionId)
        event.put("projectId", inspection.projectId)
        inspection.assignmentId?.let { event.put("assignmentId", it) }
        event.put("role", ROLE_WORKER)
        event.put("seq", seq)
        event.put("at", at)
        event.put("type", TYPE_SESSION_INSPECTED)
        event.put("requestId", requestId)
        event.put("inspection", state)
        return eventBody(event)
    }

    /**
     * The capabilities of the node, as the json array the control plane reads.
     *
     * The interruption of a turn, the inspection of a session and the narrowing of a permission
     * are only named when the Android Worker is really there, because the node can only
     * interrupt a turn of a worker session, read a worker session and narrow the permission of
     * a worker session when it owns a worker.
     *
     * The archive of a session is only named when the node also owns a place for the receipts
     * of its sessions, because the archive writes its receipt before it is confirmed. A node
     * without that place never names this capability.
     *
     * The node names nothing it cannot do: it reviews no diff of a desktop workspace, it
     * resumes no session of a past run and it reports no evidence of a delivery, because it
     * does none of them.
     */
    fun capabilities(workerAvailable: Boolean = false, receiptStoreAvailable: Boolean = false): String {
        val names = ArrayList(CAPABILITIES)
        if (workerAvailable) {
            names += CAPABILITY_SESSION_INTERRUPT
            names += CAPABILITY_SESSION_INSPECT
            names += NodeCommandDecoder.TYPE_PERMISSION_SET
        }
        if (workerAvailable && receiptStoreAvailable) {
            names += NodeCommandDecoder.TYPE_SESSION_ARCHIVE
        }
        return names.joinToString(separator = ",", prefix = "[", postfix = "]") { NodeJsonWriter.quote(it) }
    }

    private fun eventBody(event: NodeJsonWriter): String {
        val body = NodeJsonWriter()
        body.put("kind", KIND_EVENT)
        body.put("event", event)
        return body.build()
    }
}

/**
 * The wire of the work commands of the control plane.
 *
 * The names of the fields are the ones of the control plane. They are read through a small set
 * of aliases, so the node keeps working when the control plane renames a field of the body.
 */
internal object NodeWorkerWire {
    /** The largest turn number the control plane can carry without losing precision. */
    private const val MAX_SAFE_TURN = 9_007_199_254_740_991L

    private val ASSIGNMENT_ID_NAMES = arrayOf("assignmentId", "assignment_id")
    private val PROJECT_ID_NAMES = arrayOf("projectId", "project_id")
    private val SESSION_ID_NAMES = arrayOf("sessionId", "session_id", "controlSessionId", "control_session_id")
    private val NODE_ID_NAMES = arrayOf("nodeId", "node_id")
    private val IDEMPOTENCY_KEY_NAMES = arrayOf("idempotencyKey", "idempotency_key")

    /** The names of the mode of the permission of a command. */
    private val PERMISSION_NAMES = arrayOf("permission")

    /**
     * The names of the text of a creation of a worker.
     *
     * The control plane greets the worker of an assignment with that text, so it is the text of
     * the work itself. The names of a system prompt are read as well, because a control plane
     * that carries the greeting as the instruction of the session names it that way.
     */
    private val GREETING_NAMES = arrayOf(
        "greeting",
        "greetingText",
        "greeting_text",
        "prompt",
        "instructions",
        "systemPrompt",
    )

    /** The names of the text of a message of a session. */
    private val MESSAGE_NAMES = arrayOf(
        "text",
        "content",
        "message",
        "prompt",
        "greeting",
        "greetingText",
        "greeting_text",
    )

    /** The places a field of a work command may live, outermost first. */
    private val NESTED_NAMES = arrayOf("payload", "data", "command", "args", "arguments")

    /** The assignment the work belongs to, or null when the body does not name one. */
    fun assignmentIdOf(payload: JsonObject): String? = firstText(payload, ASSIGNMENT_ID_NAMES)

    /**
     * The node the work command names, read from the body of the command.
     *
     * The common fields of the wire live at the top of the body of the command, so they are read
     * there and not in a nested object. A body without them does not name a node.
     */
    fun nodeIdOf(payload: JsonObject): String? = rootText(payload, NODE_ID_NAMES)

    /**
     * The idempotency key the work command carries, read from the body of the command.
     *
     * The key is what the work is remembered under, so it has to be in the body of the command.
     */
    fun idempotencyKeyOf(payload: JsonObject): String? = rootText(payload, IDEMPOTENCY_KEY_NAMES)

    /** The project the work belongs to, or null when the body does not name one. */
    fun projectIdOf(payload: JsonObject): String? = firstText(payload, PROJECT_ID_NAMES)

    /**
     * The session a command of a session names.
     *
     * A stop and an interruption name the session of the control plane they belong to, so the
     * name is read from the body of the command itself and not from a nested object, where it
     * would name something else.
     */
    fun sessionIdOf(payload: JsonObject): String? = rootText(payload, SESSION_ID_NAMES)

    /**
     * The session a stop of a session names.
     *
     * A stop names the session of the control plane that is to be ended, so the name is read
     * from the body of the command itself and not from a nested object, where it would name
     * something else.
     */
    fun cancelSessionIdOf(payload: JsonObject): String? = sessionIdOf(payload)

    /**
     * The permission a command names.
     *
     * The permission of a command is a mode of the protocol, so it is read from the body of the
     * command itself and not from a nested object, where it would name something else. The text
     * is bounded, so a hostile body cannot make it huge.
     */
    fun permissionOf(payload: JsonObject): String? =
        rootText(payload, PERMISSION_NAMES)?.takeIf { it.length <= NodeWorkerPermission.MAX_PERMISSION_LENGTH }

    /**
     * The permission of the role profile of a creation of a worker.
     *
     * The profile of the creation carries the authority of the session, so its permission is the
     * mode every later narrowing of the session is measured against.
     */
    fun profilePermissionOf(payload: JsonObject): String? {
        val profile = payload["profile"] as? JsonObject ?: return null
        return profile.textValue("permission")
            ?.takeIf { it.isNotEmpty() && it.length <= NodeWorkerPermission.MAX_PERMISSION_LENGTH }
    }

    /**
     * The turn an interruption of a turn names.
     *
     * The turn is optional. A command that names no turn interrupts the turn that runs right
     * now. A command that names a turn interrupts exactly that turn, so a turn that is not a
     * number of the control plane is refused instead of being read as another turn.
     */
    fun interruptTurnOf(payload: JsonObject): NodeTurnReference {
        val element = payload["turn"] ?: return NodeTurnReference.Absent
        val primitive = element as? JsonPrimitive ?: return NodeTurnReference.Invalid
        if (primitive is JsonNull || primitive.isString) return NodeTurnReference.Invalid
        val text = primitive.content
        if (text.isEmpty() || !text.all { it in '0'..'9' }) return NodeTurnReference.Invalid
        if (text.length > 1 && text[0] == '0') return NodeTurnReference.Invalid
        val value = text.toLongOrNull() ?: return NodeTurnReference.Invalid
        if (value <= 0L || value > MAX_SAFE_TURN) return NodeTurnReference.Invalid
        return NodeTurnReference.Turn(value)
    }

    /** The greeting of the work, or null when the body does not carry one. */
    fun workerGreetingOf(payload: JsonObject): String? = firstText(payload, GREETING_NAMES)

    /**
     * True when the body of an inspection carries the router details the wire allows.
     *
     * The flag is optional. A body that carries it carries the literal `true`, so a body that
     * carries anything else is refused instead of being read as a wish of the control plane.
     *
     * The details of the router themselves never travel in the answer of the node: the model and
     * the instructions of a worker belong to the work and never leave it.
     */
    fun inspectRouterDetailsOf(payload: JsonObject): Boolean {
        val element = payload["routerDetails"] ?: return true
        val primitive = element as? JsonPrimitive ?: return false
        if (primitive is JsonNull || primitive.isString) return false
        return primitive.content == "true"
    }

    /** The text of a message of a session, or null when the body does not carry one. */
    fun sessionMessageOf(payload: JsonObject): String? = firstText(payload, MESSAGE_NAMES)

    /**
     * The facts a report of the worker runtime turns into.
     *
     * A fact that names a state of the session is the status of the session, a fact that names a
     * kind is one event of the session. Only the states and the kinds of the wire are read, so a
     * fact of another vocabulary never reaches the control plane. A fact that names neither
     * carries nothing the control plane could use, so it is dropped.
     */
    fun observationsOf(fact: AndroidWorkerEvent): List<NodeWorkerObservation> {
        val observations = ArrayList<NodeWorkerObservation>(2)
        val status = fact.status?.trim()
        if (status == AndroidWorkerRuntime.STATUS_IDLE || status == AndroidWorkerRuntime.STATUS_RUNNING) {
            observations += NodeWorkerObservation(
                type = NodeObservations.TYPE_SESSION_STATUS,
                sessionId = fact.sessionId,
                projectId = fact.projectId,
                assignmentId = fact.assignmentId,
                status = status,
            )
        }
        val kind = fact.kind?.trim()
        if (kind == AndroidWorkerRuntime.KIND_TURN_START || kind == AndroidWorkerRuntime.KIND_TURN_END) {
            observations += NodeWorkerObservation(
                type = NodeObservations.TYPE_SESSION_EVENT,
                sessionId = fact.sessionId,
                projectId = fact.projectId,
                assignmentId = fact.assignmentId,
                kind = kind,
                data = fact.data,
            )
        }
        return observations
    }

    /** The body of a fact, as the observation it becomes. */
    private fun firstText(payload: JsonObject, names: Array<String>): String? {
        val scopes = ArrayList<JsonObject>(NESTED_NAMES.size + 1)
        scopes += payload
        for (name in NESTED_NAMES) {
            val nested = payload[name] as? JsonObject ?: continue
            scopes += nested
        }
        for (scope in scopes) {
            for (name in names) {
                val value = scope.textValue(name) ?: continue
                if (value.isNotEmpty()) return value
            }
        }
        return null
    }

    /** The text of a field of the body of the command itself, not of a nested object. */
    private fun rootText(payload: JsonObject, names: Array<String>): String? {
        for (name in names) {
            val value = payload.textValue(name) ?: continue
            if (value.isNotEmpty()) return value
        }
        return null
    }
}

/**
 * One observation of a worker session, before it gets its sequence number.
 *
 * The sequence number is added when the observation is put into the queue, so the order of the
 * observations is the order of the numbers.
 */
internal data class NodeWorkerObservation(
    val type: String,
    val sessionId: String,
    val projectId: String,
    val assignmentId: String,
    val status: String? = null,
    val kind: String? = null,
    val data: JsonObject? = null,
)

/**
 * The turn an interruption of a turn names.
 *
 * The turn is optional, so the three states are told apart: a command that names no turn
 * interrupts the turn that runs right now, a command that names a turn interrupts exactly that
 * turn, and a command that names something that is not a turn is refused.
 */
internal sealed class NodeTurnReference {
    /** The command names no turn. */
    data object Absent : NodeTurnReference()

    /** The command names this turn of the session. */
    data class Turn(val number: Long) : NodeTurnReference()

    /** The command names a turn that is not a number of the control plane. */
    data object Invalid : NodeTurnReference()
}

/** Reads the cursor the control plane asks the node to resume from. */
internal object NodeCursorError {
    const val CODE_CURSOR_GAP = "CURSOR_GAP"

    private val RESUME_NAMES = arrayOf("resumeFrom", "resumeFromCursor", "resumeCursor", "cursor")

    /**
     * Returns the requested resume cursor, or null when the body does not carry a usable one.
     *
     * A cursor of a production control plane names the epoch and the sequence of the place to
     * resume from, so a bare number is never a cursor.
     */
    fun resumeFrom(body: String?): String? {
        if (body.isNullOrBlank()) return null
        val root = runCatching { Json.parseToJsonElement(body) }.getOrNull()
        if (root == null) return body.trim().takeIf { NodeEventId.parseResume(it) != null }
        for (name in RESUME_NAMES) {
            val value = findText(root, name, 0) ?: continue
            if (NodeEventId.parseResume(value) != null) return value
        }
        // The name of the field is not known for certain, so any value that reads as a cursor is
        // accepted. A value that is not a cursor is never used, so a wrong guess cannot corrupt
        // the reading position.
        return findCursor(root, 0)
    }

    fun isCursorGap(body: String?): Boolean {
        if (body.isNullOrBlank()) return false
        val root = runCatching { Json.parseToJsonElement(body) }.getOrNull()
        if (root == null) return body.contains(CODE_CURSOR_GAP, ignoreCase = true)
        val code = findText(root, "code", 0)
        if (code != null && code.equals(CODE_CURSOR_GAP, ignoreCase = true)) return true
        return findText(root, "reason", 0)?.equals(CODE_CURSOR_GAP, ignoreCase = true) == true
    }

    private fun findText(element: JsonElement, name: String, depth: Int): String? {
        if (depth > 6) return null
        return when (element) {
            is JsonObject -> {
                val direct = element.textValue(name)
                if (!direct.isNullOrEmpty()) {
                    direct
                } else {
                    element.values.firstNotNullOfOrNull { findText(it, name, depth + 1) }
                }
            }
            is JsonArray -> element.firstNotNullOfOrNull { findText(it, name, depth + 1) }
            else -> null
        }
    }

    /** The first text anywhere in the body that reads as an event id. */
    private fun findCursor(element: JsonElement, depth: Int): String? {
        if (depth > 6) return null
        return when (element) {
            is JsonObject -> element.values.firstNotNullOfOrNull { findCursor(it, depth + 1) }
            is JsonArray -> element.firstNotNullOfOrNull { findCursor(it, depth + 1) }
            is JsonPrimitive -> {
                if (element is JsonNull) {
                    null
                } else {
                    val text = element.content.trim()
                    // Only a full event id is accepted here. A bare number, a time of the day or
                    // another number of the error body is too easy to confuse with a cursor.
                    text.takeIf { NodeEventId.looksLikeEventId(it) }
                }
            }
        }
    }
}
