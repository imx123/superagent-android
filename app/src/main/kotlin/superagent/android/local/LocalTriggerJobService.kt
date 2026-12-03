package superagent.android.local

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import cc.noharry.agent.TurnStatus
import cc.noharry.agent.spi.model.ModelClient
import java.io.File
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlin.coroutines.coroutineContext
import superagent.android.node.NodeProcess
import superagent.android.policy.PolicyLocalBridge
import superagent.android.worker.AndroidWorkerModelStore

/**
 * The request of the trusted surface of this device.
 *
 * The request carries the whole rule of the occurrence: the fixed prompt comes from the
 * configuration of this device and never from the content of a notification, of a message of
 * another app or of a page of the web. The request is answered by the app itself, so a
 * notification can never ask for a permission for itself.
 */
internal data class LocalTriggerScheduleRequest(
    /** The fixed id of the rule. */
    val ruleId: String,
    /** The fixed prompt of the rule. */
    val prompt: String,
    /** The model the occurrence runs with. */
    val model: LocalTriggerModel = LocalTriggerModel.CONFIGURED,
    /** True when the rule may use the tool of the local task. */
    val allowConfiguredTool: Boolean = false,
    /** The time the job waits before it runs. */
    val delayMillis: Long,
    /** The key that makes a repeated request idempotent. It may be empty. */
    val idempotencyKey: String? = null,
)

/** The answer of the scheduler of the local triggers. */
internal sealed interface LocalTriggerScheduleOutcome {
    /** The occurrence waits for its job. */
    data class Scheduled(val occurrence: LocalTriggerOccurrence, val jobId: Int) : LocalTriggerScheduleOutcome

    /** The occurrence was not scheduled. The reason is a fixed code. */
    data class Refused(val reason: String) : LocalTriggerScheduleOutcome
}

/** The answer of the cancel of an occurrence. */
internal sealed interface LocalTriggerCancelOutcome {
    /** The occurrence was cancelled. */
    data object Cancelled : LocalTriggerCancelOutcome

    /** The occurrence was cancelled before. */
    data object AlreadyCancelled : LocalTriggerCancelOutcome

    /** The occurrence is not known to this device. */
    data object UnknownOccurrence : LocalTriggerCancelOutcome

    /** The occurrence already ended in a terminal state. */
    data object AlreadyFinished : LocalTriggerCancelOutcome

    /** The occurrence could not be cancelled. The reason is a fixed code. */
    data class Refused(val reason: String) : LocalTriggerCancelOutcome
}

/**
 * The scheduler of the local triggers of this device.
 *
 * The scheduler hands one occurrence of a rule to the platform. The job of the platform carries
 * the id of the occurrence and the revision of its rule and nothing else: the prompt of the
 * rule, the tool of the rule and the model of the rule stay in the private directory of the app
 * and are read there when the job runs.
 *
 * A job of the platform is one shot and inexact. It waits for its moment, it runs once and it
 * is persisted, so a restart of the device does not lose the occurrence. The platform never
 * needs an exact alarm for it and the app never asks for one.
 */
internal object LocalTriggerJobs {

    /** The extra of the job that carries the id of the occurrence. */
    const val EXTRA_OCCURRENCE_ID = "superagent.android.local.extra.OCCURRENCE_ID"

    /** The extra of the job that carries the revision of the rule of the occurrence. */
    const val EXTRA_REVISION = "superagent.android.local.extra.REVISION"

    /** The largest number of jobs of the platform. */
    const val MAX_JOB_ID = 1_000_000_000

    /** The ledger of the local triggers of this device. */
    fun ledger(context: Context): LocalTriggerLedger =
        LocalTriggerLedger.open(File(context.noBackupFilesDir, LocalTriggerLedger.DIRECTORY_NAME))

    /**
     * Schedules one occurrence of a rule.
     *
     * The rule is written to the ledger before the job is handed to the platform, so a job that
     * the platform runs always finds the rule it belongs to. A request that fails is explicit:
     * the answer names the reason and the occurrence of a failed request never waits for a job
     * that does not exist.
     */
    fun schedule(context: Context, request: LocalTriggerScheduleRequest): LocalTriggerScheduleOutcome {
        if (request.delayMillis < 0 || request.allowConfiguredTool) {
            return LocalTriggerScheduleOutcome.Refused(REFUSED_INVALID_RULE)
        }
        val scheduler = context.getSystemService(JobScheduler::class.java)
            ?: return LocalTriggerScheduleOutcome.Refused(REFUSED_NO_SCHEDULER)
        val ledger = ledger(context)
        val occurrence = try {
            val rule = LocalTriggerRule(request.ruleId, request.prompt, request.allowConfiguredTool)
            ledger.scheduleRule(rule, request.model, request.idempotencyKey)
        } catch (failure: IllegalArgumentException) {
            return LocalTriggerScheduleOutcome.Refused(REFUSED_INVALID_RULE)
        } catch (failure: LocalTriggerStoreException) {
            return LocalTriggerScheduleOutcome.Refused(REFUSED_LEDGER)
        } ?: return LocalTriggerScheduleOutcome.Refused(REFUSED_RULE_UNAVAILABLE)
        val jobId = jobIdOf(occurrence.sequence)
        if (ledger.stateOf(occurrence.id) != LocalTriggerState.SCHEDULED) {
            return LocalTriggerScheduleOutcome.Refused(REFUSED_ALREADY_RECORDED)
        }
        if (scheduler.getPendingJob(jobId)?.extras?.getString(EXTRA_OCCURRENCE_ID) == occurrence.id) {
            return LocalTriggerScheduleOutcome.Scheduled(occurrence, jobId)
        }
        val job = try {
            JobInfo.Builder(jobId, ComponentName(context, LocalTriggerJobService::class.java))
                .setMinimumLatency(request.delayMillis)
                .apply {
                    if (request.model == LocalTriggerModel.CONFIGURED) setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                }
                .setPersisted(true)
                .setExtras(extrasOf(occurrence))
                .build()
        } catch (failure: IllegalArgumentException) {
            ledger.abort(occurrence.id, LocalTriggerState.FAILED, SUMMARY_SCHEDULE_FAILED)
            return LocalTriggerScheduleOutcome.Refused(REFUSED_INVALID_JOB)
        }
        try {
            if (scheduler.schedule(job) != JobScheduler.RESULT_SUCCESS) {
                ledger.abort(occurrence.id, LocalTriggerState.FAILED, SUMMARY_SCHEDULE_REFUSED)
                return LocalTriggerScheduleOutcome.Refused(REFUSED_SCHEDULER)
            }
        } catch (failure: SecurityException) {
            ledger.abort(occurrence.id, LocalTriggerState.FAILED, SUMMARY_SCHEDULE_REFUSED)
            return LocalTriggerScheduleOutcome.Refused(REFUSED_PERMISSION)
        } catch (failure: RuntimeException) {
            ledger.abort(occurrence.id, LocalTriggerState.FAILED, SUMMARY_SCHEDULE_REFUSED)
            return LocalTriggerScheduleOutcome.Refused(REFUSED_SCHEDULER)
        }
        return LocalTriggerScheduleOutcome.Scheduled(occurrence, jobId)
    }

    /**
     * Cancels one occurrence.
     *
     * The cancel is idempotent: an occurrence that was cancelled before is cancelled again
     * without an error and without a second effect. An occurrence that runs already is left to
     * the platform, which stops the job of the occurrence.
     */
    fun cancel(context: Context, occurrenceId: String): LocalTriggerCancelOutcome {
        val ledger = ledger(context)
        val occurrence = ledger.occurrence(occurrenceId)
            ?: return LocalTriggerCancelOutcome.UnknownOccurrence
        val scheduler = context.getSystemService(JobScheduler::class.java)
            ?: return LocalTriggerCancelOutcome.Refused(REFUSED_NO_SCHEDULER)
        val cancelledBeforeStart = ledger.abort(occurrenceId, LocalTriggerState.CANCELLED, SUMMARY_CANCELLED)
        if (!cancelledBeforeStart && ledger.stateOf(occurrenceId) != LocalTriggerState.CLAIMED) {
            return when (ledger.stateOf(occurrenceId)) {
                LocalTriggerState.CANCELLED -> LocalTriggerCancelOutcome.AlreadyCancelled
                null -> LocalTriggerCancelOutcome.UnknownOccurrence
                else -> LocalTriggerCancelOutcome.AlreadyFinished
            }
        }
        try {
            scheduler.cancel(jobIdOf(occurrence.sequence))
        } catch (failure: Exception) {
            return LocalTriggerCancelOutcome.Refused(REFUSED_SCHEDULER)
        }
        return LocalTriggerCancelOutcome.Cancelled
    }

    /** The id of the job of the platform that belongs to an occurrence. */
    fun jobIdOf(sequence: Long): Int = (((sequence - 1L) % MAX_JOB_ID).toInt()) + 1

    /** The extras of the job of the platform. */
    private fun extrasOf(occurrence: LocalTriggerOccurrence): PersistableBundle = PersistableBundle().apply {
        putString(EXTRA_OCCURRENCE_ID, occurrence.id)
        putLong(EXTRA_REVISION, occurrence.ruleRevision)
    }

    /** The refusal of a rule that is not usable. */
    const val REFUSED_INVALID_RULE = "invalid-rule"

    /** The refusal of a rule that may not run. */
    const val REFUSED_RULE_UNAVAILABLE = "rule-unavailable"
    const val REFUSED_LEDGER = "local-ledger-unavailable"
    const val REFUSED_ALREADY_RECORDED = "occurrence-already-recorded"

    /** The refusal of a device without the scheduler of the platform. */
    const val REFUSED_NO_SCHEDULER = "no-scheduler"

    /** The refusal of a job that is not usable. */
    const val REFUSED_INVALID_JOB = "invalid-job"

    /** The refusal of the platform. */
    const val REFUSED_PERMISSION = "permission-refused"

    /** The refusal of the scheduler of the platform. */
    const val REFUSED_SCHEDULER = "scheduler-refused"

    /** The summary of an occurrence whose job could not be built. */
    const val SUMMARY_SCHEDULE_FAILED = "the job of the occurrence could not be built"

    /** The summary of an occurrence whose job was refused. */
    const val SUMMARY_SCHEDULE_REFUSED = "the platform refused the job of the occurrence"

    /** The summary of an occurrence that was cancelled. */
    const val SUMMARY_CANCELLED = "the occurrence was cancelled"
}

/**
 * The headless entry of the timed local work of this device.
 *
 * The service runs the occurrences of the rules of this device. It is started by the platform
 * and never by the app, so it needs no foreground service and no notification of its own.
 *
 * The callback of the platform arrives on the main thread and it only reads the extras of the
 * job and hands the work to a background coroutine, so the main thread is never held by a run.
 * Every invocation finishes its job exactly once and a callback of an invocation that was
 * replaced never touches the invocation that replaced it.
 *
 * The service never starts a foreground service, never asks for an exact alarm and never asks
 * for an accessibility privilege. The work of an occurrence is local, it uses the model of this
 * device and it reaches no device operation.
 */
class LocalTriggerJobService : JobService() {

    /** The lock of the invocations that run right now. */
    private val lock = Any()

    /** The invocations that run right now, by the id of their occurrence. */
    private val invocations = HashMap<String, Invocation>()

    /** The scope that runs the occurrences. It never runs on the main thread. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * The platform hands one occurrence to the service.
     *
     * The callback only reads the extras and starts the background work, so it returns at once.
     * The work is not finished here, so the answer of the callback is true.
     */
    override fun onStartJob(params: JobParameters): Boolean {
        val occurrenceId = params.extras?.getString(LocalTriggerJobs.EXTRA_OCCURRENCE_ID)
        val revision = params.extras?.getLong(LocalTriggerJobs.EXTRA_REVISION, -1L) ?: -1L
        if (occurrenceId.isNullOrBlank() || revision < 0L) {
            // A job that carries no occurrence of this app is not ours to run.
            return false
        }
        val holder = AtomicReference<Invocation?>(null)
        val job = scope.launch(start = CoroutineStart.LAZY) {
            holder.get()?.let { invocation -> execute(invocation) }
        }
        val invocation = Invocation(occurrenceId, revision, params, job)
        holder.set(invocation)
        synchronized(lock) {
            if (occurrenceId in invocations) {
                job.cancel()
                return false
            }
            invocations[occurrenceId] = invocation
        }
        job.start()
        return true
    }

    /**
     * The platform stopped the job.
     *
     * The work of the occurrence is cancelled, so the turn of the model really ends. The job is
     * not rescheduled: the occurrence of the platform is ended and the ledger records it, so a
     * later job of the same occurrence never runs it a second time.
     */
    override fun onStopJob(params: JobParameters): Boolean {
        val occurrenceId = params.extras?.getString(LocalTriggerJobs.EXTRA_OCCURRENCE_ID)
        val invocation = occurrenceId?.let { id ->
            synchronized(lock) {
                invocations[id]?.takeIf { it.params.jobId == params.jobId }?.also { invocations.remove(id) }
            }
        }
            ?: return false
        synchronized(invocation) { invocation.stopped = true }
        invocation.job.cancel(CancellationException("The platform stopped the job"))
        val app = applicationContext
        stopScope.launch {
            runCatching {
                LocalTriggerJobs.ledger(app).abort(
                    invocation.occurrenceId, LocalTriggerState.CANCELLED, LocalTriggerJobs.SUMMARY_CANCELLED,
                )
            }
        }
        return false
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /**
     * Runs one occurrence of a rule.
     *
     * The ledger decides whether the occurrence may run at all: an occurrence that is unknown,
     * that was claimed before, whose rule was revoked or whose rule changed after it was
     * scheduled never runs. The occurrence is claimed in the ledger before the runtime of the
     * task is touched, so a redelivery of the platform and a new process never run it twice.
     */
    private suspend fun execute(invocation: Invocation) {
        val ledger = LocalTriggerJobs.ledger(applicationContext)
        try {
            coroutineContext.ensureActive()
            // A claim of a process that is gone is an ambiguous death. The occurrence is ended
            // and never run again.
            ledger.abandonForeignClaims(NodeProcess.bootId)
            when (val admission = ledger.admit(invocation.occurrenceId, invocation.revision)) {
                is LocalTriggerAdmission.Admitted -> runRule(ledger, invocation, admission.rule)
                LocalTriggerAdmission.AlreadyClaimed -> Unit
                LocalTriggerAdmission.AlreadyFinished -> Unit
                LocalTriggerAdmission.UnknownOccurrence -> Unit
                else -> ledger.abort(
                    invocation.occurrenceId,
                    LocalTriggerState.SKIPPED,
                    summaryOf(admission),
                )
            }
        } catch (cancellation: CancellationException) {
            ledger.abort(invocation.occurrenceId, LocalTriggerState.CANCELLED, LocalTriggerJobs.SUMMARY_CANCELLED)
            throw cancellation
        } catch (failure: Exception) {
            ledger.abort(invocation.occurrenceId, LocalTriggerState.FAILED, "error:" + failure.javaClass.simpleName)
        } finally {
            synchronized(lock) {
                if (invocations[invocation.occurrenceId] === invocation) invocations.remove(invocation.occurrenceId)
            }
            finish(invocation)
        }
    }

    /**
     * Runs the rule of an occurrence that was admitted.
     *
     * The model is asked for before the occurrence is claimed, so an occurrence that has no
     * model is reported and never claims itself. The task of the occurrence carries no tool, so
     * the run reaches no device operation.
     */
    private suspend fun runRule(
        ledger: LocalTriggerLedger,
        invocation: Invocation,
        rule: LocalTriggerRuleRecord,
    ) {
        val model = resolveModel(rule)
        if (model == null) {
            ledger.abort(invocation.occurrenceId, LocalTriggerState.FAILED, SUMMARY_MODEL_UNAVAILABLE)
            return
        }
        coroutineContext.ensureActive()
        val claimed = ledger.claim(invocation.occurrenceId, invocation.revision, NodeProcess.bootId)
        if (claimed == null) {
            when (val current = ledger.admit(invocation.occurrenceId, invocation.revision)) {
                LocalTriggerAdmission.StaleRevision, LocalTriggerAdmission.SupersededRule, LocalTriggerAdmission.RevokedRule ->
                    ledger.abort(invocation.occurrenceId, LocalTriggerState.SKIPPED, summaryOf(current))
                else -> Unit
            }
            return
        }
        try {
            coroutineContext.ensureActive()
            val result = LocalTaskController(tool = null, policy = PolicyLocalBridge.open(applicationContext)).use { tasks ->
                val trigger = LocalTriggerController(
                    tasks = tasks,
                    rules = LocalTriggerRuleReader { id -> claimed.rule.takeIf { claimed.id == id } },
                    model = { model },
                )
                trigger.fireScheduledRule(claimed.id, invocation.occurrenceId)
            }
            coroutineContext.ensureActive()
            ledger.finish(invocation.occurrenceId, stateOf(result), summaryOf(result))
        } catch (cancellation: CancellationException) {
            ledger.finish(invocation.occurrenceId, LocalTriggerState.CANCELLED, LocalTriggerJobs.SUMMARY_CANCELLED)
            throw cancellation
        } catch (failure: Exception) {
            ledger.finish(invocation.occurrenceId, LocalTriggerState.FAILED, "error:" + failure.javaClass.simpleName)
        }
    }

    /**
     * The model of an occurrence.
     *
     * The configured model is the route that was provisioned on this device. It is null when
     * nothing was provisioned or when the route cannot be opened, so the occurrence is
     * reported instead of talking to an endpoint that is not configured here.
     */
    private fun resolveModel(rule: LocalTriggerRuleRecord): ModelClient? = when (rule.model) {
        LocalTriggerModel.CONFIGURED -> AndroidWorkerModelStore(applicationContext).createClient(null, null)
        LocalTriggerModel.FIXTURE -> LocalTriggerFixtureModel()
    }

    /**
     * Finishes the job of the platform.
     *
     * The job is finished exactly once per invocation. An invocation that the platform stopped
     * is not finished here, because the platform ended it already.
     */
    private fun finish(invocation: Invocation) {
        val shouldFinish = synchronized(invocation) {
            if (invocation.finished || invocation.stopped) {
                false
            } else {
                invocation.finished = true
                true
            }
        }
        if (!shouldFinish) return
        try {
            jobFinished(invocation.params, false)
        } catch (failure: Exception) {
            // The platform ended the job already. The occurrence keeps its outcome.
        }
    }

    /** One invocation of the service. */
    private class Invocation(
        /** The id of the occurrence the invocation runs. */
        val occurrenceId: String,
        /** The revision of the rule the invocation was scheduled under. */
        val revision: Long,
        /** The parameters of the job of the platform. */
        val params: JobParameters,
        /** The work of the invocation. */
        val job: Job,
    ) {
        /** True once the job of the platform was finished. */
        var finished = false

        /** True once the platform stopped the invocation. */
        var stopped = false
    }

    private companion object {
        val stopScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        /** The summary of an occurrence whose model is not configured on this device. */
        const val SUMMARY_MODEL_UNAVAILABLE = "the model of this device is not configured"
    }
}

/**
 * The terminal state of a run of the trigger controller.
 *
 * The state names what happened, never what the model answered.
 */
private fun stateOf(result: LocalTriggerResult): LocalTriggerState = when (result) {
    is LocalTriggerResult.Completed -> if (result.result.status == TurnStatus.COMPLETED) {
        LocalTriggerState.COMPLETED
    } else {
        LocalTriggerState.FAILED
    }
    LocalTriggerResult.UnknownRule -> LocalTriggerState.SKIPPED
    LocalTriggerResult.Duplicate -> LocalTriggerState.SKIPPED
    LocalTriggerResult.ModelUnavailable -> LocalTriggerState.FAILED
    LocalTriggerResult.ToolUnavailable -> LocalTriggerState.FAILED
}

/**
 * The summary of a run of the trigger controller.
 *
 * The summary is short and it names the state of the turn, never the answer of the model.
 */
private fun summaryOf(result: LocalTriggerResult): String = when (result) {
    is LocalTriggerResult.Completed -> "turn=" + result.result.status.toString().lowercase().replace("_", "")
    else -> result.javaClass.simpleName
}

/**
 * The summary of an admission that was refused.
 *
 * The summary names the reason of the refusal and never the content of a rule.
 */
private fun summaryOf(admission: LocalTriggerAdmission): String = when (admission) {
    LocalTriggerAdmission.UnknownOccurrence -> "the occurrence is not known to this device"
    LocalTriggerAdmission.UnknownRule -> "the rule of the occurrence is not known to this device"
    LocalTriggerAdmission.StaleRevision -> "the revision of the job does not match the occurrence"
    LocalTriggerAdmission.SupersededRule -> "the rule changed after the occurrence was scheduled"
    LocalTriggerAdmission.RevokedRule -> "the rule was revoked on this device"
    LocalTriggerAdmission.AlreadyClaimed -> "the occurrence was claimed before"
    LocalTriggerAdmission.AlreadyFinished -> "the occurrence ended before"
    is LocalTriggerAdmission.Admitted -> "the occurrence may run"
}
