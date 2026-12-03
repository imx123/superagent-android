package superagent.android.worker

import java.util.concurrent.atomic.AtomicBoolean
import superagent.android.node.NodeTransport
import superagent.android.node.NodeWorkerReportOutcome
import superagent.android.node.NodeTokenExchangeOutcome
import superagent.android.node.NodeTokenExchangeWire

/**
 * The texts of the reports of a node.
 *
 * The texts never name a session, a ticket, an endpoint or a credential, so they can be shown
 * to a person without leaking anything.
 */
internal object AndroidWorkerReportStatus {
    /** The control plane took a report. */
    const val DELIVERED = "报告已送达控制端"

    /** The control plane refused a report for good. */
    const val REFUSED = "控制端拒绝了一次报告"

    /** The report waits for the credential of its session. */
    const val WAITING_FOR_CREDENTIAL = "报告正在等待会话凭据"
}

/**
 * The uploader of the reports of a worker.
 *
 * The uploader is one bounded worker of the node. It sends the reports that wait in the outbox,
 * one after the other, so the traffic of the reports never competes with the traffic of the
 * observations. A report only leaves the outbox when the control plane took it, a report that
 * was refused for good is moved into the dead letters and a report that could not be sent stays
 * in the outbox and is tried again later.
 *
 * A delivery that failed in a way that may pass leaves the control plane in an unknown state:
 * the request may have arrived and the answer may have been lost. The uploader asks the control
 * plane whether it holds the report before it sends it again, so a report is never applied
 * twice because of a lost answer.
 *
 * The uploader runs on a thread of its own, so a report that waits for the network never blocks
 * an observation of the node.
 */
internal class AndroidWorkerReportUploader(
    /** The durable place of the reports. */
    private val outbox: AndroidWorkerReportOutbox,
    /** The worker runtime that owns the sessions the reports belong to. */
    private val runtime: AndroidWorkerRuntime,
    /** The node that carries the reports. */
    private val nodeId: String,
    /** The transport of the running session. It is null when the node is not connected. */
    private val transport: () -> NodeTransport?,
    /** The listener that hears what happened to the reports. */
    private val onStatus: (String) -> Unit = {},
) : AutoCloseable {

    private val running = AtomicBoolean(false)

    /** True once the uploader was started. A round that was never started is still a round. */
    @Volatile
    private var everStarted = false

    private var thread: Thread? = null

    /** The reports that could not be sent, with their tries and the moment of the next try. */
    private val attempts = LinkedHashMap<String, ReportAttempt>()

    /** The signal that wakes the uploader, so a report is sent without waiting for the round. */
    private val wake = Object()

    /** True when a report was written while the uploader was busy. */
    private var woken = false

    /** Starts the uploader. */
    fun start() {
        everStarted = true
        if (!running.compareAndSet(false, true)) return
        thread = Thread({ loop() }, "superagent-node-reports").apply {
            isDaemon = true
            start()
        }
    }

    /** Stops the uploader. The reports that wait in the outbox stay there. */
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        synchronized(wake) { wake.notifyAll() }
        thread?.interrupt()
        thread?.join(SHUTDOWN_JOIN_MILLIS)
        thread = null
        synchronized(attempts) { attempts.clear() }
    }

    /**
     * Wakes the uploader, so a report that was just written is sent right away.
     *
     * The wake is remembered, so a report that was written while the uploader was busy is sent
     * as soon as the round ends and not at the end of the next poll.
     */
    fun wake() = synchronized(wake) {
        woken = true
        wake.notifyAll()
    }

    override fun close() {
        stop()
    }

    private fun loop() {
        while (running.get()) {
            try {
                drainOnce()
            } catch (failure: Exception) {
                // The uploader never takes the node down.
            }
            if (!running.get()) return
            await()
        }
    }

    /** Waits for the next round, or until the uploader is woken. */
    private fun await() = synchronized(wake) {
        if (!running.get()) return
        if (woken) {
            woken = false
            return
        }
        try {
            wake.wait(UPLOAD_POLL_MILLIS)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * Sends the reports that wait in the outbox.
     *
     * Only the reports of the scope of this node are sent, so a report of another node or of
     * another deployment never leaves the device. The number of reports of one round is
     * bounded, so a large outbox is emptied over several rounds. The reports are sent one
     * after the other, so the work in flight stays small.
     */
    internal fun drainOnce() {
        val node = transport() ?: return
        val waiting = runCatching { outbox.pending(nodeId, AndroidWorkerRuntime.BACKEND_ID, UPLOAD_LIMIT) }
            .getOrNull() ?: return
        for (record in waiting) {
            if (!accepting() || transport() !== node) return
            if (!isDue(record.callKey)) continue
            val observation = confirm(node, record)
            if (observation != NodeWorkerReportOutcome.NOT_ACCEPTED) {
                complete(record, observation)
                continue
            }
            // The user's revocation also applies to work already queued on this device.
            if (!runtime.isReportAuthorized(record.sessionId) || runtime.permissionOf(record.sessionId) == "read-only") {
                complete(record, NodeWorkerReportOutcome.REJECTED)
                continue
            }
            val binding = AndroidWorkerCredentialBinding(
                record.sessionId, record.assignmentId, record.ticketId,
                record.assignmentEpoch, record.sessionLifecycleEpoch, record.toolTokenVersion,
            )
            val token = runtime.reportCredential(record.sessionId)?.token ?: run {
                // The node may exchange an expired credential using the original generations.
                // The control plane decides whether that Worker still has authority.
                val response = runCatching { node.exchangeWorkerToken(
                    NodeTokenExchangeWire.request(nodeId, record.backendId, binding),
                ) }.getOrNull()
                when (response?.outcome) {
                    NodeTokenExchangeOutcome.FORBIDDEN, NodeTokenExchangeOutcome.NOT_FOUND,
                    NodeTokenExchangeOutcome.REFUSED, NodeTokenExchangeOutcome.CONFLICT -> {
                        complete(record, NodeWorkerReportOutcome.REJECTED)
                        continue
                    }
                    NodeTokenExchangeOutcome.ISSUED -> response.token?.takeIf { issued ->
                        val metadata = AndroidWorkerSessionToken.metadata(issued)
                        metadata != null && metadata.matches(nodeId, binding) &&
                            metadata.toolTokenVersion > record.toolTokenVersion &&
                            metadata.expiresAtMillis == response.expiresAt &&
                            metadata.expiresAtMillis > System.currentTimeMillis()
                    }
                    else -> null
                }
            }
            if (token == null) {
                complete(record, NodeWorkerReportOutcome.CREDENTIAL)
                continue
            }
            if (!accepting() || transport() !== node) return
            if (!runtime.isReportAuthorized(record.sessionId) || runtime.permissionOf(record.sessionId) == "read-only") {
                complete(record, NodeWorkerReportOutcome.REJECTED)
                continue
            }
            val delivery = runCatching { node.postWorkerReport(record.request().toJsonBody(), token).outcome }
                .getOrDefault(NodeWorkerReportOutcome.AMBIGUOUS)
            complete(record, if (delivery == NodeWorkerReportOutcome.AMBIGUOUS) confirm(node, record) else delivery)
        }
    }

    private fun confirm(node: NodeTransport, record: AndroidWorkerReportRecord): NodeWorkerReportOutcome =
        runCatching { node.confirmWorkerReport(record.confirmBody()).outcome }
            .getOrDefault(NodeWorkerReportOutcome.AMBIGUOUS)

    private fun complete(record: AndroidWorkerReportRecord, result: NodeWorkerReportOutcome) {
        val key = record.callKey
        when (result) {
            NodeWorkerReportOutcome.ACCEPTED -> {
                if (runCatching { outbox.acknowledge(record) }.isSuccess) {
                    forget(key)
                    report(AndroidWorkerReportStatus.DELIVERED)
                } else remember(key)
            }
            NodeWorkerReportOutcome.REJECTED -> {
                if (runCatching { outbox.deadLetter(record, AndroidWorkerReportRefusal.NOT_ACCEPTED) }.isSuccess) {
                    forget(key)
                    report(AndroidWorkerReportStatus.REFUSED)
                } else remember(key)
            }
            NodeWorkerReportOutcome.CREDENTIAL -> {
                remember(key)
                report(AndroidWorkerReportStatus.WAITING_FOR_CREDENTIAL)
            }
            NodeWorkerReportOutcome.AMBIGUOUS, NodeWorkerReportOutcome.NOT_ACCEPTED -> remember(key)
        }
    }

    /**
     * True while the uploader may send reports.
     *
     * An uploader that was never started may still run a round, so a caller can send the
     * reports that wait without a thread of its own. An uploader that was stopped sends
     * nothing any more.
     */
    private fun accepting(): Boolean = !everStarted || running.get()

    /** Reports what happened, a broken listener never takes the uploader down. */
    private fun report(text: String) {
        try {
            onStatus(text)
        } catch (failure: RuntimeException) {
            // A broken listener must not take the connection down.
        }
    }

    /** True when the report may be tried again now. */
    private fun isDue(key: String): Boolean = synchronized(attempts) {
        val attempt = attempts[key] ?: return true
        attempt.nextTryAt <= System.currentTimeMillis()
    }

    /**
     * Remembers that the report could not be sent, so the next try waits a little longer.
     *
     * The wait grows with the number of tries and is bounded, so a report that cannot be sent
     * never blocks the other reports and never spins the network.
     */
    private fun remember(key: String) = synchronized(attempts) {
        val tries = (attempts[key]?.tries ?: 0) + 1
        val delay = UPLOAD_BACKOFF_MILLIS shl minOf(tries - 1, BACKOFF_SHIFT_LIMIT)
        attempts[key] = ReportAttempt(tries, System.currentTimeMillis() + delay)
        while (attempts.size > MAX_TRACKED_ATTEMPTS) {
            val oldest = attempts.keys.firstOrNull() ?: break
            attempts.remove(oldest)
        }
    }

    /** Forgets the report, because the control plane answered it. */
    private fun forget(key: String) = synchronized(attempts) {
        attempts.remove(key)
    }

    /** How often a report was tried, and when it may be tried again. */
    private data class ReportAttempt(val tries: Int, val nextTryAt: Long)

    companion object {
        /** The number of reports that are sent in one round of the uploader. */
        private const val UPLOAD_LIMIT = 16

        /** The time the uploader waits between two rounds. */
        private const val UPLOAD_POLL_MILLIS = 2_000L

        /** The time the uploader waits after a report could not be sent. */
        private const val UPLOAD_BACKOFF_MILLIS = 5_000L

        /** The largest number of steps the wait of a report may grow. */
        private const val BACKOFF_SHIFT_LIMIT = 4

        /** The largest number of reports whose tries are remembered. */
        private const val MAX_TRACKED_ATTEMPTS = 256

        /** The time the uploader waits for its thread when it is stopped. */
        private const val SHUTDOWN_JOIN_MILLIS = 500L
    }
}
