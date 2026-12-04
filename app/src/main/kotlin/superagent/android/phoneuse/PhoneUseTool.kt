package superagent.android.phoneuse

import cc.noharry.agent.runtime.functionTools
import cc.noharry.agent.spi.ToolProvider
import java.util.ArrayDeque
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import superagent.android.policy.PhoneUseAction
import superagent.android.policy.PhoneUseRefusal
import superagent.android.policy.PolicySessionKey

/**
 * The two tools of the controlled phone use of a session.
 *
 * The tools are the only way a model reaches the engine, and they are not tools of every role:
 * a provider is built for one canonical session whose role profile names them, and the policy
 * store of this device has to allow the tool scope of that session. A role that does not name
 * them never sees them.
 *
 * The tools follow the shape of the function tools of this repository: the arguments of a call
 * are read by the hook of the session before the call is allowed, the call is only allowed when
 * the arguments are usable, and the handler of the tool then really runs the request and answers
 * what really happened. A handler that runs without a prepared request in front of it refuses,
 * so nothing is ever answered as if it had happened.
 *
 * The tools never claim more than the platform really did. An observation that was refused, an
 * action the platform did not perform and a service that is not bound are all answered as what
 * they are. A tool can never grant a permission, can never open the settings of the device and
 * can never say that the user of this device pressed something.
 */
internal object PhoneUseTool {

    /** The name of the provider of the tools of the phone use. */
    const val PROVIDER_NAME = "phoneuse"

    /** The name of the tool that observes a window, without its provider. */
    const val TOOL_OBSERVE = "phone_observe"

    /** The name of the tool that acts on an observation, without its provider. */
    const val TOOL_ACT = "phone_act"

    /** The name of the tool that observes a window, as the runtime names it. */
    const val QUALIFIED_OBSERVE = "mcp__phoneuse__phone_observe"

    /** The name of the tool that acts on an observation, as the runtime names it. */
    const val QUALIFIED_ACT = "mcp__phoneuse__phone_act"

    val QUALIFIED_TOOLS = setOf(QUALIFIED_OBSERVE, QUALIFIED_ACT)

    /** The text the model reads about the tool that observes a window. */
    const val DESCRIPTION_OBSERVE =
        "Read the structure of the window of one app of this device. The argument is a json " +
            "object with the field \"package\", the package name of the app. The answer is " +
            "either a refusal with its code, or the bounded structure of the window with a " +
            "one time \"observationId\". The structure carries the class, the resource, the " +
            "flags and the bounds of the nodes and never their text. The app has to be in " +
            "front of the user and the session has to be allowed to use it."

    /** The text the model reads about the tool that acts on an observation. */
    const val DESCRIPTION_ACT =
        "Act once on an observation of this device. The arguments are a json object with the " +
            "field \"observationId\" of an observation of this very session, the field " +
            "\"action\" (\"scroll-forward\", \"scroll-backward\" or \"click\") and, for a " +
            "click, the field \"resourceId\" with the exact resource of the target, for example " +
            "\"com.example.app:id/ok\". An observation can be used once. A click needs the " +
            "user of this device to have allowed that exact resource on the phone, so a click " +
            "that was not allowed is refused and waits for the user. The answer says what the " +
            "platform really did and whether the target is still in front of the user."

    private const val SCHEMA_OBSERVE =
        """{"type":"object","required":["package"],"additionalProperties":false,"properties":{"package":{"type":"string"}}}"""

    private const val SCHEMA_ACT =
        """{"type":"object","required":["observationId","action"],"additionalProperties":false,"properties":{"observationId":{"type":"string"},"action":{"enum":["scroll-forward","scroll-backward","click"]},"resourceId":{"type":"string"}}}"""

    /** The answer of a tool that runs without a prepared request in front of it. */
    const val RESULT_NOT_PREPARED = """{"status":"refused","reason":"not-prepared"}"""

    /** The answer of a tool whose scope the policy of this device does not allow any more. */
    const val RESULT_TOOL_SCOPE = """{"status":"refused","reason":"tool-scope"}"""

    /** The answer of a tool while the accessibility service of this device is not bound. */
    const val RESULT_UNAVAILABLE = """{"status":"unavailable","reason":"service-not-bound"}"""

    /** True when a call of the runtime is a call of the tool that observes a window. */
    fun isObserveCall(toolName: String): Boolean =
        toolName == TOOL_OBSERVE || toolName == QUALIFIED_OBSERVE

    /** True when a call of the runtime is a call of the tool that acts on an observation. */
    fun isActCall(toolName: String): Boolean =
        toolName == TOOL_ACT || toolName == QUALIFIED_ACT

    /** True when a call of the runtime is a call of one of the two tools. */
    fun isCall(toolName: String): Boolean = isObserveCall(toolName) || isActCall(toolName)

    /**
     * The qualified name a call of the runtime is decided under, or null when the call is no
     * call of the phone use.
     *
     * The runtime names a tool with the name of its provider in front of it, so the policy of
     * this device is read with the qualified name whatever name the runtime gave to the call.
     */
    fun qualifiedNameOf(toolName: String): String? = when {
        isObserveCall(toolName) -> QUALIFIED_OBSERVE
        isActCall(toolName) -> QUALIFIED_ACT
        else -> null
    }

    /**
     * The provider of the two tools of one canonical session.
     *
     * The provider is built for one gate of one session, so a tool of a session can never be
     * used by another session: the id of the session is closed over in the gate and it is never
     * read from the arguments of the model.
     */
    fun provider(gate: PhoneUseToolGate, allowed: Set<String>): ToolProvider = functionTools(PROVIDER_NAME) {
        if (QUALIFIED_OBSERVE in allowed) tool(TOOL_OBSERVE, DESCRIPTION_OBSERVE, SCHEMA_OBSERVE, readOnly = true) {
            gate.takeObserveResult()
        }
        if (QUALIFIED_ACT in allowed) tool(TOOL_ACT, DESCRIPTION_ACT, SCHEMA_ACT, readOnly = false) {
            gate.takeActResult()
        }
    }

    /** The arguments of a call, or null when they are not a json object. */
    internal fun parse(argumentsJson: String): JsonObject? = try {
        Json.parseToJsonElement(argumentsJson) as? JsonObject
    } catch (failure: Exception) {
        null
    }
}

/** The text of a field of the arguments, or null when the field carries something else. */
internal fun JsonObject.text(name: String): String? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (!element.isString) return null
    return element.content.trim().takeIf { it.isNotEmpty() }
}

/** The answer of the gate of the phone use to one call the hook looked at. */
internal data class PhoneUseToolCapture(
    /** True when the call may run. */
    val queued: Boolean,
    /** The key of the invocation the request belongs to, when the call may run. */
    val invocation: String?,
    /** The reason why the call may not run. It names no session and no target. */
    val reason: String,
) {
    companion object {
        /** The call may run. */
        fun queued(invocation: String): PhoneUseToolCapture = PhoneUseToolCapture(true, invocation, "")

        /** The call may not run. */
        fun refused(reason: String): PhoneUseToolCapture = PhoneUseToolCapture(false, null, reason)
    }
}

/**
 * The gate of the tools of the phone use of one canonical session.
 *
 * The gate is the only place where a request of the phone use becomes a call of the engine. The
 * hook of the session hands the arguments of a call to [capture] before the call is allowed, and
 * the tool of the runtime then really runs the request through [takeObserveResult] or
 * [takeActResult].
 *
 * The gate knows the canonical identity of its own session and nothing else: the session is
 * never read from the arguments of the model. The scope of the tool is read again when the
 * request really runs, so an allow that was withdrawn between the call and the run stops the
 * request.
 */
internal class PhoneUseToolGate(
    /** The canonical session id of the control plane this gate belongs to. */
    private val sessionId: String,
    private val allowedTools: Set<String>,
) {

    /** One request that waits for the tool of the runtime. */
    private class Prepared(val invocation: String, val arguments: JsonObject)

    private val lock = Any()
    private val observations = ArrayDeque<Prepared>()
    private val actions = ArrayDeque<Prepared>()

    /**
     * Reads the arguments of one call and keeps them for the tool that is about to run.
     *
     * The call is only kept when the policy of this device allows the tool scope of this
     * session and when the arguments are usable. Nothing is read from the screen and nothing is
     * driven here.
     */
    fun capture(toolName: String, argumentsJson: String, invocation: String): PhoneUseToolCapture {
        val qualified = PhoneUseTool.qualifiedNameOf(toolName)
            ?: return PhoneUseToolCapture.refused("not-a-phone-use-tool")
        if (qualified !in allowedTools) return PhoneUseToolCapture.refused("tool-scope")
        if (!PhoneUseHost.toolAllowed(sessionId, qualified)) {
            return PhoneUseToolCapture.refused("tool-scope")
        }
        val arguments = PhoneUseTool.parse(argumentsJson)
            ?: return PhoneUseToolCapture.refused("invalid-arguments")
        if (PhoneUseTool.isObserveCall(toolName)) {
            if (arguments.keys != setOf("package") || arguments.text("package") == null) {
                return PhoneUseToolCapture.refused("invalid-arguments")
            }
            remember(observations, Prepared(invocation, arguments))
            return PhoneUseToolCapture.queued(invocation)
        }
        val name = arguments.text("action")
        if (arguments.keys.any { it != "observationId" && it != "action" && it != "resourceId" }) {
            return PhoneUseToolCapture.refused("invalid-arguments")
        }
        if (arguments.text("observationId") == null || name == null) {
            return PhoneUseToolCapture.refused("invalid-arguments")
        }
        if (name !in setOf("scroll-forward", "scroll-backward", "click")) {
            return PhoneUseToolCapture.refused("invalid-arguments")
        }
        if (name == "click" && arguments.text("resourceId") == null) {
            return PhoneUseToolCapture.refused("invalid-arguments")
        }
        remember(actions, Prepared(invocation, arguments))
        return PhoneUseToolCapture.queued(invocation)
    }

    /** Runs the observation the tool of the runtime is about to answer. */
    fun takeObserveResult(): String {
        val prepared = synchronized(lock) { observations.pollFirst() } ?: return PhoneUseTool.RESULT_NOT_PREPARED
        if (!PhoneUseHost.toolAllowed(sessionId, PhoneUseTool.QUALIFIED_OBSERVE)) {
            return PhoneUseTool.RESULT_TOOL_SCOPE
        }
        val session = PolicySessionKey.canonicalOrNull(sessionId) ?: return PhoneUseTool.RESULT_NOT_PREPARED
        val engine = PhoneUseHost.engine() ?: return PhoneUseTool.RESULT_UNAVAILABLE
        val result = engine.observe(session, prepared.arguments.text("package") ?: return invalidArguments())
        PhoneUseHost.record("observe:" + (result.refusal?.wire ?: result.outcome.name.lowercase()))
        val observation = result.observation ?: return refused(result.refusal, result.outcome)
        return JsonObject(
            linkedMapOf(
                "status" to JsonPrimitive("observed"),
                "observationId" to JsonPrimitive(observation.id),
                "windowId" to JsonPrimitive(observation.windowId),
                "bounds" to JsonObject(
                    linkedMapOf(
                        "left" to JsonPrimitive(observation.bounds.left),
                        "top" to JsonPrimitive(observation.bounds.top),
                        "right" to JsonPrimitive(observation.bounds.right),
                        "bottom" to JsonPrimitive(observation.bounds.bottom),
                    ),
                ),
                "nodes" to JsonArray(observation.nodes.map { node ->
                    JsonObject(
                        linkedMapOf(
                            "depth" to JsonPrimitive(node.depth),
                            "className" to (node.className?.let { JsonPrimitive(it) } ?: JsonNull),
                            "resourceId" to (node.resourceId?.let { JsonPrimitive(it) } ?: JsonNull),
                            "clickable" to JsonPrimitive(node.clickable),
                            "scrollable" to JsonPrimitive(node.scrollable),
                            "visible" to JsonPrimitive(node.visible),
                            "childCount" to JsonPrimitive(node.childCount),
                        ),
                    )
                }),
            ),
        ).toString()
    }

    /** Runs the action the tool of the runtime is about to answer. */
    fun takeActResult(): String {
        val prepared = synchronized(lock) { actions.pollFirst() } ?: return PhoneUseTool.RESULT_NOT_PREPARED
        if (!PhoneUseHost.toolAllowed(sessionId, PhoneUseTool.QUALIFIED_ACT)) {
            return PhoneUseTool.RESULT_TOOL_SCOPE
        }
        val session = PolicySessionKey.canonicalOrNull(sessionId) ?: return PhoneUseTool.RESULT_NOT_PREPARED
        val observationId = prepared.arguments.text("observationId") ?: return invalidArguments()
        val action: PhoneUseAction = when (prepared.arguments.text("action")) {
            "scroll-forward" -> PhoneUseAction.ScrollWindow(forward = true)
            "scroll-backward" -> PhoneUseAction.ScrollWindow(forward = false)
            "click" -> PhoneUseAction.ClickResource(
                prepared.arguments.text("resourceId") ?: return invalidArguments(),
            )
            else -> return invalidArguments()
        }
        val engine = PhoneUseHost.engine() ?: return PhoneUseTool.RESULT_UNAVAILABLE
        val result = engine.act(session, observationId, action)
        PhoneUseHost.record("act:" + (result.refusal?.wire ?: result.outcome.name.lowercase()))
        val body = linkedMapOf<String, JsonElement>(
            "status" to JsonPrimitive(
                when (result.outcome) {
                    PhoneUseOutcome.PERFORMED -> "performed"
                    PhoneUseOutcome.NOT_PERFORMED -> "not-performed"
                    PhoneUseOutcome.SERVICE_UNAVAILABLE -> "unavailable"
                    else -> "refused"
                },
            ),
            "performed" to JsonPrimitive(result.performed),
            "verified" to JsonPrimitive(result.verified),
        )
        result.refusal?.let { body["reason"] = JsonPrimitive(it.wire) }
        result.verifyRefusal?.let { body["verifyReason"] = JsonPrimitive(it.wire) }
        result.drive?.let { body["drive"] = JsonPrimitive(it.name.lowercase()) }
        result.pendingRequestId?.let { body["pendingRequestId"] = JsonPrimitive(it) }
        return JsonObject(body).toString()
    }

    /** Keeps one request, and drops the oldest one when too many wait. */
    private fun remember(queue: ArrayDeque<Prepared>, prepared: Prepared) {
        synchronized(lock) {
            while (queue.size >= MAX_PENDING) {
                queue.pollFirst()
            }
            queue.addLast(prepared)
        }
    }

    private fun invalidArguments(): String = """{"status":"refused","reason":"invalid-arguments"}"""

    private fun refused(refusal: PhoneUseRefusal?, outcome: PhoneUseOutcome): String {
        if (outcome == PhoneUseOutcome.SERVICE_UNAVAILABLE) return PhoneUseTool.RESULT_UNAVAILABLE
        return """{"status":"refused","reason":"${refusal?.wire ?: "unknown"}"}"""
    }

    private companion object {
        /** The largest number of requests that wait for one tool. */
        const val MAX_PENDING = 8
    }
}
