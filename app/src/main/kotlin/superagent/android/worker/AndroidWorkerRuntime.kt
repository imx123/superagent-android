package superagent.android.worker

import cc.noharry.agent.AgentRuntime
import cc.noharry.agent.AgentThread
import cc.noharry.agent.ApprovalPolicy
import cc.noharry.agent.ThreadOptions
import cc.noharry.agent.TurnOptions
import cc.noharry.agent.TurnResult
import cc.noharry.agent.TurnStatus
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import superagent.android.node.NodeCommandOutcome
import superagent.android.node.NodeWorkerArchiveBridge
import superagent.android.node.NodeWorkerPermission
import superagent.android.node.NodeWorkerPermissionBridge
import superagent.android.phoneuse.PhoneUseHost
import superagent.android.phoneuse.PhoneUseTool
import superagent.android.phoneuse.PhoneUseToolGate

/**
 * One observation of the worker.
 *
 * The session, the project and the assignment are the canonical identifiers of the control
 * plane. They are carried by every observation, so a reader never has to guess which session
 * an observation belongs to.
 */
internal data class AndroidWorkerEvent(
    /** The canonical session id of the control plane. */
    val sessionId: String,
    /** The canonical project id of the control plane. It may be empty for a standalone session. */
    val projectId: String,
    /** The canonical assignment id of the control plane. */
    val assignmentId: String,
    /** The state of the session, or null when the observation does not change the state. */
    val status: String? = null,
    /** The kind of the observation, or null when the observation only carries a state. */
    val kind: String? = null,
    /** The body of the observation, or null when the observation carries no body. */
    val data: JsonObject? = null,
)

/**
 * The state of one session of this worker, as a read sees it.
 *
 * The read reports what this worker really knows about a session and nothing else: the binding
 * of the session, the state it is in, the turn it runs and the name the backend knows it by. A
 * session that this worker does not own is reported as absent, and an absent session carries no
 * project, no assignment and no state, so a reader never has to guess them.
 *
 * The read never changes anything. It never starts a session, never resumes one and never stops
 * one, so a read can never move the work of the control plane.
 */
internal data class AndroidWorkerInspection(
    /** The canonical session id of the control plane. */
    val sessionId: String,
    /** True when this worker really owns the session. */
    val found: Boolean,
    /** The canonical project id of the control plane. It is empty when the session is absent. */
    val projectId: String = "",
    /** The canonical assignment id of the control plane. It is null when the session is absent. */
    val assignmentId: String? = null,
    /** The state of the session. It is null when the session is absent. */
    val status: String? = null,
    /** The number of the turn of the session. It is null when no turn of it ran yet. */
    val turn: Long? = null,
    /** The name the backend knows the session by. It is null when the thread of the session is gone. */
    val backendSessionId: String? = null,
    /** True when the session can take work. It is null when the session is absent. */
    val ready: Boolean? = null,
)

/**
 * The binding of a session that was stopped on this worker.
 *
 * The binding is read from the session of this worker and never from the request of a stop,
 * so a stop can never name another session than the one it stops. The two epochs are the
 * generations of the session at the moment of the stop, so the record of the stop is bound to
 * the assignment and to the lifecycle it stopped.
 */
internal data class AndroidWorkerStopped(
    /** The canonical session id of the control plane. */
    val sessionId: String,
    /** The canonical project id of the control plane. It may be empty for a standalone session. */
    val projectId: String,
    /** The canonical assignment id of the control plane. */
    val assignmentId: String,
    /** The canonical ticket id of the control plane. */
    val ticketId: String,
    /** The epoch of the assignment the stop was made in. */
    val assignmentEpoch: Long,
    /** The epoch of the lifecycle of the session the stop was made in. */
    val sessionLifecycleEpoch: Long,
)

/**
 * The canonical worker of the Android node.
 *
 * The worker owns the runtime of a session. `worker.create` builds a real runtime of the
 * `cc.noharry:agent-runtime` with the model that is configured on this device, binds it to the
 * canonical session of the control plane and only acknowledges when the runtime and its thread
 * exist. `session.message` queues a message of the session and the turns of the session run one
 * after the other.
 *
 * The commands of the control plane are read exactly as they are sent. `worker.create` carries
 * the backend, the session, the project, the assignment, the ticket, the workspace of the
 * control plane, the generations, the role profile, the session token and the prompt.
 * `session.message` carries the session, the text, and optionally the ids of the inputs and the
 * route of the router. Everything a message does not carry is inherited from the binding of the
 * session that was registered by a creation, so a message never names an authority of its own.
 *
 * The worker never invents a canonical value. A command that does not carry the authority of
 * this slice, a session that is not known, a generation that does not match the binding of the
 * session and a model that is not configured on this device are all refused with a sanitized
 * refusal. Nothing of the route of the model and nothing of a credential ever leaves this class.
 *
 * The worker is independent of the local task controller. It owns its own runtimes, its own
 * threads and its own identifiers, and closing it never touches a local task.
 */
internal class AndroidWorkerRuntime(
    /**
     * The model client of the device for a logical provider and a logical model.
     *
     * The result is null whenever the pair is not configured on this device, so the worker never
     * talks to an endpoint that was not provisioned here.
     */
    private val resolveModel: (provider: String?, model: String?) -> ModelClient?,
) : AutoCloseable, NodeWorkerArchiveBridge, NodeWorkerPermissionBridge {

    /**
     * The contract of the worker.
     *
     * The names, the roles and the limits of the commands of this slice live here, so the
     * commands, the sessions and the checks of the worker all read the same names.
     */
    companion object {
        /** The command that creates the runtime of a session. */
        const val TYPE_WORKER_CREATE = "worker.create"

        /** The command that queues a message of a session. */
        const val TYPE_SESSION_MESSAGE = "session.message"

        /**
         * The command that interrupts the turn that runs right now in a session.
         *
         * The interruption is not the stop of a session: the session keeps its queue, its
         * binding and its later turns, and only the turn that runs right now is ended.
         */

        /** The backend this worker is the implementation of. */
        const val BACKEND_ID = "android-native"

        /** The largest accepted length of the tier of a role profile. */
        const val MAX_TIER_LENGTH = 64

        /** The largest number of queued messages of one session. */
        const val MAX_QUEUED_MESSAGES = 8

        /** The largest accepted worker prompt. The runtime refuses a larger system prompt. */
        const val MAX_PROMPT_LENGTH = 16 * 1024

        /** The largest accepted message text. */
        const val MAX_TEXT_LENGTH = 32 * 1024

        /** The largest accepted number of input ids of one message. */
        const val MAX_INPUT_IDS = 64

        /** The largest accepted number of tools of a role profile. */
        const val MAX_TOOLS = 128

        /** The largest accepted length of an identifier of the control plane. */
        const val MAX_ID_LENGTH = 512

        /** The largest accepted length of the opaque session token. */
        const val MAX_TOKEN_LENGTH = 8 * 1024

        /** The largest accepted number of remembered commands. */
        const val MAX_REMEMBERED_COMMANDS = 512

        /** The largest safe integer of the control plane. */
        const val MAX_SAFE_INTEGER = 9007199254740991L

        /** The state of a session that is not running a turn. */
        const val STATUS_IDLE = "idle"

        /** The state of a session that runs a turn. */
        const val STATUS_RUNNING = "running"

        /**
         * The state of a session whose stop was admitted but is not durable yet.
         *
         * The stop of a session is only terminal when its receipt was written durably. Before
         * that the session is stopping, so a read never claims a terminal state it cannot prove.
         */
        const val STATUS_STOPPING = "stopping"

        /** The state of a session whose stop was written durably. */
        const val STATUS_STOPPED = "stopped"

        /** The kind of the observation that announces the start of a turn. */
        const val KIND_TURN_START = "turn-start"

        /** The kind of the observation that announces the end of a turn. */
        const val KIND_TURN_END = "turn-end"

        /** The state of a turn that finished well. */
        const val TURN_COMPLETED = "completed"

        /** The state of a turn that did not finish. */
        const val TURN_ERROR = "error"

        /** The state of a turn that was cancelled. */
        const val TURN_INTERRUPTED = "interrupted"

        /** The refusal of a command whose payload is malformed or incomplete. */
        const val ERROR_INVALID_PAYLOAD = "invalid-payload"

        /** The refusal of a command that names another backend. */
        const val ERROR_BACKEND_MISMATCH = "backend-mismatch"

        /** The refusal of a command that reuses an identity with another binding. */
        const val ERROR_IDENTITY_CONFLICT = "identity-conflict"

        /** The refusal of a command whose generations do not match the binding of the session. */
        const val ERROR_GENERATION_MISMATCH = "generation-mismatch"

        /** The refusal of a command that names a session this worker does not own. */
        const val ERROR_UNKNOWN_SESSION = "unknown-session"

        /** The refusal of a command that asks for a model that is not configured on this device. */
        const val ERROR_MODEL_UNAVAILABLE = "model-unavailable"

        /** The refusal of a command that wants to change the model of a running session. */
        const val ERROR_MODEL_CHANGE_REFUSED = "model-change-refused"

        /** The refusal of a command that arrives while the queue of the session is full. */
        const val ERROR_ADMISSION_REJECTED = "admission-rejected"

        /** The refusal of a command that reuses an idempotency key with another payload. */
        const val ERROR_IDEMPOTENCY_CONFLICT = "idempotency-conflict"

        /** The refusal of a command that names a session that was stopped on this worker. */
        const val ERROR_SESSION_STOPPED = "session-stopped"

        /** The refusal of a stop whose turn did not cease in time. */
        const val ERROR_STOP_NOT_CONFIRMED = "stop-not-confirmed"

        /** The refusal of a stop that could not be saved durably. */
        const val ERROR_STOP_NOT_SAVED = "stop-not-saved"

        /** The refusal of an interruption of a session that runs no turn. */
        const val ERROR_NO_ACTIVE_TURN = "no-active-turn"

        /** The refusal of an interruption that names another turn than the one that runs. */
        const val ERROR_TURN_MISMATCH = "turn-mismatch"

        /** The refusal of an interruption whose turn did not cease in time. */
        const val ERROR_INTERRUPT_NOT_CONFIRMED = "interrupt-not-confirmed"

        /** The largest time a stop waits for the interrupt of a thread to be delivered. */
        const val STOP_INTERRUPT_TIMEOUT_MS = 2_000L

        /** The largest time a stop waits for the turn of the session to cease. */
        const val STOP_CONFIRM_TIMEOUT_MS = 10_000L

        /**
         * The namespace of the idempotency keys of the stops.
         *
         * The namespace is separate from the namespace of the creations and of the messages, so
         * a stop never collides with another command that carries the same key.
         */
        const val STOP_IDEMPOTENCY_NAMESPACE = "session.stop"

        /**
         * The namespace of the idempotency keys of the interruptions.
         *
         * The namespace is separate from the namespace of the stops, so an interruption never
         * collides with a stop that carries the same key.
         */
        const val INTERRUPT_IDEMPOTENCY_NAMESPACE = "session.interrupt"

        /** The largest time an interruption waits for the turn of the session to cease. */
        const val INTERRUPT_CONFIRM_TIMEOUT_MS = 10_000L

    }

    /** The lock of every mutable field of the worker. */
    private val lock = Any()

    /** The sessions of this worker, by the canonical session id of the control plane. */
    private val sessions = mutableMapOf<String, WorkerSession>()

    /** The remembered commands, by the idempotency key they arrived with. */
    private val remembered = mutableMapOf<String, Remembered>()
    private val pendingInterrupts = mutableMapOf<String, Pair<String, ActiveTurn>>()

    /** The scope that runs the turns of the sessions. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /**
     * The scope that asks the platform to interrupt a run that is in flight.
     *
     * The scope is separate from the scope of the turns and runs on the io pool, so the
     * interrupt of a run is never lost when the worker is closed while the stop of a session is
     * running, and it never competes with the turns for a thread of their own pool.
     */
    private val stopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * The integration of the reports of this worker.
     *
     * The integration is installed by the node before the first session is created. It names
     * the durable place of the reports and the check that decides whether a session may still
     * report. The worker runtime never learns the credential of the node and never learns the
     * endpoint of the control plane.
     */
    @Volatile
    private var reportIntegration: AndroidWorkerReportIntegration = AndroidWorkerReportIntegration()

    /** True once the worker is closed. */
    private var closed = false

    /**
     * Handles one command of the control plane.
     *
     * The result is null when the command is outside this slice, so the caller can hand the
     * command to another handler. A command of this slice is answered with an acknowledgement
     * that names the outcome of the command.
     *
     * The acknowledgement of `session.message` names the queueing of the message, not the end of
     * the turn. The turn of a message is observed through the observations of the session.
     */
    fun handle(
        type: String,
        payload: JsonObject,
        idempotencyKey: String,
        emit: (AndroidWorkerEvent) -> Unit,
    ): NodeCommandOutcome? {
        if (type != TYPE_WORKER_CREATE && type != TYPE_SESSION_MESSAGE) return null
        synchronized(lock) {
            if (closed) return refuse(ERROR_INVALID_PAYLOAD, "The worker is closed")
            return when (type) {
                TYPE_WORKER_CREATE -> create(payload, idempotencyKey, emit)
                else -> message(payload, idempotencyKey, emit)
            }
        }
    }

    /**
     * Waits until the queued messages of a session are turned.
     *
     * The method exists for the checks of the worker. The production caller observes the turns
     * through the observations of the session and never waits for them.
     */
    internal suspend fun awaitTurns(sessionId: String) {
        val pending = synchronized(lock) { sessions[sessionId]?.pending?.toList().orEmpty() }
        pending.forEach { it.await() }
    }

    /**
     * Stops one session of this worker.
     *
     * A stop is a terminal operation of the backend. It is not the interruption of a turn: the
     * turn of the session is cancelled, the runtime of the session is released, and the fact of
     * the stop is written through [persist]. Only the durable record of the stop decides that
     * the session is stopped, so the worker never claims a stop it could not save.
     *
     * The session is found in the sessions of this worker, so a stop can only stop a session
     * this worker owns. The binding of the stop is the binding of that session, never a binding
     * of a request, so the ids of a stop are always the ids of the session that was stopped.
     *
     * The stop is admitted before the queue of the session is closed, so a session that is
     * stopped never takes another message and never comes back to life through a creation.
     *
     * The turn of the session is cancelled and the cancellation is confirmed before the runtime
     * is released, and the runtime is released before the stop is confirmed. The confirmation of
     * the cancellation waits with a bound, so a turn that does not end never blocks the caller.
     *
     * The record of the stop is written once per attempt, outside the lock, with the binding of
     * the stopped session. When the writing fails, the stop is not confirmed and the attempt may
     * be repeated: the binding of the stop is stable, and the session is never built again.
     *
     * A repeated stop of a session that is already stopped never runs a side effect again and
     * never touches another session.
     */
    internal fun stopSession(
        sessionId: String,
        idempotencyKey: String,
        persist: (AndroidWorkerStopped) -> Boolean,
    ): NodeCommandOutcome {
        val fingerprint = "stop:$sessionId"
        val key = rememberedKey(STOP_IDEMPOTENCY_NAMESPACE, idempotencyKey)

        val session = synchronized(lock) {
            if (closed) return refuse(ERROR_INVALID_PAYLOAD, "The worker is closed")
            val known = sessions[sessionId]
                ?: return refuse(ERROR_UNKNOWN_SESSION, "The session is not known to this worker")
            val rememberedCommand = key?.let { remembered[it] }
            if (rememberedCommand != null) {
                // The key arrived again. The same stop is repeated and never runs a second
                // time, another stop under the same key is a conflict and never runs.
                return if (rememberedCommand.fingerprint == fingerprint) {
                    rememberedCommand.outcome
                } else {
                    refuse(ERROR_IDEMPOTENCY_CONFLICT, "The idempotency key carries another command")
                }
            }
            known
        }

        // The attempts of one session are serialized, so a stop that arrives while another stop
        // of the same session is running waits for it instead of running its side effects twice.
        // The lock of the worker is never held while another session is touched.
        synchronized(session.stopMonitor) {
            val binding = synchronized(lock) {
                if (session.saved) {
                    // The stop of this session is already durable. The side effects of the stop
                    // do not run again, and no other session is touched.
                    return acknowledgeStop(idempotencyKey, fingerprint)
                }
                // The stop is admitted here, before the queue of the session is closed. A
                // message and a creation of this session are refused from now on. The binding
                // of the stop is captured once, so every attempt writes the same binding.
                session.stopped = true
                session.forgetCredential()
                session.stopBinding ?: session.stoppedBinding().also { session.stopBinding = it }
            }

            // The queue is closed and the turn is cancelled outside the lock: the worker thread
            // takes the lock and the emit path, so nothing is joined and nothing is written
            // while the lock is held.
            session.queue.close()
            val job = session.consumerJob
            // The interrupt of the platform stops the run that is in flight, even when the model
            // of the device does not answer the cancellation of a coroutine. It runs next to the
            // cancellation of the owned job, so neither of the two waits for the other and the
            // turn ends on whichever way arrives first.
            val interrupt = if (job != null && job.isActive) {
                stopScope.launch {
                    try {
                        session.thread.interrupt()
                    } catch (failure: CancellationException) {
                        throw failure
                    } catch (failure: Exception) {
                        // The thread was not running a turn. The cancellation of the owned job
                        // ends the consumer of the queue in any case.
                    }
                }
            } else {
                null
            }
            // The cancellation of the owned job ends the consumer of the queue, and with it the
            // turn that is in flight. The turn rethrows the cancellation, so the job really
            // ends instead of running another turn of a session that is stopped.
            job?.cancel()
            // The wait is bounded, so a turn that does not end never blocks the caller for ever.
            // The consumer really ends only when the run of the platform ended, so the wait
            // confirms that the run is over and not only that it was asked to end.
            val ceased = awaitCeased(job, STOP_CONFIRM_TIMEOUT_MS)
            // The interrupt is waited for as well, so the platform really stopped the run
            // before the runtime of the session is released.
            awaitFinished(interrupt, STOP_INTERRUPT_TIMEOUT_MS)
            if (!ceased) {
                // The turn of the session did not end. The runtime is not released and the stop
                // is not confirmed, so the attempt may be repeated.
                return refuse(ERROR_STOP_NOT_CONFIRMED, "The turn of the session did not stop in time")
            }

            // The runtime of the session is released only now, after the consumer of the
            // session really ceased, and before the stop is confirmed.
            releaseRuntime(session)

            // The turns of the session that never ran are completed, so a waiter of a turn of a
            // stopped session is never left waiting for a turn that will never run.
            val abandoned = synchronized(lock) { session.pending.toList() }
            abandoned.forEach { it.complete(Unit) }

            // The record of the stop is written once per attempt, with the binding of the
            // stopped session as this worker knows it. The worker is checked once more, so a
            // stop that races with the close of the worker never writes a record of a stop
            // that the close of the worker already made.
            if (synchronized(lock) { closed }) {
                return refuse(ERROR_INVALID_PAYLOAD, "The worker is closed")
            }
            val saved = try {
                persist(binding)
            } catch (failure: Exception) {
                false
            }
            if (!saved) {
                return refuse(ERROR_STOP_NOT_SAVED, "The stop of the session was not saved")
            }
            synchronized(lock) { session.saved = true }
            return acknowledgeStop(idempotencyKey, fingerprint)
        }
    }

    /**
     * Interrupts the turn that runs right now in one session of this worker.
     *
     * An interruption is not the stop of a session. The session keeps its queue, its binding,
     * its authority and its later turns, and only the turn that runs right now is ended. The
     * turn that ends is a turn of this worker, so an interruption never reaches a turn that
     * waits in the queue, a turn of another session, a turn of another node, a local task or
     * the consumer of the queue of the session.
     *
     * The turn that runs right now is captured once, under the monitor of the turns of the
     * session. A command that names a turn that is not the one that runs is refused, so a turn
     * that is not named is never ended and a turn that starts later is never caught by an
     * interruption that was meant for another one.
     *
     * The turn really ends before the command is answered. The interruption waits for the turn
     * to cease with a bound, so the node never claims an interruption that did not happen.
     *
     * The outcome of an interruption is remembered under its idempotency key, so a repeated
     * key answers with the recorded outcome and never interrupts a later turn.
     */
    internal fun interruptSession(
        sessionId: String,
        turn: Long?,
        idempotencyKey: String,
    ): NodeCommandOutcome {
        val fingerprint = "interrupt:$sessionId:$turn"
        val key = rememberedKey(INTERRUPT_IDEMPOTENCY_NAMESPACE, idempotencyKey)
        val active = synchronized(lock) {
            if (closed) return refuse(ERROR_INVALID_PAYLOAD, "The worker is closed")
            val rememberedCommand = key?.let { remembered[it] }
            if (rememberedCommand != null) {
                return if (rememberedCommand.fingerprint == fingerprint) rememberedCommand.outcome
                else refuse(ERROR_IDEMPOTENCY_CONFLICT, "The idempotency key carries another command")
            }
            val pending = key?.let { pendingInterrupts[it] }
            if (pending != null) {
                if (pending.first != fingerprint) {
                    return refuse(ERROR_IDEMPOTENCY_CONFLICT, "The idempotency key carries another command")
                }
                return@synchronized pending.second
            }
            val session = sessions[sessionId]
                ?: return refuse(ERROR_UNKNOWN_SESSION, "The session is not known to this worker")
            if (session.stopped) {
                return refuse(ERROR_SESSION_STOPPED, "The session was stopped and runs no turn")
            }
            synchronized(session.turnMonitor) {
                val running = session.activeTurn?.takeUnless { it.job.isCompleted }
                    ?: return refuse(ERROR_NO_ACTIVE_TURN, "The session runs no turn")
                if (turn != null && turn != running.number) {
                    return refuse(ERROR_TURN_MISMATCH, "The named turn is not the turn that runs")
                }
                if (key != null) {
                    if (pendingInterrupts.size == MAX_REMEMBERED_COMMANDS) {
                        return refuse(ERROR_INTERRUPT_NOT_CONFIRMED, "Too many interruptions await confirmation")
                    }
                    pendingInterrupts[key] = fingerprint to running
                }
                running
            }
        }

        active.job.cancel()
        return runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(INTERRUPT_CONFIRM_TIMEOUT_MS) { active.done.await() }
        } ?: refuse(ERROR_INTERRUPT_NOT_CONFIRMED, "The turn of the session did not end in time")
    }

    /**
     * Reads the state of one session of this worker.
     *
     * The read is a plain read. It never starts a session, never resumes one and never stops
     * one, and it writes nothing anywhere: it only looks at the sessions this worker owns.
     *
     * A session that this worker does not own is reported as absent. The sessions of the worker
     * live in the memory of the process and nowhere else, so a node whose process was killed
     * really has no session, and it says so instead of inventing one.
     *
     * The state is read under the lock of the worker and under the monitor of the turns of the
     * session, so the read sees a turn that is really registered and a stop that was really
     * admitted. A session is only reported as stopped when its receipt was written durably, so
     * the node never claims a terminal state it cannot prove.
     *
     * A local task is not owned by this worker, so a read never names one and never touches it.
     */
    internal fun inspectSession(sessionId: String): AndroidWorkerInspection {
        synchronized(lock) {
            val session = sessions[sessionId]
                ?: return AndroidWorkerInspection(sessionId = sessionId, found = false)
            // The turn that runs right now is the one the monitor of the turns of the session
            // knows. A turn that already ended is not a turn that runs.
            val running = synchronized(session.turnMonitor) {
                session.activeTurn?.takeUnless { it.job.isCompleted }
            }
            val status = when {
                !session.stopped && running != null -> STATUS_RUNNING
                !session.stopped -> STATUS_IDLE
                // The stop of the session is only terminal once its receipt was written durably.
                session.saved -> STATUS_STOPPED
                else -> STATUS_STOPPING
            }
            return AndroidWorkerInspection(
                sessionId = session.controlSessionId,
                found = true,
                projectId = session.projectId,
                assignmentId = session.assignmentId,
                status = status,
                // The number of the turn that runs right now, or the number of the last turn
                // that ran. A session that never ran a turn has no turn to report.
                turn = running?.number ?: session.turns.takeIf { it > 0L },
                // The name of the session in the backend is only reported while the thread of the
                // session really exists.
                backendSessionId = session.threadId.takeIf { !session.runtimeReleased },
                ready = !session.stopped && !session.runtimeReleased,
            )
        }
    }

    /**
     * The bindings of the resident workers whose credential expired.
     *
     * Only the sessions that are still alive are named. A stopped session never gets a new
     * credential, and a session whose exchange was refused for good is not named again, because
     * the refusal will not change.
     *
     * The list carries the identity of the work and the generations of the control plane, never
     * the credential itself. The credential stays in the memory of the session that owns it.
     */
    internal fun expiredBindings(nodeId: String, now: Long): List<AndroidWorkerCredentialBinding> = synchronized(lock) {
        val bindings = ArrayList<AndroidWorkerCredentialBinding>()
        for (session in sessions.values) {
            if (session.stopped || session.exchangeBlocked) continue
            val metadata = session.tokenMetadata ?: continue
            val binding = session.credentialBinding()
            if (!metadata.matches(nodeId, binding) || metadata.expiresAtMillis > now) continue
            bindings += binding
        }
        bindings
    }

    /**
     * Installs a credential that the control plane issued for a binding.
     *
     * The credential is only installed when the session of the binding is still the same live
     * session of this worker. A late answer of an exchange therefore never installs a
     * credential on a session that was stopped or that was replaced in the meantime.
     *
     * The generations the new credential claims are checked against the binding of the session.
     * A credential of another assignment or of another lifecycle is never installed, so the
     * validation of the generations is never weakened. The version of the tool token is not
     * checked, because the control plane raises it when it rotates the credential.
     */
    internal fun installCredential(
        nodeId: String,
        binding: AndroidWorkerCredentialBinding,
        token: String,
        expiresAt: Long,
    ): Boolean {
        val metadata = AndroidWorkerSessionToken.metadata(token) ?: return false
        if (!metadata.matches(nodeId, binding) || metadata.toolTokenVersion <= binding.toolTokenVersion ||
            metadata.expiresAtMillis != expiresAt || expiresAt <= System.currentTimeMillis()
        ) return false
        synchronized(lock) {
            if (closed) return false
            val session = sessions[binding.sessionId] ?: return false
            if (session.stopped) return false
            if (session.credentialBinding() != binding) return false
            if (session.exchangeBlocked || session.tokenMetadata == null) return false
            session.setCredential(token, metadata)
            return true
        }
    }

    /**
     * Blocks the exchange of the credential of a binding for good.
     *
     * The control plane refused the exchange, so the refusal will not change and the exchange
     * of this binding is not tried again. The ticket of the session is never touched by the
     * refusal, because the ticket belongs to the control plane.
     */
    internal fun blockExchange(binding: AndroidWorkerCredentialBinding) {
        synchronized(lock) {
            val session = sessions[binding.sessionId] ?: return@synchronized
            if (session.credentialBinding() != binding) return@synchronized
            session.exchangeBlocked = true
            session.forgetCredential()
        }
    }

    internal fun forgetCredentials() = synchronized(lock) {
        sessions.values.forEach { it.forgetCredential() }
    }

    /**
     * Installs the integration of the reports of this worker.
     *
     * The integration is the seam between the worker and the node that carries it. It is
     * installed before the first session is created, so every session of this worker reports
     * into the same outbox and honours the same check of the authorization.
     *
     * The integration is only a place and a check. It carries no credential, so a report can
     * never be sent with a credential of the node.
     */
    internal fun attachReports(integration: AndroidWorkerReportIntegration) {
        synchronized(lock) { reportIntegration = integration }
    }

    override fun stoppedBindingOf(sessionId: String): AndroidWorkerStopped? = synchronized(lock) {
        val session = sessions[sessionId] ?: return@synchronized null
        session.stopBinding.takeIf { session.saved }
    }

    override fun permissionOf(sessionId: String): String? = synchronized(lock) { sessions[sessionId]?.permission }

    override fun applyPermission(sessionId: String, permission: String): Boolean = synchronized(lock) {
        val session = sessions[sessionId] ?: return@synchronized false
        val requested = NodeWorkerPermission.rank(permission) ?: return@synchronized false
        val current = NodeWorkerPermission.rank(session.permission) ?: return@synchronized false
        if (session.stopped || requested > current) return@synchronized false
        session.permission = permission
        true
    }

    private fun isSessionAllowed(sessionId: String): Boolean =
        runCatching { reportIntegration.isSessionAllowed(sessionId) }.getOrDefault(false)

    /** The durable place of the reports of this worker. */
    internal fun reportOutbox(): AndroidWorkerReportOutbox? = reportIntegration.outbox

    /** The node that carries the reports of this worker. */
    internal fun reportNodeId(): String = reportIntegration.nodeId

    /**
     * True when the session may still report.
     *
     * The check is read only: it never grants anything and never changes the authority of a
     * session. A check that fails is a refusal, so a broken check never grants a report by
     * accident.
     */
    internal fun isReportAuthorized(sessionId: String): Boolean = try {
        reportIntegration.isAuthorized(sessionId) && isSessionAllowed(sessionId)
    } catch (failure: RuntimeException) {
        false
    }

    /**
     * The credential of a session, as it is needed to post a report of it.
     *
     * The credential lives in the memory of the session that owns it. It is never written to a
     * file, never part of a report and never part of an exception.
     */
    internal fun reportCredential(sessionId: String): AndroidWorkerReportCredential? {
        return synchronized(lock) {
            val session = sessions[sessionId] ?: return@synchronized null
            if (session.stopped || session.permission == "read-only") return@synchronized null
            session.reportCredential()
        }
    }

    /**
     * The version of the tool token a session holds right now.
     *
     * The version grows when the control plane rotates the credential of the session. A report
     * that was made before the rotation keeps the version it was made under, so the control
     * plane can tell which generation of the work the report belongs to.
     */
    internal fun currentToolTokenVersion(sessionId: String): Long {
        val session = synchronized(lock) { sessions[sessionId] ?: return 0L }
        return session.currentToolTokenVersion()
    }

    /**
     * Waits, with a bound, until the consumer of a session really ceased.
     *
     * The result is false when the consumer did not end in time. A session whose consumer did
     * not end keeps its runtime, so a later attempt may still confirm the stop.
     *
     * The wait runs on the io pool, so the caller never holds a thread of the pool that runs
     * the turns of the sessions while it waits for a turn to end.
     */
    private fun awaitCeased(job: Job?, timeoutMs: Long): Boolean {
        if (job == null) return true
        return runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(timeoutMs) { job.join() } != null
        }
    }

    /**
     * Waits, with a bound, until a job ended.
     *
     * The wait is bounded, so a job that never ends never blocks the caller. The result is
     * false when the job did not end in time.
     */
    private fun awaitFinished(job: Job?, timeoutMs: Long): Boolean {
        if (job == null) return true
        return runBlocking(Dispatchers.IO) {
            withTimeoutOrNull(timeoutMs) { job.join() } != null
        }
    }

    /**
     * Releases the runtime of a session, once.
     *
     * The release happens outside the lock, because closing a runtime may wait for the turns
     * of the session, and the turns take the lock.
     */
    private fun releaseRuntime(session: WorkerSession) {
        val shouldClose = synchronized(lock) {
            if (session.runtimeReleased) {
                false
            } else {
                session.runtimeReleased = true
                true
            }
        }
        if (shouldClose) session.runtime.close()
    }

    private fun completeInterrupts(active: ActiveTurn) {
        val outcome = if (active.job.isCancelled) NodeCommandOutcome(ok = true)
        else refuse(ERROR_NO_ACTIVE_TURN, "The turn finished before it could be interrupted")
        synchronized(lock) {
            val completed = pendingInterrupts.filterValues { it.second === active }
            for ((key, command) in completed) {
                pendingInterrupts.remove(key)
                remember(key, command.first, outcome)
            }
        }
        active.done.complete(outcome)
    }

    /** Acknowledges a stop and remembers it under its idempotency key. */
    private fun acknowledgeStop(idempotencyKey: String, fingerprint: String): NodeCommandOutcome {
        val outcome = NodeCommandOutcome(ok = true)
        val key = rememberedKey(STOP_IDEMPOTENCY_NAMESPACE, idempotencyKey)
        if (key != null) synchronized(lock) { remember(key, fingerprint, outcome) }
        return outcome
    }

    /**
     * Creates the runtime of a session.
     *
     * The runtime and its thread exist before the command is acknowledged, so an acknowledged
     * command always names a session that can run a turn.
     */
    private fun create(
        payload: JsonObject,
        idempotencyKey: String,
        emit: (AndroidWorkerEvent) -> Unit,
    ): NodeCommandOutcome {
        val backend = payload.requiredText("backendId") ?: return refuse(
            ERROR_INVALID_PAYLOAD,
            "The command does not name the backend of this worker",
        )
        if (backend != BACKEND_ID) {
            return refuse(ERROR_BACKEND_MISMATCH, "The command names another backend")
        }
        val command = parseCreate(payload)
            ?: return refuse(ERROR_INVALID_PAYLOAD, "The command does not carry a usable session")
        if (!isSessionAllowed(command.sessionId)) {
            return refuse("local-permission-revoked", "The selected session was revoked on this device")
        }
        val fingerprint = command.fingerprint()

        val rememberedCommand = remembered[rememberedKey(TYPE_WORKER_CREATE, idempotencyKey)]
        if (rememberedCommand != null) {
            // The key arrived again. The same command is repeated, a different command under the
            // same key is a conflict and never runs. The session token is not part of the shape
            // of the command, so a rotated token stays the same command.
            return if (rememberedCommand.fingerprint == fingerprint) {
                rememberedCommand.outcome
            } else {
                refuse(ERROR_IDEMPOTENCY_CONFLICT, "The idempotency key carries another command")
            }
        }

        val existing = sessions[command.sessionId]
        if (existing != null) {
            if (existing.stopped) {
                // The session was stopped. A creation never brings a stopped session back to
                // life, so the stop of the session stays terminal.
                return refuse(ERROR_SESSION_STOPPED, "The session was stopped and cannot be created again")
            }
            // The identity of the session is already bound. The same binding is a repeat of the
            // creation and never builds a second runtime, a different binding is a conflict.
            if (existing.generations.fingerprint() != command.generations.fingerprint()) {
                return refuse(ERROR_GENERATION_MISMATCH, "The generations of the session do not match")
            }
            if (!existing.matches(command)) {
                return refuse(ERROR_IDENTITY_CONFLICT, "The session is already bound to another assignment")
            }
            command.token?.let { existing.acceptCommandCredential(it) }
            return acknowledge(TYPE_WORKER_CREATE, idempotencyKey, fingerprint)
        }

        // The model is the one of the device. The provider of the control plane never names an
        // endpoint, so the provider of the route is the default provider of this device.
        val model = resolveModel(null, command.model)
            ?: return refuse(ERROR_MODEL_UNAVAILABLE, "The worker model is not configured on this device")

        val threadId = UUID.randomUUID().toString()
        // The report tool is the only business operation of a worker session. It is built for
        // this session alone, so a report can never name another session than its own.
        val gate = if (command.reportAllowed) reportGate(command, threadId) else null
        val builder = AgentRuntimeBuilder.create().model(model)
        var withTools = if (gate != null) {
            builder.tools(AndroidWorkerReportTool.provider(gate))
        } else {
            builder
        }
        // The tools of the controlled phone use are installed only for a role profile that names
        // them, and only while the node of this device really installed a policy gate for them.
        // A role that does not name the phone use never sees the tools at all.
        val phoneUse = if (command.phoneUseTools.isNotEmpty() && PhoneUseHost.isInstalled) {
            PhoneUseToolGate(command.sessionId, command.phoneUseTools)
        } else {
            null
        }
        if (phoneUse != null) {
            withTools = withTools.tools(PhoneUseTool.provider(phoneUse, command.phoneUseTools))
        }
        val prepared = if (command.prompt != null) withTools.instructions(command.prompt) else withTools
        val runtime = prepared
            .virtualWorkspace(emptyWorkspace())
            .hook(WorkerPolicyHook(threadId, command.denied, gate, phoneUse))
            .build()
        val thread = try {
            runtime.startThread(ThreadOptions(threadId = threadId))
        } catch (failure: Exception) {
            runtime.close()
            return refuse(ERROR_INVALID_PAYLOAD, "The runtime of the session could not be started")
        }

        val session = WorkerSession(
            controlSessionId = command.sessionId,
            projectId = command.projectId,
            assignmentId = command.assignmentId,
            ticketId = command.ticketId,
            logicalWorkspaceKey = command.logicalWorkspaceKey,
            generations = command.generations,
            model = command.model,
            client = model,
            denied = command.denied,
            permission = command.permission,
            runtime = runtime,
            thread = thread,
            threadId = threadId,
            lock = lock,
            scope = scope,
            mayStartTurn = { isSessionAllowed(command.sessionId) },
            completeInterrupts = ::completeInterrupts,
        )
        sessions[command.sessionId] = session
        runCatching { reportIntegration.onSessionCreated(command.sessionId) }
        // The credential of the session lives in the memory of the session and nowhere else.
        // The moment it expires is read out of the credential itself, because the credential is
        // the only place the control plane wrote it. A credential whose expiry cannot be read
        // is never exchanged, because the node cannot tell a valid credential from an expired
        // one.
        command.token?.let { session.acceptCommandCredential(it) }
        session.start()

        // The creation is observed as the state of the session. The control plane knows no
        // custom kind for a created session, so no kind is published here.
        emit(
            AndroidWorkerEvent(
                sessionId = session.controlSessionId,
                projectId = session.projectId,
                assignmentId = session.assignmentId,
                status = STATUS_IDLE,
                kind = null,
                data = null,
            ),
        )
        return acknowledge(TYPE_WORKER_CREATE, idempotencyKey, fingerprint)
    }

    /**
     * The gate of the report tool of one session.
     *
     * The gate knows the canonical identity of the session and nothing else. The ticket, the
     * assignment and the generations of a report are read from the session of this worker, so
     * the model never names the work it reports about.
     */
    private fun reportGate(command: WorkerCreate, threadId: String): AndroidWorkerReportGate {
        val identity = AndroidWorkerReportIdentity(
            sessionId = command.sessionId,
            assignmentId = command.assignmentId,
            ticketId = command.ticketId,
            assignmentEpoch = command.generations.assignmentEpoch,
            sessionLifecycleEpoch = command.generations.sessionLifecycleEpoch,
        )
        return AndroidWorkerReportGate(
            identity = identity,
            threadId = threadId,
            outbox = { reportOutbox() },
            nodeId = { reportNodeId() },
            backendId = BACKEND_ID,
            isAuthorized = {
                isReportAuthorized(command.sessionId) && permissionOf(command.sessionId) == "workspace-write"
            },
            currentToolTokenVersion = { currentToolTokenVersion(command.sessionId) },
        )
    }

    /**
     * Queues a message of a session.
     *
     * The command is acknowledged once the message is queued. The turn of the message runs later
     * and is observed through the observations of the session.
     */
    private fun message(
        payload: JsonObject,
        idempotencyKey: String,
        emit: (AndroidWorkerEvent) -> Unit,
    ): NodeCommandOutcome {
        val command = parseMessage(payload, idempotencyKey)
            ?: return refuse(ERROR_INVALID_PAYLOAD, "The command does not carry a usable message")
        if (!isSessionAllowed(command.sessionId)) {
            return refuse("local-permission-revoked", "The selected session was revoked on this device")
        }
        val fingerprint = command.fingerprint()

        val rememberedCommand = remembered[rememberedKey(TYPE_SESSION_MESSAGE, idempotencyKey)]
        if (rememberedCommand != null) {
            return if (rememberedCommand.fingerprint == fingerprint) {
                rememberedCommand.outcome
            } else {
                refuse(ERROR_IDEMPOTENCY_CONFLICT, "The idempotency key carries another command")
            }
        }

        // A message never names a session of its own authority. It is only read against the
        // session that a creation registered, so a stale work never finds a session.
        val session = sessions[command.sessionId]
            ?: return refuse(ERROR_UNKNOWN_SESSION, "The session is not known to this worker")
        if (session.stopped) {
            // The session was stopped. A message never reaches a stopped session, so a stopped
            // session never runs another turn.
            return refuse(ERROR_SESSION_STOPPED, "The session was stopped and takes no message")
        }
        val refusal = modelMatches(session, command.router)
        if (refusal != null) {
            // The runtime of a session is bound to one model. A message that names another route
            // is refused, the session keeps the model it was created with.
            return refusal
        }
        payload.optionalText("sessionToken", MAX_TOKEN_LENGTH)?.let { session.acceptCommandCredential(it) }

        val promptKey = promptKey(command)
        val known = session.prompts[promptKey]
        if (known != null) {
            // The prompt of this key already ran. It never runs a second time.
            return acknowledge(TYPE_SESSION_MESSAGE, idempotencyKey, fingerprint)
        }

        val queued = QueuedMessage(
            text = command.text,
            inputIds = command.inputIds,
            emit = emit,
            done = CompletableDeferred(),
        )
        session.pending += queued.done
        queued.done.invokeOnCompletion { synchronized(lock) { session.pending -= queued.done } }
        val admitted = session.queue.trySend(queued)
        if (!admitted.isSuccess) {
            synchronized(lock) { session.pending -= queued.done }
            queued.done.complete(Unit)
            return refuse(ERROR_ADMISSION_REJECTED, "The session does not accept another message")
        }
        session.prompts[promptKey] = queued
        return acknowledge(TYPE_SESSION_MESSAGE, idempotencyKey, fingerprint)
    }

    /**
     * The refusal of a message that names a route the session cannot use, or null when the route
     * is the route of the session.
     *
     * A message that names no route keeps the route of the session. A message that names a route
     * is only accepted when this device resolves that route, so a provider that is not configured
     * here is refused even when it names the model of the session. The route is therefore always
     * resolved through the device, never through the name of the model alone.
     *
     * The route of the session never changes. A message that names another model is refused, and
     * the runtime of the session keeps the model it was prepared with.
     */
    private fun modelMatches(session: WorkerSession, requested: ModelSpec?): NodeCommandOutcome? {
        if (requested == null) return null
        val model = requested.model
            ?: return refuse(ERROR_INVALID_PAYLOAD, "The route of the message does not name a model")
        // The model of a session never changes.
        if (session.model != null && model != session.model) {
            return refuse(ERROR_MODEL_CHANGE_REFUSED, "The model of a session cannot be changed")
        }
        // The route is resolved on this device, so a provider that names another route of the
        // same model is refused: this device does not have that route.
        if (resolveModel(requested.provider, model) == null) {
            return refuse(ERROR_MODEL_UNAVAILABLE, "The route of the message is not configured on this device")
        }
        return null
    }

    /**
     * The key a prompt of a session is remembered under.
     *
     * The idempotency key of the command is the key of the prompt. A command without a key falls
     * back to the identity of the prompt itself, so the same prompt never runs twice.
     */
    private fun promptKey(command: WorkerMessage): String {
        if (command.idempotencyKey.isNotEmpty()) return command.idempotencyKey
        return buildString {
            append(command.sessionId).append('|')
            append(command.inputIds.joinToString(separator = ",")).append('|')
            append(command.text).append('|')
            append(command.router?.provider.orEmpty()).append('|')
            append(command.router?.model.orEmpty())
        }
    }

    /** Remembers the outcome of a command under its idempotency key and answers it. */
    private fun acknowledge(type: String, idempotencyKey: String, fingerprint: String): NodeCommandOutcome {
        val outcome = NodeCommandOutcome(ok = true)
        val key = rememberedKey(type, idempotencyKey)
        if (key != null) remember(key, fingerprint, outcome)
        return outcome
    }

    /**
     * The key a command is remembered under.
     *
     * A command without an idempotency key is not remembered under a key, because two different
     * commands without a key are two different commands.
     */
    private fun rememberedKey(type: String, idempotencyKey: String): String? =
        if (idempotencyKey.isBlank()) null else "$type:$idempotencyKey"

    /** Remembers the outcome of a command under its idempotency key. */
    private fun remember(key: String, fingerprint: String, outcome: NodeCommandOutcome) {
        if (remembered.size >= MAX_REMEMBERED_COMMANDS) {
            val oldest = remembered.keys.firstOrNull()
            if (oldest != null) remembered.remove(oldest)
        }
        remembered[key] = Remembered(fingerprint, outcome)
    }

    /** The refusal of a command. The reason never carries a route, a model or a credential. */
    private fun refuse(code: String, message: String): NodeCommandOutcome =
        NodeCommandOutcome(ok = false, errorCode = code, errorMessage = message)

    /**
     * Cancels the turns of the sessions and releases the runtimes.
     *
     * A local task is not owned by this worker, so closing the worker never touches one. A
     * session that was stopped is released here as well, and the release of a runtime happens
     * once, so a stop that runs at the same time as the close of the worker never closes a
     * runtime twice.
     */
    override fun close() {
        val owned = synchronized(lock) {
            if (closed) return
            closed = true
            sessions.values.toList().also { sessions.clear() }
        }
        owned.forEach { it.queue.close() }
        // The credentials of the sessions are forgotten before the worker ends, so a closed
        // worker leaves no secret in the memory of the process.
        owned.forEach { it.forgetCredential() }
        scope.cancel()
        stopScope.cancel()
        owned.forEach { releaseRuntime(it) }
    }

    /**
     * The session of the control plane and the runtime that serves it.
     *
     * The canonical session id of the control plane and the thread id of the runtime are two
     * different names. The thread id is a fresh token of this device and never names a session
     * of the control plane.
     */
    private class WorkerSession(
        val controlSessionId: String,
        val projectId: String,
        val assignmentId: String,
        val ticketId: String,
        val logicalWorkspaceKey: String?,
        val generations: Generations,
        val model: String?,
        val client: ModelClient,
        val denied: Set<String>,
        var permission: String,
        val runtime: AgentRuntime,
        val thread: AgentThread,
        val threadId: String,
        private val lock: Any,
        /**
         * The scope that runs the turns of this session.
         *
         * Every turn runs in a job of this scope, so the job of a turn can be ended on its own
         * without taking the consumer of the queue with it.
         */
        private val scope: CoroutineScope,
        private val mayStartTurn: () -> Boolean,
        private val completeInterrupts: (ActiveTurn) -> Unit,
    ) {
        /** The queue of the messages of the session. Its size bounds the admission. */
        val queue = Channel<QueuedMessage>(capacity = MAX_QUEUED_MESSAGES)

        /** The prompts of the session that already ran, by their key. */
        val prompts = mutableMapOf<String, QueuedMessage>()

        /** The turns of the session that did not finish yet. */
        val pending = mutableListOf<CompletableDeferred<Unit>>()

        /** The number of the last turn of the session. */
        var turns: Long = 0

        /**
         * The job of the consumer of the queue of this session.
         *
         * The job owns the turns of the session. The stop of the session cancels this job, so
         * the turn that is in flight ends with the session and never outlives it.
         */
        @Volatile
        var consumerJob: Job? = null

        /**
         * The monitor that serializes the stops of this session.
         *
         * A stop that arrives while another stop of the same session is running waits for it
         * instead of running the side effects of the stop twice.
         */
        val stopMonitor = Any()

        /**
         * The monitor that serializes the runs of the platform with the interruptions.
         *
         * The monitor is held while a run of the platform is registered and while it is
         * released, and while an interruption captures the turn that runs right now. A turn
         * that is really in flight is therefore never confused with a turn that has already
         * ended.
         */
        val turnMonitor = Any()

        /**
         * The turn of this session that runs right now.
         *
         * The turn owns its job and the ids it consumed, so an interruption knows exactly which
         * turn it ends and never ends a turn that waits in the queue.
         */
        @Volatile
        var activeTurn: ActiveTurn? = null


        /**
         * The credential of this session of the control plane.
         *
         * The credential lives in the memory of this process only. It is never written to a
         * file, never put into an observation, never part of a prompt of the model and never
         * part of the text of a failure.
         */
        @Volatile
        private var token: String? = null

        /**
         * The canonical claims used to decide when to ask the control plane for renewal.
         */
        @Volatile
        var tokenMetadata: AndroidWorkerTokenMetadata? = null
            private set

        /**
         * True when the control plane refused the exchange of the credential of this session.
         *
         * A refused exchange is not tried again for this session, because the refusal will not
         * change. The ticket of the session is never touched by the refusal.
         */
        @Volatile
        var exchangeBlocked: Boolean = false

        /** True once a stop of this session was admitted. */
        var stopped: Boolean = false

        /** True once the stop of this session was saved durably. */
        var saved: Boolean = false

        /**
         * The binding of the stop of this session, captured when the stop was admitted.
         *
         * The binding is captured once, so every attempt of the stop writes the same binding,
         * even when the attempt that wrote it failed.
         */
        var stopBinding: AndroidWorkerStopped? = null

        /** True once the runtime of this session was released. */
        var runtimeReleased: Boolean = false

        /** Starts the consumer of the queue. The turns run one after the other. */
        fun start() {
            consumerJob = scope.launch {
                for (message in queue) {
                    runTurn(message)
                }
            }
        }

        /**
         * The binding of this session, as the stop of the session names it.
         *
         * The binding is read from the session itself, so it is always the canonical binding of
         * the session that is stopped and never a binding of a request.
         */
        fun stoppedBinding(): AndroidWorkerStopped = AndroidWorkerStopped(
            sessionId = controlSessionId,
            projectId = projectId,
            assignmentId = assignmentId,
            ticketId = ticketId,
            assignmentEpoch = generations.assignmentEpoch,
            sessionLifecycleEpoch = generations.sessionLifecycleEpoch,
        )

        /**
         * The binding of this session, as the exchange of its credential names it.
         *
         * The binding is read from the session itself, so it is always the canonical binding of
         * the session and never a binding of a request.
         */
        fun credentialBinding(): AndroidWorkerCredentialBinding = AndroidWorkerCredentialBinding(
            sessionId = controlSessionId,
            assignmentId = assignmentId,
            ticketId = ticketId,
            assignmentEpoch = generations.assignmentEpoch,
            sessionLifecycleEpoch = generations.sessionLifecycleEpoch,
            toolTokenVersion = tokenMetadata?.toolTokenVersion ?: generations.toolTokenVersion,
        )

        /**
         * Forgets the credential of this session.
         *
         * The credential never leaves the memory of the session, so a session that is stopped or
         * a worker that is closed leaves no secret behind.
         */
        fun acceptCommandCredential(value: String) {
            val metadata = AndroidWorkerSessionToken.metadata(value) ?: return
            val current = tokenMetadata
            if (exchangeBlocked || metadata.sessionId != controlSessionId || metadata.assignmentId != assignmentId ||
                metadata.toolTokenVersion < (current?.toolTokenVersion ?: generations.toolTokenVersion) ||
                (current != null && current.nodeId != metadata.nodeId) ||
                (current != null && current.toolTokenVersion == metadata.toolTokenVersion &&
                    current.expiresAtMillis >= metadata.expiresAtMillis)
            ) return
            setCredential(value, metadata)
        }

        fun setCredential(value: String, metadata: AndroidWorkerTokenMetadata) {
            token = value
            tokenMetadata = metadata
        }

        fun forgetCredential() {
            token = null
            tokenMetadata = null
        }

        /**
         * The credential of this session, as it is needed to post a report of it.
         *
         * The credential stays in the memory of the session. It is never written to a file,
         * never part of a report and never part of an exception.
         */
        fun reportCredential(): AndroidWorkerReportCredential? {
            val value = token ?: return null
            val metadata = tokenMetadata ?: return null
            if (metadata.expiresAtMillis <= System.currentTimeMillis()) return null
            return AndroidWorkerReportCredential(value, metadata.toolTokenVersion)
        }

        /**
         * The version of the tool token this session holds right now.
         *
         * The version grows when the control plane rotates the credential of the session. A
         * report that was made before the rotation keeps the version it was made under.
         */
        fun currentToolTokenVersion(): Long =
            tokenMetadata?.toolTokenVersion ?: generations.toolTokenVersion

        /**
         * Runs one turn of the session.
         *
         * The turn number of a session grows by one for every turn, so the order of the turns of
         * a session is the order of their numbers. The turn is observed with the ids of the
         * inputs it consumed.
         *
         * The turn runs in a job of its own. The job owns the run of the platform, so an
         * interruption of this turn ends this job only: the consumer of the queue, the queue
         * itself and the turns that wait in it are never taken with it. The consumer waits for
         * the job, so the turns of a session still run one after the other.
         */
        private suspend fun runTurn(message: QueuedMessage) = coroutineScope {
            val turn = synchronized(lock) { turns += 1; turns }
            val inputIds = JsonArray(message.inputIds.map { JsonPrimitive(it) })
            var result: TurnResult? = null
            val job = launch(start = CoroutineStart.LAZY) {
                if (!mayStartTurn()) return@launch
                result = try {
                    thread.run(message.text, TurnOptions(approvalPolicy = ApprovalPolicy.DENY_ALL))
                } catch (failure: CancellationException) {
                    throw failure
                } catch (_: Exception) {
                    null
                }
            }
            val active = ActiveTurn(turn, job)
            synchronized(turnMonitor) { activeTurn = active }
            try {
                message.emit(
                    AndroidWorkerEvent(
                        sessionId = controlSessionId,
                        projectId = projectId,
                        assignmentId = assignmentId,
                        status = STATUS_RUNNING,
                        kind = AndroidWorkerRuntime.KIND_TURN_START,
                        data = json("turn" to JsonPrimitive(turn), "inputIds" to inputIds),
                    ),
                )
                job.start()
                job.join()
            } finally {
                try {
                    // Cancellation of the consumer must wait for the model call before confirming stop.
                    withContext(NonCancellable) { job.cancelAndJoin() }
                    synchronized(turnMonitor) { activeTurn = null }
                    val state = when {
                        job.isCancelled -> TURN_INTERRUPTED
                        else -> result?.let { turnState(it.status) } ?: AndroidWorkerRuntime.TURN_ERROR
                    }
                    message.emit(
                        AndroidWorkerEvent(
                            sessionId = controlSessionId,
                            projectId = projectId,
                            assignmentId = assignmentId,
                            status = STATUS_IDLE,
                            kind = AndroidWorkerRuntime.KIND_TURN_END,
                            data = json("turn" to JsonPrimitive(turn), "inputIds" to inputIds, "status" to JsonPrimitive(state)),
                        ),
                    )
                } finally {
                    message.done.complete(Unit)
                    completeInterrupts(active)
                }
            }
        }

        /** True when a command names the binding of this session. */
        fun matches(command: WorkerCreate): Boolean =
            command.sessionId == controlSessionId &&
                command.assignmentId == assignmentId &&
                command.ticketId == ticketId &&
                command.logicalWorkspaceKey == logicalWorkspaceKey &&
                command.projectId == projectId
    }

}

/**
 * The state of a turn, in the vocabulary of the control plane.
 *
 * The runtime knows more states than the wire knows. A state that the wire does not know is
 * published as an error, so the wire never sees a state of its own.
 */
private fun turnState(status: TurnStatus): String {
    if (status == TurnStatus.COMPLETED) return AndroidWorkerRuntime.TURN_COMPLETED
    val name = status.toString().lowercase().replace("_", "")
    return when (name) {
        "aborted", "abort" -> "aborted"
        "blocked", "block" -> "blocked"
        "interrupted", "interrupt" -> "interrupted"
        "maxtokens", "maxtokenbudget", "max-tokens" -> "max-tokens"
        else -> AndroidWorkerRuntime.TURN_ERROR
    }
}

/** One message that waits in the queue of a session. */
private class QueuedMessage(
    val text: String,
    val inputIds: List<String>,
    val emit: (AndroidWorkerEvent) -> Unit,
    val done: CompletableDeferred<Unit>,
)

/**
 * The turn of a session that runs right now.
 *
 * The turn owns the job that runs it and the ids it consumed, so an interruption knows exactly
 * which turn it ends. The turn is also the promise that it really ended, so a caller may wait
 * for the end of the turn with a bound.
 */
private class ActiveTurn(val number: Long, val job: Job) {
    val done = CompletableDeferred<NodeCommandOutcome>()
}

/** The remembered outcome of a command. */
private class Remembered(val fingerprint: String, val outcome: NodeCommandOutcome)

/** The generations of a session, as the control plane counts them. */
private class Generations(
    val assignmentEpoch: Long,
    val sessionLifecycleEpoch: Long,
    val toolTokenVersion: Long,
) {
    /** The shape of the generations, so a repeated key can be told from a conflicting one. */
    fun fingerprint(): String = "$assignmentEpoch/$sessionLifecycleEpoch"
}

/** The logical route a message names. */
private class ModelSpec(val provider: String?, val model: String?)

/**
 * The command that creates the runtime of a session.
 *
 * The command carries the ticket of the work and the symbolic key of the workspace of the
 * control plane. Neither of them is a path of this device and neither of them is ever mounted.
 */
private class WorkerCreate(
    val sessionId: String,
    val projectId: String,
    val assignmentId: String,
    val ticketId: String,
    val logicalWorkspaceKey: String?,
    val workspace: String,
    val generations: Generations,
    val profileName: String?,
    val model: String?,
    val prompt: String?,
    val denied: Set<String>,
    /** True when the role profile of the session asks for the report of the state of the work. */
    val reportAllowed: Boolean,
    /** True when the role profile of the session asks for the tools of the controlled phone use. */
    val phoneUseTools: Set<String>,
    val permission: String,
    /**
     * The credential of the session of the control plane.
     *
     * The credential is not part of the shape of the command, so a rotated credential stays
     * the same command. It lives in the memory of the session and nowhere else.
     */
    val token: String?,
) {
    /** The shape of the command, so a repeated key can be told from a conflicting one. */
    fun fingerprint(): String = listOf(
        sessionId, projectId, assignmentId, ticketId, logicalWorkspaceKey.orEmpty(),
        generations.fingerprint(), workspace,
        profileName.orEmpty(), model.orEmpty(), prompt.orEmpty(),
        denied.sorted().joinToString(separator = ","),
        phoneUseTools.sorted().joinToString(separator = ","),
    ).joinToString(separator = "|")
}

/** The command that queues a message of a session. */
private class WorkerMessage(
    val sessionId: String,
    val text: String,
    val inputIds: List<String>,
    val router: ModelSpec?,
    val idempotencyKey: String,
) {
    /** The shape of the command, so a repeated key can be told from a conflicting one. */
    fun fingerprint(): String = listOf(
        sessionId, text, inputIds.joinToString(separator = ","),
        router?.provider.orEmpty(), router?.model.orEmpty(),
    ).joinToString(separator = "|")
}

/**
 * The empty workspace of a worker session.
 *
 * The mount table is empty, so the session sees no file of the device. The path of the
 * workspace root is a symbol and never names a directory of the device. The workspace of the
 * control plane is a path of the control plane and is never mounted here.
 */
private fun emptyWorkspace(): VfsFileSystem = VfsFileSystem(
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
 * The policy of the tools of a worker session.
 *
 * The worker grants almost nothing. The only operations the runtime needs are the read of a
 * virtual tool schema and the end of the turn, and both of them stay inside the virtual
 * workspace of the session. Every other tool, every file of the device and every device action
 * is denied.
 *
 * The one business operation of a worker session is the report of the state of its work. It is
 * granted only when the role profile of the session asks for it, and the report it makes is
 * written to the durable outbox before the call is allowed, so a session is never told that it
 * reported when it did not.
 */
private class WorkerPolicyHook(
    private val sessionId: String,
    private val denied: Set<String>,
    /** The gate of the report tool. It is null when the role profile does not ask for it. */
    private val report: AndroidWorkerReportGate?,
    /**
     * The gate of the tools of the controlled phone use.
     *
     * It is null unless the role profile of the session names the phone use and the node of this
     * device really installed a policy gate for it, so a session without it can never reach the
     * screen of the device.
     */
    private val phoneUse: PhoneUseToolGate? = null,
) : RuntimeHook {
    override suspend fun onPreToolUse(call: ToolUse, context: HookContext): HookDecision {
        if (context.sessionId != sessionId) {
            return HookDecision.Deny(reason = "Unknown worker session")
        }
        val internalOperation = when (call.source) {
            ToolSource.TERMINAL -> call.toolName == "finish"
            ToolSource.NATIVE_READ -> call.toolName == "read_file" && readsVirtualToolSchema(call.argumentsJson)
            else -> false
        }
        if (internalOperation) {
            // The internal operations of the runtime are the plumbing of a turn, not a tool of the
            // role, so the role never takes them away.
            return HookDecision.Allow()
        }
        if (call.source == ToolSource.BACKEND && AndroidWorkerReportTool.isCall(call.toolName)) {
            // The report tool is the only business operation of a session. The gate writes the
            // report to the outbox before the call is allowed, so an allowed call always has a
            // report that waits on the disk.
            val gate = report ?: return HookDecision.Deny(reason = REPORT_DENIED)
            val toolCallId = call.toolCallId.takeIf { it.isNotBlank() && it.length <= 512 }
                ?: return HookDecision.Deny(reason = REPORT_DENIED)
            val capture = gate.capture(call.argumentsJson, "${context.runId}/$toolCallId")
            return if (capture.queued) {
                HookDecision.Allow()
            } else {
                HookDecision.Deny(reason = REPORT_DENIED)
            }
        }
        if (call.source == ToolSource.BACKEND && PhoneUseTool.isCall(call.toolName)) {
            // The tools of the phone use are the only operations that reach the screen of this
            // device. They are allowed here only when the role profile of the session names them
            // and the policy store of this device allows the tool scope of this canonical
            // session. The arguments of the call are read here, before the call is allowed, and
            // the tool of the runtime then really runs the request. Everything else about the
            // request is decided by the engine, which reads the policy of the target and the
            // screen of right now.
            val gate = phoneUse ?: return HookDecision.Deny(reason = PHONE_USE_DENIED)
            val toolCallId = call.toolCallId.takeIf { it.isNotBlank() && it.length <= 512 }
                ?: return HookDecision.Deny(reason = PHONE_USE_DENIED)
            val capture = gate.capture(call.toolName, call.argumentsJson, "${context.runId}/$toolCallId")
            return if (capture.queued) {
                HookDecision.Allow()
            } else {
                HookDecision.Deny(reason = PHONE_USE_DENIED)
            }
        }
        if (call.toolName in denied) {
            return HookDecision.Deny(reason = "The tool is denied to the worker session")
        }
        return HookDecision.Deny(reason = "The worker session has no grant for this tool")
    }

    /** True when the read stays inside the virtual namespace of the tool schemas. */
    private fun readsVirtualToolSchema(arguments: String): Boolean {
        val values = runCatching { Json.parseToJsonElement(arguments) as? JsonObject }.getOrNull()
        val path = (values?.get("path") as? JsonPrimitive)?.content ?: return false
        return path.startsWith("/mcp/tools/") && path.endsWith("/schema.json")
    }

    companion object {
        /** The refusal of a report. It names no session, no ticket and no reason of the disk. */
        private const val REPORT_DENIED = "The worker session has no grant for this report"

        /** The refusal of the phone use. It names no session, no target and no reason of the policy. */
        private const val PHONE_USE_DENIED = "The worker session has no grant for the phone use"
    }
}

/**
 * Reads the command that creates the runtime of a session.
 *
 * The result is null when the command is malformed. A malformed command never reaches a
 * runtime, so a broken command never becomes a running session.
 */
private fun parseCreate(payload: JsonObject): WorkerCreate? {
    val sessionId = payload.requiredText("sessionId") ?: return null
    val assignmentId = payload.requiredText("assignmentId") ?: return null
    val ticketId = payload.requiredText("ticketId") ?: return null
    val workspace = payload.requiredText("workspace") ?: return null
    val projectId = payload.optionalText("projectId").orEmpty()
    val logicalWorkspaceKey = payload.optionalText("logicalWorkspaceKey")
    val generations = payload.generations() ?: return null
    val profile = payload.roleProfile() ?: return null
    // The session token is opaque. It is never logged and never part of the shape of the
    // command, so a rotated token stays the same command. It is kept in the memory of the
    // session, because it is the credential the control plane refreshes when it expires.
    val token = payload.requiredText("sessionToken", AndroidWorkerRuntime.MAX_TOKEN_LENGTH) ?: return null
    val prompt = payload.textValue("prompt", AndroidWorkerRuntime.MAX_PROMPT_LENGTH) ?: return null
    // The prompt of the command is the instruction of the turn. The prompt of the role profile
    // is the instruction of the session, so it is only used when the command carries none.
    val instructions = prompt.ifBlank { profile.prompt.orEmpty() }.takeIf { it.isNotBlank() }
    return WorkerCreate(
        sessionId = sessionId,
        projectId = projectId,
        assignmentId = assignmentId,
        ticketId = ticketId,
        logicalWorkspaceKey = logicalWorkspaceKey,
        workspace = workspace,
        generations = generations,
        profileName = profile.name,
        model = profile.model,
        prompt = instructions,
        denied = deniedTools(profile),
        reportAllowed = allowsReport(profile),
        phoneUseTools = phoneUseTools(profile),
        permission = profile.permission,
        token = token,
    )
}

/**
 * The tools that the role profile denies.
 *
 * The profile names the tools of the role and the tools it forbids. The worker owns no real
 * tool of its own, so every tool of the profile is denied by default: the tier of the profile
 * names what the control plane asks for, and it grants nothing here.
 *
 * The report of the state of the work is the one exception. When the profile asks for it, it
 * is not denied, so the session can report. Every other tool of the profile stays denied.
 */
private fun deniedTools(profile: RoleProfile): Set<String> {
    val denied = mutableSetOf<String>()
    denied += profile.deny
    val reportAllowed = allowsReport(profile)
    val phoneUseAllowed = phoneUseTools(profile)
    profile.tools.forEach { tool ->
        val report = reportAllowed && isReportToolName(tool)
        val phoneUse = PhoneUseTool.qualifiedNameOf(tool) in phoneUseAllowed
        if (!report && !phoneUse) denied += tool
    }
    return denied
}

/**
 * True when the role profile of a session asks for the tools of the controlled phone use.
 *
 * The profile grants the phone use only when it names it and does not forbid it. A profile that
 * names another tool only never reaches the screen of this device. Naming the phone use is not
 * enough on its own: the policy store of this device still has to allow the tool scope of the
 * session, and the engine still asks the gateway for every target.
 */
private fun phoneUseTools(profile: RoleProfile): Set<String> {
    if (profile.deny.any { it == "phone-use" || it == "phone_use" }) return emptySet()
    val role = profile.tools.mapNotNull(PhoneUseTool::qualifiedNameOf).toSet()
    val mandate = profile.mandateTools.mapNotNull(PhoneUseTool::qualifiedNameOf).toSet()
    val denied = profile.deny.mapNotNull(PhoneUseTool::qualifiedNameOf).toSet()
    return role.intersect(mandate) - denied
}

/**
 * True when the role profile of a session asks for the report of the state of the work.
 *
 * The profile grants the report only when it names it and does not forbid it. A profile that
 * names another tool only never reports, so the tool of the model stays out of the session.
 */
private fun allowsReport(profile: RoleProfile): Boolean {
    if (profile.deny.any { isReportToolName(it) }) return false
    return profile.tools.any { isReportToolName(it) }
}

/** True when the name of a tool is the name of the report tool. */
private fun isReportToolName(name: String): Boolean = AndroidWorkerReportTool.isProfileName(name)

/**
 * Reads the command that queues a message of a session.
 *
 * The result is null when the command is malformed. A malformed message never reaches the
 * queue of a session.
 */
private fun parseMessage(payload: JsonObject, idempotencyKey: String): WorkerMessage? {
    val sessionId = payload.requiredText("sessionId") ?: return null
    val text = payload.textValue("text", AndroidWorkerRuntime.MAX_TEXT_LENGTH) ?: return null
    if (text.isBlank()) return null
    val inputIds = payload.stringList("inputIds", AndroidWorkerRuntime.MAX_INPUT_IDS) ?: return null
    if (inputIds.size > AndroidWorkerRuntime.MAX_INPUT_IDS) return null
    val router = if ("routerModel" in payload) payload.routerModel() ?: return null else null
    return WorkerMessage(
        sessionId = sessionId,
        text = text,
        inputIds = inputIds,
        router = router,
        idempotencyKey = idempotencyKey,
    )
}

/**
 * The generations of a session.
 *
 * The generations are nested and counted as integers of the control plane. A string is not a
 * generation and a value outside of the safe range of the control plane is not a generation.
 */
private fun JsonObject.generations(): Generations? {
    val body = this["generations"] as? JsonObject ?: return null
    val assignmentEpoch = body.safeInteger("assignmentEpoch") ?: return null
    val sessionLifecycleEpoch = body.safeInteger("sessionLifecycleEpoch") ?: return null
    val toolTokenVersion = body.safeInteger("toolTokenVersion") ?: return null
    return Generations(assignmentEpoch, sessionLifecycleEpoch, toolTokenVersion)
}

/** An integer of the control plane, or null when the field is not one. */
private fun JsonObject.safeInteger(name: String): Long? {
    val primitive = this[name] as? JsonPrimitive ?: return null
    if (primitive is JsonNull) return null
    if (primitive.isString) return null
    val value = primitive.content.toLongOrNull() ?: return null
    if (value < 0 || value > AndroidWorkerRuntime.MAX_SAFE_INTEGER) return null
    return value
}

/**
 * The role profile of the command.
 *
 * The profile carries the name of the role, its prompt, its tools, its forbidden tools, its
 * tier and the model of the role. It carries no mandate of tools that must run, so no
 * obligation of that kind is read here.
 */
private class RoleProfile(
    val name: String?,
    val prompt: String?,
    val tools: List<String>,
    val mandateTools: List<String>,
    val deny: List<String>,
    val model: String?,
    val permission: String,
)

/**
 * Reads the role profile of a command, or null when the profile is malformed.
 *
 * The tier of the profile is a text of the wire. It is bounded, so a hostile body cannot make it
 * huge, and its value names no capability of this node: the tools of a session stay denied, because
 * the policy of the session only allows the internal operations of the runtime.
 */
private fun JsonObject.roleProfile(): RoleProfile? {
    val body = this["profile"] as? JsonObject ?: return null
    val name = body.optionalText("name")
    val prompt = body.textValue("prompt", AndroidWorkerRuntime.MAX_PROMPT_LENGTH)
    val tools = body.stringList("tools") ?: return null
    val deny = body.stringList("deny") ?: return null
    val mandateTools = if ("mandateTools" in body) body.stringList("mandateTools") ?: return null else emptyList()
    // The tier of the profile. It is bounded and it grants nothing here. Its value is never
    // compared to a name: the tier of the control plane names what it asks for, and this node
    // grants nothing of it.
    val permission = body.textValue("permission", AndroidWorkerRuntime.MAX_TIER_LENGTH) ?: return null
    val model = body.modelName()
    return RoleProfile(name, prompt, tools, mandateTools, deny, model, permission)
}

/**
 * The model of the role profile.
 *
 * The profile may name the model as a name or as an object that carries a name. The provider
 * of such an object is never read, because the endpoint of a model is a decision of this device
 * and never a decision of the control plane.
 */
private fun JsonObject.modelName(): String? {
    val element = this["model"] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive
    if (primitive != null) {
        if (primitive.isString) return primitive.content.trim().takeIf { it.isNotEmpty() }
        return null
    }
    val body = element as? JsonObject ?: return null
    val name = body.requiredText("model") ?: return null
    return name
}

/**
 * The route the router of a message names.
 *
 * The route is a strict object of a provider and a model. A message that names no route keeps
 * the route of its session.
 */
private fun JsonObject.routerModel(): ModelSpec? {
    val element = this["routerModel"] ?: return null
    if (element is JsonNull) return null
    val body = element as? JsonObject ?: return null
    val provider = body.requiredText("provider") ?: return null
    val model = body.requiredText("model") ?: return null
    return ModelSpec(provider, model)
}

/**
 * The list of the names of a field.
 *
 * A name that is absent gives an empty list, a name that carries something else than a list
 * gives null, so a malformed list is never read as an empty one.
 */
private fun JsonObject.stringList(name: String, limit: Int = AndroidWorkerRuntime.MAX_TOOLS): List<String>? {
    val element = this[name] ?: return emptyList()
    if (element is JsonNull) return emptyList()
    val array = element as? JsonArray ?: return null
    if (array.size > limit) return null
    val values = mutableListOf<String>()
    for (item in array) {
        val primitive = item as? JsonPrimitive ?: return null
        if (primitive is JsonNull) return null
        if (!primitive.isString) return null
        values += primitive.content.trim()
    }
    return values
}

/**
 * The text of a name, when the name carries one.
 *
 * The result is null when the name is absent or when it carries something else than a string.
 * A text that is empty is a text, so a blank prompt is read as a blank prompt.
 */
private fun JsonObject.textValue(name: String, limit: Int = AndroidWorkerRuntime.MAX_ID_LENGTH): String? {
    val element = this[name] ?: return null
    if (element is JsonNull) return null
    val primitive = element as? JsonPrimitive ?: return null
    if (!primitive.isString) return null
    if (primitive.content.length > limit) return null
    return primitive.content
}

/**
 * The text of a name, when the name carries a text that is not empty.
 *
 * The result is null when the name is absent, when it carries something else than a string or
 * when it carries a blank text.
 */
private fun JsonObject.requiredText(name: String, limit: Int = AndroidWorkerRuntime.MAX_ID_LENGTH): String? =
    textValue(name, limit)?.trim()?.takeIf { it.isNotEmpty() }

/** The text of a name, when the name carries a text that may be empty. */
private fun JsonObject.optionalText(name: String, limit: Int = AndroidWorkerRuntime.MAX_ID_LENGTH): String? =
    textValue(name, limit)?.trim()

/** A json body of the observations. */
private fun json(vararg pairs: Pair<String, JsonElement>): JsonObject =
    JsonObject(linkedMapOf(*pairs))
