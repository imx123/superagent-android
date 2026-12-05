package superagent.android.local

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.AgentThread
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnResult
import cc.noharry.agent.runtime.AgentRuntimeBuilder
import cc.noharry.agent.spi.HookContext
import cc.noharry.agent.spi.HookDecision
import cc.noharry.agent.spi.RuntimeHook
import cc.noharry.agent.spi.ToolSource
import cc.noharry.agent.spi.ToolUse
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.vfs.VfsFileSystem
import cc.noharry.agent.vfs.VfsPath
import cc.noharry.agent.vfs.VfsSourceResolver
import cc.noharry.agent.vfs.VfsWorkspaceManifest
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import superagent.android.policy.PolicyCapability
import superagent.android.policy.PolicyGate
import superagent.android.policy.PolicyLocalBridge
import superagent.android.policy.PolicySessionKey
import superagent.android.policy.PolicyWriteResult

@JvmInline
internal value class LocalTaskId(val value: String)

@JvmInline
internal value class LocalSessionId(val value: String)

internal data class LocalTask(val id: LocalTaskId, val sessionId: LocalSessionId)

internal class UnknownLocalSession : IllegalArgumentException("The local session does not exist")

/**
 * Process-local authority for local tasks. The UI calls grant/revoke using its selected session.
 *
 * The grant of a local task lives in the policy store of this device, so it is decided by the
 * store and not by a variable of the process. The runtime of a local task only ever reads the
 * policy: it holds the read only gate of the store and never a writer of it, so a local task
 * can never grant itself the tool and never revoke the tool of another local task.
 *
 * A task without a tool is a task that runs no backend tool at all. The controller of such a
 * task registers no tool with the runtime and its hook denies every backend call, so a task
 * without a tool can never reach a device operation. The behaviour of a task with a tool stays
 * exactly the same.
 */
internal class LocalTaskController(
    registeredTools: List<LocalTool>,
    private val policy: PolicyLocalBridge = PolicyLocalBridge.inMemory(),
) : AutoCloseable {
    constructor(tool: LocalTool?, policy: PolicyLocalBridge = PolicyLocalBridge.inMemory()) :
        this(listOfNotNull(tool), policy)

    private val tools = registeredTools.associateBy(LocalTool::qualifiedName).also {
        require(it.size == registeredTools.size) { "A local tool was registered more than once" }
    }
    private data class Session(
        val runtime: AgentRuntime,
        val thread: AgentThread,
    )

    private val lock = Any()
    private val sessions = mutableMapOf<LocalSessionId, Session>()
    private var closed = false

    /** True when the tasks of this controller carry a tool that may be granted. */
    val hasTool: Boolean get() = tools.isNotEmpty()

    fun createTask(model: ModelClient): LocalTask = synchronized(lock) {
        check(!closed) { "The local task controller is closed" }
        val task = LocalTask(LocalTaskId(UUID.randomUUID().toString()), LocalSessionId(UUID.randomUUID().toString()))
        val hook = LocalPolicyHook(task.sessionId, tools, policy.gate)
        val builder = AgentRuntimeBuilder.create().model(model)
        // A task without a tool registers no tool at all, so the runtime of the task cannot
        // call a backend tool even when the model asks for one.
        val prepared = tools.values.map { it.provider }.distinct().fold(builder) { next, provider -> next.tools(provider) }
        val runtime = prepared
            .virtualWorkspace(toolSchemaWorkspace())
            .hook(hook)
            .build()
        try {
            val thread = runtime.startThread(ThreadOptions(threadId = task.sessionId.value))
            sessions[task.sessionId] = Session(runtime, thread)
            task
        } catch (failure: Exception) {
            runtime.close()
            throw failure
        }
    }

    fun grant(sessionId: LocalSessionId) = setToolGrant(sessionId, true)

    fun revoke(sessionId: LocalSessionId) {
        try {
            setToolGrant(sessionId, false)
        } finally {
            closeGates()
        }
    }

    suspend fun run(sessionId: LocalSessionId, input: String): TurnResult {
        val thread = synchronized(lock) { session(sessionId).thread }
        return thread.run(input, TurnOptions(approvalPolicy = ApprovalPolicy.DENY_ALL))
    }

    override fun close() {
        val runtimes = synchronized(lock) {
            if (closed) return
            closed = true
            sessions.values.map { it.runtime }.also { sessions.clear() }
        }
        closeGates()
        runtimes.forEach { it.close() }
    }

    private fun closeGates() {
        tools.values.mapNotNull(LocalTool::gate).distinct().forEach { runCatching { it.close() } }
    }

    // Runtime v0.5.0 needs a VFS for its virtual tool-schema read. An empty mount table
    // exposes no host files, and registering it does not activate the disk-backed runtime stores.
    private fun toolSchemaWorkspace(): VfsFileSystem = VfsFileSystem(
        VfsWorkspaceManifest(
            schemaVersion = 1,
            vfsContractVersion = "1.0.0",
            bundleVersion = null,
            workspaceRoot = VfsPath("/"),
            mounts = emptyList(),
        ),
        VfsSourceResolver { null },
    )

    /**
     * Grants or revokes the tool of one local task.
     *
     * The session has to exist, so a grant of a session that this controller does not own is
     * refused. The change is written to the policy store of this device, so the grant of one
     * local task is never read for another one and the grant survives a restart of the app.
     */
    private fun setToolGrant(sessionId: LocalSessionId, granted: Boolean) {
        synchronized(lock) { session(sessionId) }
        check(tools.isNotEmpty()) { "The local task carries no tool that could be granted" }
        // A refusal during revocation must not prevent attempting to revoke the remaining tools.
        val results = tools.keys.map { policy.setToolGrant(sessionId.value, it, granted) }
        check(results.all { it is PolicyWriteResult.Recorded }) { "The local tool permission could not be saved" }
    }

    private fun session(sessionId: LocalSessionId): Session = sessions[sessionId] ?: throw UnknownLocalSession()
}

/**
 * The policy of the tools of a local task.
 *
 * The hook holds the read only gate of the policy store. It never holds a writer of the
 * store, so the runtime of a local task can never change the policy of a session: it can only
 * read the decision of the gate.
 *
 * A task without a tool has no qualified tool name, so no backend call of such a task is ever
 * granted. The internal operations of the runtime stay allowed, because they are the plumbing
 * of a turn and not a device operation.
 */
private class LocalPolicyHook(
    private val sessionId: LocalSessionId,
    private val tools: Map<String, LocalTool>,
    private val gate: PolicyGate,
) : RuntimeHook {
    private val schemaPaths = tools.keys.mapTo(mutableSetOf()) { "/mcp/tools/$it/schema.json" }

    override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision {
        if (context.sessionId != sessionId.value) return HookDecision.Deny(reason = "Unknown local session")

        // These two runtime operations only read a virtual tool schema and finish the turn.
        val internalOperation = when (call.source) {
            ToolSource.TERMINAL -> call.toolName == "finish"
            ToolSource.NATIVE_READ -> call.toolName == "read_file" && readsToolSchema(call.argumentsJson)
            else -> false
        }
        if (internalOperation) return HookDecision.Allow()
        val tool = if (call.source == ToolSource.BACKEND) tools[call.toolName] else null
        if (tool == null || !isToolGranted(tool.qualifiedName)) {
            return HookDecision.Deny(reason = "The local session has no grant for this tool")
        }
        // The device work happens here, right before the tool of the runtime runs, so the
        // permission of the operating system and the grant of the user are checked at the
        // moment of the call. The gate answers with a result or with a refusal and it never
        // throws into the runtime.
        try {
            tool.gate?.invoke(sessionId.value, call.argumentsJson)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            return HookDecision.Deny(reason = "The local tool could not verify or complete its request")
        }
        return HookDecision.Allow()
    }

    /**
     * True when the policy store allows the tool of this local task.
     *
     * The answer comes from the store, so a revoke that the user of this device made is
     * effective right away, even for a turn that is already running.
     */
    private fun isToolGranted(qualified: String): Boolean {
        val session = PolicySessionKey.localOrNull(sessionId.value) ?: return false
        return gate.decide(session, PolicyCapability.LOCAL_TOOL, qualified).allowed
    }

    /**
     * True when the read stays inside the virtual namespace of the tool schemas.
     *
     * A task with a tool reads the schema of exactly that tool. A task without a tool reads no
     * schema of a backend tool at all, so the read of any schema of the virtual namespace is
     * treated as the internal operation of the runtime.
     */
    private fun readsToolSchema(arguments: String): Boolean {
        val values = runCatching { Json.parseToJsonElement(arguments) as? JsonObject }.getOrNull()
        val path = (values?.get("path") as? JsonPrimitive)?.content ?: return false
        return if (schemaPaths.isEmpty()) path.startsWith("/mcp/tools/") && path.endsWith("/schema.json")
        else path in schemaPaths
    }
}
