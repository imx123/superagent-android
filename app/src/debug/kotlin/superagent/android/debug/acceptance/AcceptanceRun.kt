package superagent.android.debug.acceptance

import android.content.Context
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import superagent.android.node.NodeConnectionService

/** Everything the screen shows about a run. */
internal data class AcceptanceRunView(
    /** What the phone is doing. */
    val phase: AcceptanceRunPhase = AcceptanceRunPhase.IDLE,
    /** The one line the user reads. */
    val message: String = "",
    /** The last status the host reported. */
    val status: AcceptanceStatus? = null,
    /** How long the run has been going on. */
    val elapsedMs: Long = 0L,
    /** The refusal that ended the run, when there is one. */
    val error: AcceptanceError? = null,
    /** The decision of the host, when the run is over. */
    val outcome: AcceptanceOutcome? = null,
    /** The lines about what the preparation did. */
    val notes: List<String> = emptyList(),
)

/**
 * The runner of one acceptance.
 *
 * The runner prepares the device, starts the real node service of the app and then asks the
 * host for the status of the run, again and again, with the pace a person can follow. The
 * cadence is three seconds while the host answers and it grows up to ten seconds while the host
 * does not answer, so a busy phone does not hammer the host and a lost connection does not end
 * the run at once.
 *
 * The run ends when the host names a terminal state, when the user stops it, when the deadline
 * is over or when something refuses that cannot pass, for example a certificate that does not
 * match the pinned fingerprint.
 *
 * The runner never decides that the acceptance passed. It shows the state of the host and the
 * decision that follows from it, and a step that needs a person stays untested.
 */
internal class AcceptanceRun(
    private val context: Context,
    private val publish: (AcceptanceRunView) -> Unit,
) {

    /** The thread of the run. */
    @Volatile
    private var worker: Thread? = null

    /** True while the user asked the run to stop. */
    private val stopped = AtomicBoolean(false)

    @Volatile
    private var statusClient: AcceptanceStatusClient? = null

    /**
     * Starts a run.
     *
     * A run that is already going on is not started a second time, so the button cannot open
     * two connections to the host.
     */
    fun start(pairing: AcceptancePairing, useFixtureModel: Boolean, useExistingModel: Boolean) {
        if (worker != null) return
        stopped.set(false)
        val thread = Thread(
            { work(pairing, useFixtureModel, useExistingModel) },
            "acceptance-run",
        )
        thread.isDaemon = true
        worker = thread
        thread.start()
    }

    /** Asks the run to stop. The summary of the run is shown anyway. */
    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        publish(AcceptanceRunView(phase = AcceptanceRunPhase.STOPPING, message = "正在停止验收…"))
        statusClient?.cancel()
    }

    // --------------------------------------------------------------- worker

    private fun work(
        pairing: AcceptancePairing,
        useFixtureModel: Boolean,
        useExistingModel: Boolean,
    ) {
        val startedAt = SystemClock.elapsedRealtime()
        val provisioning = AcceptanceProvisioning(context)
        var provisioningStarted = false
        var serviceStarted = false
        var notes: List<String> = emptyList()
        var finalView: AcceptanceRunView? = null
        try {
            if (stopped.get()) return
            if (NodeConnectionService.snapshot().running) {
                throw AcceptanceError("service_busy", "节点服务还在运行，等它结束后可直接再开始。")
            }
            publish(AcceptanceRunView(phase = AcceptanceRunPhase.PREPARING, message = "正在准备本次验收…"))
            provisioningStarted = true
            val preparation = provisioning.prepare(
                pairing = pairing,
                useFixtureModel = useFixtureModel,
                useExistingModel = useExistingModel,
            )
            notes = preparation.notes
            if (stopped.get()) return
            publish(
                AcceptanceRunView(
                    phase = AcceptanceRunPhase.PREPARING,
                    message = "准备完成，正在启动节点服务…",
                    notes = notes,
                ),
            )
            if (!NodeConnectionService.start(context)) {
                throw AcceptanceError(
                    "service_start_refused",
                    "系统没有允许启动节点服务，请让应用保持在前台再试一次。",
                )
            }
            serviceStarted = true
            val client = AcceptanceStatusClient(
                endpoint = pairing.endpoint,
                fingerprint = pairing.fingerprint,
                credential = pairing.credential,
                runId = pairing.runId,
            )
            statusClient = client
            if (stopped.get()) client.cancel()
            finalView = poll(client, startedAt, notes)
        } catch (failure: AcceptanceError) {
            finalView = AcceptanceRunView(
                phase = AcceptanceRunPhase.FINISHED,
                message = "验收没有跑完。",
                error = failure,
                elapsedMs = elapsedSince(startedAt),
                notes = notes,
            )
        } catch (failure: Exception) {
            finalView = AcceptanceRunView(
                phase = AcceptanceRunPhase.FINISHED,
                message = "验收中断。",
                error = AcceptanceError(
                    "internal_error",
                    "验收中断（${failure.javaClass.simpleName}）。",
                ),
                elapsedMs = elapsedSince(startedAt),
                notes = notes,
            )
        } finally {
            try {
                statusClient?.close()
            } finally {
                statusClient = null
            }
            if (serviceStarted) NodeConnectionService.stop(context)
            val cleanup = if (provisioningStarted) runCatching { provisioning.finish(pairing.runId) } else null
            val result = finalView ?: AcceptanceRunView(
                phase = AcceptanceRunPhase.FINISHED,
                message = "验收已由用户中止。",
                elapsedMs = elapsedSince(startedAt),
                notes = notes,
            )
            publish(if (cleanup?.isFailure == true) {
                result.copy(notes = result.notes + "本轮凭据清理未完成，下一次开始时会重试。")
            } else result)
            worker = null
        }
    }

    /**
     * Asks the host for the status of the run, again and again.
     *
     * The last status is kept, so a temporary failure of the network does not empty the list of
     * the steps on the screen. The view of the end of the run is returned to the caller, so it
     * is published after the cleanup of the run.
     */
    private fun poll(client: AcceptanceStatusClient, startedAt: Long, notes: List<String>): AcceptanceRunView {
        var failures = 0
        var lastStatus: AcceptanceStatus? = null
        while (!stopped.get()) {
            val elapsed = elapsedSince(startedAt)
            if (elapsed > DEADLINE_MS) {
                return AcceptanceRunView(
                    phase = AcceptanceRunPhase.FINISHED,
                    message = "验收超时，主机没有给出终态。",
                    status = lastStatus,
                    error = AcceptanceError(
                        "timeout",
                        "超过 $DEADLINE_MINUTES 分钟仍然没有拿到终态，未完成的步骤按未验证处理。",
                    ),
                    elapsedMs = elapsed,
                    notes = notes,
                )
            }
            val view = try {
                val status = client.fetch()
                failures = 0
                lastStatus = status
                val outcome = AcceptanceStatusProtocol.decide(status)
                AcceptanceRunView(
                    phase = if (outcome == AcceptanceOutcome.CONTINUE) {
                        AcceptanceRunPhase.RUNNING
                    } else {
                        AcceptanceRunPhase.FINISHED
                    },
                    message = if (outcome == AcceptanceOutcome.CONTINUE) "验收进行中…" else "验收已结束。",
                    status = status,
                    elapsedMs = elapsed,
                    outcome = if (outcome == AcceptanceOutcome.CONTINUE) null else outcome,
                    notes = notes,
                )
            } catch (failure: AcceptanceError) {
                if (stopped.get()) break
                if (!failure.retryable) throw failure
                failures++
                AcceptanceRunView(
                    phase = AcceptanceRunPhase.RUNNING,
                    message = "暂时拿不到主机状态，正在重试（第 $failures 次）。",
                    status = lastStatus,
                    elapsedMs = elapsed,
                    error = failure,
                    notes = notes,
                )
            }
            if (view.outcome != null) return view
            publish(view)
            sleep(pollDelay(failures))
        }
        return AcceptanceRunView(
            phase = AcceptanceRunPhase.FINISHED,
            message = "验收已由用户中止。",
            status = lastStatus,
            elapsedMs = elapsedSince(startedAt),
            notes = notes,
        )
    }

    /** The wait between two questions to the host. */
    private fun pollDelay(failures: Int): Long {
        if (failures <= 0) return POLL_INTERVAL_MS
        val slowed = POLL_INTERVAL_MS + failures * POLL_BACKOFF_STEP_MS
        return minOf(slowed, MAX_POLL_INTERVAL_MS)
    }

    /**
     * Waits, but only as long as the user did not ask the run to stop.
     *
     * The wait is cut into small pieces, so a stop is answered at once and not after the rest
     * of the interval.
     */
    private fun sleep(millis: Long) {
        var remaining = millis
        while (remaining > 0L && !stopped.get()) {
            val slice = minOf(SLEEP_SLICE_MS, remaining)
            try {
                Thread.sleep(slice)
            } catch (interrupted: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
            remaining -= slice
        }
    }

    private fun elapsedSince(startedAt: Long): Long = SystemClock.elapsedRealtime() - startedAt

    companion object {
        /** The pause between two questions to the host. */
        const val POLL_INTERVAL_MS = 3_000L

        /** How much a pause grows after every failure. */
        const val POLL_BACKOFF_STEP_MS = 2_000L

        /** The longest pause between two questions to the host. */
        const val MAX_POLL_INTERVAL_MS = 10_000L

        /** The deadline of a run. */
        const val DEADLINE_MS = 15L * 60L * 1000L

        /** The deadline of a run in minutes. */
        const val DEADLINE_MINUTES = 15

        /** The piece of a wait. */
        private const val SLEEP_SLICE_MS = 200L
    }
}
