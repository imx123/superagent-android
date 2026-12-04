package superagent.android.local.interactive

import android.content.Context
import cc.noharry.agent.spi.model.ModelClient
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import superagent.android.local.LocalTaskController
import superagent.android.nativecapability.LocalDeviceTool
import superagent.android.nativecapability.LocalDeviceToolSwitch
import superagent.android.policy.PolicyLocalBridge
import superagent.android.worker.AndroidWorkerModelStore

/**
 * Runs one local task of this device.
 *
 * The runner is the only place that builds a runtime, and it builds it for exactly one run:
 * the controller is closed on every exit, so a cancelled or failed run leaves no runtime behind.
 */
internal fun interface LocalTaskRunner {
    suspend fun run(prompt: String): LocalTaskRunOutcome
}

/**
 * The runner of the device.
 *
 * A turn carries no tool at all unless the user of this device turned the switch of the local
 * device tool on for this turn, so by default the model can never reach a device operation. A
 * turn that carries the tool registers exactly that one tool, binds its gate to the session of
 * the turn and grants it for that session only. The policy it reads is the local scope of this
 * device. The model is the one that was configured on this device: nothing here names a
 * provider, an endpoint or an environment.
 */
internal class DeviceLocalTaskRunner(private val context: Context) : LocalTaskRunner {

    override suspend fun run(prompt: String): LocalTaskRunOutcome {
        val store=AndroidWorkerModelStore(context)
        val source=superagent.android.nativecapability.NativeCapabilityStore(context)
        // Construct this turn's client from the same decrypted immutable route we compare to the foreground grant.
        val route=runCatching{store.read()}.getOrNull() ?: return LocalTaskRunOutcome.Failed(MISSING_MODEL, needsModelConfiguration=true)
        val meta=superagent.android.worker.AndroidWorkerModelRouteMeta(route.provider,route.model,route.baseUrl,route.tlsFingerprint)
        val selected=source.selectedCalendarId
        val permit = LocalDeviceToolSwitch.takeNext(LocalDeviceToolSwitch.Binding(selected,meta))
        var controller: LocalTaskController? = null
        return try {
            val client: ModelClient = superagent.android.worker.AndroidWorkerOpenAiClient(route)
            val tool = permit?.takeIf { it.get() }?.let { token->LocalDeviceTool.tool(context) {
                token.get() && source.selectedCalendarId==selected && runCatching{store.readMeta()==meta}.getOrDefault(false)
            } }
            val owner = LocalTaskController(tool = tool, policy = PolicyLocalBridge.open(context))
            controller = owner
            val task = owner.createTask(client)
            if (tool != null && permit != null) {
                tool.gate?.bind(task.sessionId.value)
                LocalDeviceToolSwitch.attach(owner, task.sessionId, permit)
            }
            LocalTaskTurnProjection.of(owner.run(task.sessionId, prompt))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            LocalTaskTurnProjection.ofFailure(failure)
        } finally {
            permit?.let(LocalDeviceToolSwitch::end)
            runCatching { controller?.close() }
        }
    }

    private companion object {
        const val MISSING_MODEL = "尚未在本机配置模型，请先在下方“模型设置”中保存。"
        const val UNREADABLE_MODEL = "本机保存的模型设置无法解密，请重新填写并保存。"
    }
}

/**
 * Starts and cancels the runs of one session.
 *
 * A start is admitted by the session first, so a second tap while a run is in flight never
 * reaches the model. The run itself lives in the scope of the launcher, which belongs to the
 * process and not to a screen: a rotation or a reopen of the screen observes the same run
 * instead of starting a second one.
 */
internal class LocalTaskLauncher(
    private val session: LocalTaskSession,
    private val scope: CoroutineScope,
) {
    private val lock = Any()
    private var job: Job? = null

    /** Admits and starts one run, or refuses it without touching the model. */
    fun start(runner: LocalTaskRunner, prompt: String): LocalTaskStart {
        val (admitted, started) = synchronized(lock) {
            val start = session.tryStart(prompt)
            if (start !is LocalTaskStart.Admitted || !session.isActive(start.id)) return start
            val pending = scope.launch(start = CoroutineStart.LAZY) {
                val outcome = try {
                    runner.run(prompt)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    LocalTaskTurnProjection.ofFailure(failure)
                }
                session.complete(start.id, outcome)
            }
            job = pending
            pending.invokeOnCompletion { cause ->
                synchronized(lock) { if (job === pending) job = null }
                if (cause is CancellationException) session.complete(start.id, LocalTaskRunOutcome.Cancelled)
            }
            start to pending
        }
        started.start()
        return admitted
    }

    /**
     * Cancels the run that is in flight.
     *
     * The session records the cancellation first, so the screen shows it right away, and the
     * job of the run is cancelled afterwards. The result is false when nothing runs.
     */
    fun cancel(): Boolean {
        val cancelled = synchronized(lock) {
            val jobToCancel = job
            if (!session.cancel()) return false
            jobToCancel
        }
        cancelled?.cancel()
        return true
    }
}

/**
 * The one session and the one launcher of this process.
 *
 * The session is opened once, with the history of this device: the private directory of the app,
 * outside of the backup. Every later call returns the very same session and the very same
 * launcher, so a rotation or a reopen of the screen observes the run that is already in flight
 * instead of starting a second one, and a run that is in flight keeps writing to the ledger it
 * started with.
 */
internal object LocalTaskSessionHolder {

    /** The lock of the holder. */
    private val lock = Any()

    /** The directory of the history, inside the private directory of the app and outside of the backup. */
    private const val HISTORY_DIRECTORY = "local-task-history"

    /** The name of the file of the history. */
    private const val HISTORY_FILE = "history.json"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var session: LocalTaskSession? = null
    private var launcher: LocalTaskLauncher? = null

    /** The session of this process, opened with the history of this device. */
    fun session(context: Context): LocalTaskSession = synchronized(lock) {
        session ?: LocalTaskSession(
            history = LocalTaskHistoryStore(File(File(context.noBackupFilesDir, HISTORY_DIRECTORY), HISTORY_FILE)),
        ).also { session = it }
    }

    /** The launcher of this process, bound to the one session. */
    fun launcher(context: Context): LocalTaskLauncher = synchronized(lock) {
        launcher ?: LocalTaskLauncher(session(context), scope).also { launcher = it }
    }
}
