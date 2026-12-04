package superagent.android.local.intent

import java.util.concurrent.atomic.AtomicBoolean
import superagent.android.node.NodeProcess

/**
 * The uploader of the intents of this device.
 *
 * The uploader is one bounded worker of the node service. It sends the intents that wait in the
 * queue, one after the other and in the order they were confirmed, so the traffic of the intents
 * never competes with the traffic of the node itself.
 *
 * **An intent that was sent once is never sent blindly again.** The uploader asks the control
 * plane for the receipt of the intent before it sends it a second time, and the receipt it gets
 * back is the answer: an intent that the control plane holds is not sent again — so a lost answer
 * can never make the Router read the words twice or create a second Ticket — and an intent the
 * control plane does not hold is sent again under the very same UUID and the very same signature.
 *
 * An intent that was refused for good leaves the queue and keeps a record without its words, so
 * the person of this device has to confirm it again under a new UUID. An intent that could not be
 * sent stays in the queue and is tried again later, with a wait that grows and is bounded, so a
 * control plane that refuses never spins the network.
 */
internal class WorkIntentUploader(
    private val queue: WorkIntentQueue,
    private val transport: WorkIntentTransport,
    private val backoffMillis: Long = BACKOFF_MILLIS,
    private val onState: (WorkIntentQueueState) -> Unit = {},
) {

    /** True while the uploader runs. */
    private val running = AtomicBoolean(false)

    /** True when the uploader was stopped and a round that is running has to end. */
    private val stopping = AtomicBoolean(false)

    /** The thread of the uploader. */
    private var thread: Thread? = null

    /** The intents that could not be sent, with their tries and the moment of the next try. */
    private val attempts = LinkedHashMap<String, IntentAttempt>()

    /** The signal that wakes the uploader, so an intent is sent without waiting for the round. */
    private val wake = Object()

    /** True when the uploader was woken while a round was running. */
    private var woken = false

    /** True when the person asked for the state of the control plane to be read again. */
    private var refreshWanted = false

    /** Starts the uploader. */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        stopping.set(false)
        thread = Thread({ loop() }, "superagent-work-intents").apply {
            isDaemon = true
            start()
        }
    }

    /** Stops the uploader. The intents that wait stay in the queue. */
    fun stop() {
        stopping.set(true)
        if (!running.compareAndSet(true, false)) return
        synchronized(wake) { wake.notifyAll() }
        thread?.interrupt()
        thread?.join(SHUTDOWN_JOIN_MILLIS)
        thread = null
        synchronized(attempts) { attempts.clear() }
    }

    /** Wakes the uploader, so an intent that was just written is sent right away. */
    fun wake() = synchronized(wake) {
        woken = true
        wake.notifyAll()
    }

    /**
     * Asks for the state of the control plane to be read again.
     *
     * It is a read and nothing else: the uploader asks for the receipt of the intents the control
     * plane already holds, and no intent is sent by it.
     */
    fun requestRefresh() = synchronized(wake) {
        refreshWanted = true
        woken = true
        wake.notifyAll()
    }

    /**
     * Runs one round of the queue.
     *
     * The round is a plain function of the queue and of the door, so the whole path of an intent
     * — the first send, the lost answer, the refusal for good — can be walked without a network.
     */
    fun runRound() {
        val waiting = try {
            queue.pending(ROUND_LIMIT)
        } catch (failure: Exception) {
            // The queue could not be read. Nothing is lost, the intents are still there.
            return
        }
        for (entry in waiting) {
            if (stopping.get()) return
            if (!isDue(entry.intentId)) continue
            if (!entry.attempted && !markAttempted(entry.intentId)) continue
            val answer = try {
                if (entry.attempted) reconcile(entry) else submit(entry)
            } catch (failure: Exception) {
                // The door failed in a way that may pass. The intent stays in the queue.
                WorkIntentAnswer(WorkIntentOutcome.RETRYABLE)
            }
            handle(entry, answer)
        }
        // The state of the control plane is read again only when somebody asked for it: a round that runs every few
        // seconds must not turn into a poll of the receipts.
        val refresh = synchronized(wake) {
            val wanted = refreshWanted
            refreshWanted = false
            wanted
        }
        if (refresh) refreshSettled()
        publish()
    }

    /**
     * Reads the state of the control plane for the intents it already holds.
     *
     * A read delivers nothing: it asks for the receipt of an intent that is already in the ledger
     * of the control plane, and it writes down what the control plane really says. A control plane
     * that no longer holds an intent is a fact too, and it ends the record: the person has to
     * confirm the words again.
     */
    fun refreshSettled() {
        val records = try {
            queue.settled(REFRESH_LIMIT)
        } catch (failure: Exception) {
            return
        }
        for (record in records) {
            if (stopping.get()) return
            if (record.state != WorkIntentState.ACCEPTED) continue
            val answer = try {
                transport.receipt(record.intentId)
            } catch (failure: Exception) {
                continue
            }
            try {
                when (answer.outcome) {
                    WorkIntentOutcome.ACCEPTED -> queue.refreshSettled(record.intentId, answer.dispatch,
                        answer.path, answer.queue, answer.ticketId, "")
                    WorkIntentOutcome.NOT_FOUND -> queue.refreshSettled(record.intentId, "unknown", "unknown",
                        "unknown", "", "intent_not_found")
                    // A read that could not be made says nothing new: the record keeps the last state the control
                    // plane really stated, and the screen says when that state was read.
                    WorkIntentOutcome.RETRYABLE,
                    WorkIntentOutcome.CREDENTIAL_REFUSED,
                    WorkIntentOutcome.NEEDS_CONFIRMATION,
                    -> Unit
                }
            } catch (failure: Exception) {
                // The record could not be written. It keeps what it said.
            }
        }
    }

    /**
     * Asks the control plane for the receipt of the intent and sends the intent again when the
     * control plane does not hold it.
     */
    private fun reconcile(entry: WorkIntentEntry): WorkIntentAnswer {
        val answer = transport.receipt(entry.intentId)
        if (answer.outcome != WorkIntentOutcome.NOT_FOUND) return answer
        // The control plane does not know the intent, so it was never taken and it may be sent
        // again under the very same UUID and the very same signature.
        return submit(entry)
    }

    /** Sends one intent to the control plane. */
    private fun submit(entry: WorkIntentEntry): WorkIntentAnswer =
        transport.submit(entry.toRequestBody())

    /** Answers the control plane and keeps the intent in the state it belongs to. */
    private fun handle(entry: WorkIntentEntry, answer: WorkIntentAnswer) {
        when (answer.outcome) {
            WorkIntentOutcome.ACCEPTED -> {
                // The control plane holds the intent. What became of it is the word of its own durable data, and this
                // device never claims a Ticket, an Assignment or a result of its own.
                settle(entry, WorkIntentState.ACCEPTED, answer, "")
                forget(entry.intentId)
            }
            WorkIntentOutcome.NEEDS_CONFIRMATION -> {
                // The intent was refused for good. The person has to confirm the words again under a new UUID, because
                // the old one will never be taken again.
                settle(entry, WorkIntentState.NEEDS_CONFIRMATION, answer, answer.code)
                forget(entry.intentId)
            }
            WorkIntentOutcome.NOT_FOUND,
            WorkIntentOutcome.RETRYABLE,
            WorkIntentOutcome.CREDENTIAL_REFUSED,
            -> {
                // The intent stays in the queue. The next round asks for the receipt of the intent first, so an intent
                // whose answer was lost is never sent blindly.
                markRefusal(entry.intentId, answer.code)
                remember(entry.intentId)
            }
        }
    }

    /** Settles one intent and keeps its record. */
    private fun settle(
        entry: WorkIntentEntry,
        state: WorkIntentState,
        answer: WorkIntentAnswer,
        reason: String,
    ) {
        try {
            queue.settle(entry, state, answer.dispatch, answer.path, answer.queue, answer.ticketId, reason,
                NodeProcess.now())
        } catch (failure: Exception) {
            // The record could not be written. The intent stays in the queue and is sent again,
            // which is safe: the control plane knows the intent already.
        }
    }

    /** Remembers that an intent was sent, so the next round asks for its receipt first. */
    private fun markAttempted(intentId: String): Boolean = try {
        queue.markAttempted(intentId)
    } catch (failure: Exception) {
        false
    }

    /**
     * Remembers the last refusal of the control plane for an intent that stays in the queue.
     *
     * Only the name of the refusal is written down, so the state of the queue may be shown to the
     * user as it is.
     */
    private fun markRefusal(intentId: String, code: String) {
        if (code.isEmpty()) return
        try {
            queue.markRefusal(intentId, code)
        } catch (failure: Exception) {
            // The queue could not be written. The intent is sent again, which is safe.
        }
    }

    /** Publishes the state of the queue, so the user interface and the service show it. */
    private fun publish() {
        val state = try {
            queue.summary()
        } catch (failure: Exception) {
            return
        }
        try {
            onState(state)
        } catch (failure: RuntimeException) {
            // A broken listener never takes the uploader down.
        }
    }

    /** True when the intent may be tried again now. */
    private fun isDue(intentId: String): Boolean = synchronized(attempts) {
        val attempt = attempts[intentId] ?: return true
        attempt.nextTryAt <= System.currentTimeMillis()
    }

    /**
     * Remembers that the intent could not be sent, so the next try waits a little longer.
     *
     * The wait grows with the number of tries and is bounded, so an intent that cannot be sent
     * never blocks the other intents and never spins the network.
     */
    private fun remember(intentId: String) = synchronized(attempts) {
        val tries = (attempts[intentId]?.tries ?: 0) + 1
        val delay = backoffMillis shl minOf(tries - 1, BACKOFF_SHIFT_LIMIT)
        attempts[intentId] = IntentAttempt(tries, System.currentTimeMillis() + delay)
        while (attempts.size > MAX_TRACKED_ATTEMPTS) {
            val oldest = attempts.keys.firstOrNull() ?: break
            attempts.remove(oldest)
        }
    }

    /** Forgets the intent, because the control plane answered it. */
    private fun forget(intentId: String) = synchronized(attempts) {
        attempts.remove(intentId)
    }

    /** The loop of the uploader. */
    private fun loop() {
        while (running.get()) {
            try {
                runRound()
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
            // An intent was written while the round was running.
            woken = false
            return
        }
        try {
            wake.wait(POLL_MILLIS)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** How often an intent was tried, and when it may be tried again. */
    private data class IntentAttempt(val tries: Int, val nextTryAt: Long)

    companion object {
        /** The number of intents that are sent in one round. */
        const val ROUND_LIMIT = 8

        /** The number of settled intents whose state is read again in one round. */
        const val REFRESH_LIMIT = 16

        /** The time the uploader waits between two rounds. */
        const val POLL_MILLIS = 3_000L

        /** The time the uploader waits after an intent could not be sent. */
        const val BACKOFF_MILLIS = 5_000L

        /** The largest number of steps the wait of an intent may grow. */
        const val BACKOFF_SHIFT_LIMIT = 4

        /** The largest number of intents whose tries are remembered. */
        const val MAX_TRACKED_ATTEMPTS = 128

        private const val SHUTDOWN_JOIN_MILLIS = 500L
    }
}
