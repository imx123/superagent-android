package superagent.android.memory.candidate

import java.util.concurrent.atomic.AtomicBoolean

/**
 * The uploader of the memory candidates of this device.
 *
 * The uploader is one bounded worker of the node service. It sends the candidates that wait
 * in the queue, one after the other, so the traffic of the candidates never competes with
 * the traffic of the node itself.
 *
 * **A candidate that was sent once is never sent blindly again.** The uploader asks the
 * control plane for the receipt of the intent before it sends it a second time, and the
 * receipt it gets back is the answer: a candidate that the control plane took is not sent
 * again, and a candidate the control plane does not hold is sent again under the very same
 * intent, so the control plane never writes a second candidate for one intent.
 *
 * A candidate that was refused for good leaves the queue and keeps a record without its
 * text, so the person of this device has to confirm it again under a new intent. A candidate
 * that could not be sent stays in the queue and is tried again later, with a wait that grows
 * and is bounded, so a control plane that refuses never spins the network.
 *
 * **The uploader also asks what was decided about the candidates the control plane took.** It
 * asks the review door, it writes down the state the control plane named and nothing else, and
 * an answer that carries no review leaves the record as it was: this device never turns a receipt
 * into an approval.
 */
internal class MemoryCandidateUploader(
    private val queue: MemoryCandidateQueue,
    private val transport: MemoryCandidateTransport,
    private val backoffMillis: Long = BACKOFF_MILLIS,
    private val reviewPollMillis: Long = REVIEW_POLL_MILLIS,
    private val onState: (MemoryQueueState) -> Unit = {},
) {

    /** True while the uploader runs. */
    private val running = AtomicBoolean(false)

    /** True when the uploader was stopped and a round that is running has to end. */
    private val stopping = AtomicBoolean(false)

    /** The thread of the uploader. */
    private var thread: Thread? = null

    /** The candidates that could not be sent, with their tries and the moment of the next try. */
    private val attempts = LinkedHashMap<String, CandidateAttempt>()

    /** The intents whose review was asked about, with their tries and the moment of the next question. */
    private val reviewAttempts = LinkedHashMap<String, CandidateAttempt>()

    /** The signal that wakes the uploader, so a candidate is sent without waiting for the round. */
    private val wake = Object()

    /** True when the uploader was woken while a round was running. */
    private var woken = false

    /** Starts the uploader. */
    fun start() {
        if (!running.compareAndSet(false, true)) return
        stopping.set(false)
        thread = Thread({ loop() }, "superagent-memory-candidates").apply {
            isDaemon = true
            start()
        }
    }

    /** Stops the uploader. The candidates that wait stay in the queue. */
    fun stop() {
        stopping.set(true)
        if (!running.compareAndSet(true, false)) return
        synchronized(wake) { wake.notifyAll() }
        thread?.interrupt()
        thread?.join(SHUTDOWN_JOIN_MILLIS)
        thread = null
        synchronized(attempts) { attempts.clear() }
        synchronized(reviewAttempts) { reviewAttempts.clear() }
    }

    /** Wakes the uploader, so a candidate that was just written is sent right away. */
    fun wake() = synchronized(wake) {
        woken = true
        wake.notifyAll()
    }

    /**
     * Runs one round of the queue.
     *
     * The round is a plain function of the queue and of the door, so the whole path of a
     * candidate - the first send, the lost answer, the refusal for good - can be walked
     * without a network.
     */
    fun runRound() {
        val waiting = try {
            queue.pending(ROUND_LIMIT)
        } catch (failure: Exception) {
            // The queue could not be read. Nothing is lost, the candidates are still there.
            return
        }
        for (entry in waiting) {
            if (stopping.get()) return
            if (!isDue(entry.intentId)) continue
            if (!entry.attempted && !markAttempted(entry.intentId)) continue
            val answer = try {
                if (entry.attempted) reconcile(entry) else submit(entry)
            } catch (failure: Exception) {
                // The door failed in a way that may pass. The candidate stays in the queue.
                MemoryIngressAnswer(MemoryIngressOutcome.RETRYABLE)
            }
            handle(entry, answer)
        }
        refreshReviews()
        publish()
    }

    /**
     * Asks the control plane what was decided about the candidates it took.
     *
     * **A receipt is not a review.** The uploader asks the review door about the intents whose
     * review may still change, and it writes down the state the control plane named and nothing
     * else. An answer that carries no review — a door that does not know the question, a lost
     * answer, a refusal of the credential — leaves the record as it was, so the screen keeps
     * saying that this device does not know instead of guessing from the receipt.
     *
     * The questions are throttled per intent, so a control plane that is asked about a candidate
     * that still waits is not asked about it in every round.
     */
    private fun refreshReviews() {
        val waiting = try {
            queue.awaitingReview(REVIEW_LIMIT)
        } catch (failure: Exception) {
            // The queue could not be read. Nothing is lost.
            return
        }
        for (record in waiting) {
            if (stopping.get()) return
            if (!reviewIsDue(record.intentId)) continue
            val answer = try {
                transport.review(record.intentId, record.installationId)
            } catch (failure: Exception) {
                MemoryIngressAnswer(MemoryIngressOutcome.RETRYABLE)
            }
            val review = answer.review
            if (answer.outcome == MemoryIngressOutcome.ACCEPTED && review.isNotEmpty()) {
                val written = try {
                    queue.markReview(record.intentId, review)
                } catch (failure: Exception) {
                    false
                }
                if (written) {
                    forgetReview(record.intentId)
                    continue
                }
            }
            rememberReview(record.intentId)
        }
    }

    /**
     * Asks the control plane for the receipt of the intent and sends the candidate again when
     * the control plane does not hold it.
     */
    private fun reconcile(entry: MemoryCandidateEntry): MemoryIngressAnswer {
        val answer = transport.receipt(entry.intentId)
        if (answer.outcome != MemoryIngressOutcome.NOT_FOUND) return answer
        // The control plane does not know the intent, so the candidate was never taken and it
        // may be sent again under the very same intent.
        return submit(entry)
    }

    /** Sends one candidate to the control plane. */
    private fun submit(entry: MemoryCandidateEntry): MemoryIngressAnswer =
        transport.submit(entry.toRequestBody())

    /** Answers the control plane and keeps the candidate in the state it belongs to. */
    private fun handle(entry: MemoryCandidateEntry, answer: MemoryIngressAnswer) {
        when (answer.outcome) {
            MemoryIngressOutcome.ACCEPTED -> {
                // The control plane took the candidate. It waits there for its own review,
                // and this device never claims that it was approved.
                settle(entry, MemoryCandidateState.SUBMITTED, answer.status, "")
                forget(entry.intentId)
            }
            MemoryIngressOutcome.CLOSED -> {
                // The intent was closed. The person has to confirm the statement again under
                // a new intent, because the old one will never be taken again.
                settle(entry, MemoryCandidateState.NEEDS_CONFIRMATION, "", answer.code.ifEmpty { "intent_closed" })
                forget(entry.intentId)
            }
            MemoryIngressOutcome.NEEDS_CONFIRMATION -> {
                settle(entry, MemoryCandidateState.NEEDS_CONFIRMATION, "", answer.code)
                forget(entry.intentId)
            }
            MemoryIngressOutcome.NOT_FOUND,
            MemoryIngressOutcome.RETRYABLE,
            MemoryIngressOutcome.CREDENTIAL_REFUSED,
            MemoryIngressOutcome.ROUTE_MISSING,
            -> {
                // The candidate stays in the queue. The next round asks for the receipt of the
                // intent first, so a candidate whose answer was lost is never sent blindly.
                markRefusal(entry.intentId, answer.code)
                remember(entry.intentId)
            }
        }
    }

    /** Settles one candidate and keeps its record. */
    private fun settle(
        entry: MemoryCandidateEntry,
        state: MemoryCandidateState,
        receiptStatus: String,
        reason: String,
    ) {
        try {
            queue.settle(entry, state, receiptStatus, reason)
        } catch (failure: Exception) {
            // The record could not be written. The candidate stays in the queue and is sent
            // again, which is safe: the control plane knows the intent already.
        }
    }

    /** Remembers that a candidate was sent, so the next round asks for its receipt first. */
    private fun markAttempted(intentId: String): Boolean =
        try {
            queue.markAttempted(intentId)
        } catch (failure: Exception) {
            false
        }

    /**
     * Remembers the last refusal of the control plane for a candidate that stays in the queue.
     *
     * Only the name of the refusal is written down, so the state of the queue may be shown to
     * the user as it is.
     */
    private fun markRefusal(intentId: String, code: String) {
        if (code.isEmpty()) return
        try {
            queue.markRefusal(intentId, code)
        } catch (failure: Exception) {
            // The queue could not be written. The candidate is sent again, which is safe.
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

    /** True when the candidate may be tried again now. */
    private fun isDue(intentId: String): Boolean = synchronized(attempts) {
        val attempt = attempts[intentId] ?: return true
        attempt.nextTryAt <= System.currentTimeMillis()
    }

    /**
     * Remembers that the candidate could not be sent, so the next try waits a little longer.
     *
     * The wait grows with the number of tries and is bounded, so a candidate that cannot be
     * sent never blocks the other candidates and never spins the network.
     */
    private fun remember(intentId: String) = synchronized(attempts) {
        val tries = (attempts[intentId]?.tries ?: 0) + 1
        val delay = backoffMillis shl minOf(tries - 1, BACKOFF_SHIFT_LIMIT)
        attempts[intentId] = CandidateAttempt(tries, System.currentTimeMillis() + delay)
        while (attempts.size > MAX_TRACKED_ATTEMPTS) {
            val oldest = attempts.keys.firstOrNull() ?: break
            attempts.remove(oldest)
        }
    }

    /** Forgets the candidate, because the control plane answered it. */
    private fun forget(intentId: String) = synchronized(attempts) {
        attempts.remove(intentId)
    }

    /** True when the review of the intent may be asked about now. */
    private fun reviewIsDue(intentId: String): Boolean = synchronized(reviewAttempts) {
        val attempt = reviewAttempts[intentId] ?: return true
        if (attempt.tries >= MAX_REVIEW_TRIES) return false
        attempt.nextTryAt <= System.currentTimeMillis()
    }

    /** Remembers that the review of the intent could not be learned, so the next question waits. */
    private fun rememberReview(intentId: String) = synchronized(reviewAttempts) {
        val tries = (reviewAttempts[intentId]?.tries ?: 0) + 1
        val delay = reviewPollMillis shl minOf(tries - 1, BACKOFF_SHIFT_LIMIT)
        reviewAttempts[intentId] = CandidateAttempt(tries, System.currentTimeMillis() + delay)
        while (reviewAttempts.size > MAX_TRACKED_ATTEMPTS) {
            val oldest = reviewAttempts.keys.firstOrNull() ?: break
            reviewAttempts.remove(oldest)
        }
    }

    /** Forgets the question about the review, because the control plane answered it. */
    private fun forgetReview(intentId: String) = synchronized(reviewAttempts) {
        reviewAttempts.remove(intentId)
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
            // A candidate was written while the round was running.
            woken = false
            return
        }
        try {
            wake.wait(POLL_MILLIS)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /** How often a candidate was tried, and when it may be tried again. */
    private data class CandidateAttempt(val tries: Int, val nextTryAt: Long)

    companion object {
        /** The number of candidates that are sent in one round. */
        const val ROUND_LIMIT = 8

        /** The time the uploader waits between two rounds. */
        const val POLL_MILLIS = 3_000L

        /** The time the uploader waits after a candidate could not be sent. */
        const val BACKOFF_MILLIS = 5_000L

        /** The largest number of steps the wait of a candidate may grow. */
        const val BACKOFF_SHIFT_LIMIT = 4

        /** The largest number of candidates whose tries are remembered. */
        const val MAX_TRACKED_ATTEMPTS = 128

        /** The number of settled candidates whose review is asked about in one round. */
        const val REVIEW_LIMIT = 8

        /** The time the uploader waits between two questions about the review of one intent. */
        const val REVIEW_POLL_MILLIS = 60_000L

        /**
         * The most times the uploader asks about the review of one intent in one process.
         *
         * A control plane that never answers must not be asked for ever: after this many tries the
         * uploader leaves the record alone, and the screen keeps saying that this device does not
         * know what was decided.
         */
        const val MAX_REVIEW_TRIES = 6

        private const val SHUTDOWN_JOIN_MILLIS = 500L
    }
}
