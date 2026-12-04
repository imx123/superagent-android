package superagent.android.local.intent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The uploader of the intents of this device.
 *
 * The checks walk the whole path of an intent: the first send, the lost answer, the receipt the
 * control plane hands out for the original UUID, the refusal for good, the credential of another
 * node, and a read of the state of the control plane that sends nothing. The door of the control
 * plane is a script of the test, so nothing is sent and no device is needed.
 */
class WorkIntentUploaderTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    /** The door of the control plane, scripted by the test. */
    private val transport = ScriptedTransport()

    @Test
    fun theIntentIsSentAndSettlesWithWhatTheControlPlaneSaid() {
        val queue = queue()
        queue.enqueue(intent())
        transport.submitAnswer = WorkIntentAnswer(WorkIntentOutcome.ACCEPTED, dispatch = "pending", path = "model",
            queue = "queued")

        uploader(queue).runRound()

        assertEquals(1, transport.submits.size)
        val state = queue.summary()
        assertEquals(0, state.pending)
        assertEquals(1, state.accepted)
        // Holding the words is not handing them to anything: the device says exactly what the control plane said.
        assertEquals("pending", state.lastDispatch)
        assertEquals("queued", state.lastQueue)
        assertEquals("", state.lastTicketId)
    }

    @Test
    fun theWordsOfThePersonAreSentWhole() {
        val queue = queue()
        queue.enqueue(intent())
        transport.submitAnswer = WorkIntentAnswer(WorkIntentOutcome.ACCEPTED, dispatch = "pending")

        uploader(queue).runRound()

        val body = transport.submits.single()
        assertTrue(body.contains("\"text\":\"请把周五的评审挪到下午三点\""))
        assertTrue(body.contains("\"intentId\":\"11111111-1111-4111-8111-111111111111\""))
        assertTrue(body.contains("\"createdAt\":\"2026-12-04T10:00:00.000Z\""))
        assertTrue(body.contains("\"signature\":\"IQgH\""))
    }

    @Test
    fun aLostAnswerIsReconciledByTheOriginalUuid() {
        val queue = queue()
        queue.enqueue(intent())
        transport.submitAnswer = WorkIntentAnswer(WorkIntentOutcome.RETRYABLE)

        uploader(queue).runRound()

        // The answer was lost, so the intent stays in the queue.
        assertEquals(1, transport.submits.size)
        assertEquals(1, queue.pending().size)

        // The next round asks the control plane for the receipt of the intent first.
        transport.receiptAnswer = WorkIntentAnswer(WorkIntentOutcome.NOT_FOUND)
        uploader(queue).runRound()

        assertEquals(listOf("11111111-1111-4111-8111-111111111111"), transport.receipts)
        assertEquals(2, transport.submits.size)
        // The intent is sent again under the very same UUID and the very same signature, so the control plane can never
        // make the Router read the words twice or create a second Ticket.
        assertEquals(transport.submits[0], transport.submits[1])
    }

    @Test
    fun anIntentTheControlPlaneAlreadyHoldsIsNotSentAgain() {
        val queue = queue()
        queue.enqueue(intent())
        transport.submitAnswer = WorkIntentAnswer(WorkIntentOutcome.RETRYABLE)
        uploader(queue).runRound()
        assertEquals(1, transport.submits.size)

        // The control plane holds the intent already, so the receipt is the answer.
        transport.receiptAnswer = WorkIntentAnswer(WorkIntentOutcome.ACCEPTED, dispatch = "dispatched", path = "fast",
            queue = "assigned", ticketId = "ticket-1")
        uploader(queue).runRound()

        assertEquals(1, transport.submits.size)
        assertEquals(0, queue.pending().size)
        val state = queue.summary()
        assertEquals(1, state.accepted)
        assertEquals("dispatched", state.lastDispatch)
        // A Ticket exists only when the control plane named one.
        assertEquals("ticket-1", state.lastTicketId)
    }

    @Test
    fun aCredentialThatIsRefusedKeepsTheIntentInTheQueue() {
        val queue = queue()
        queue.enqueue(intent())
        transport.submitAnswer = WorkIntentAnswer(WorkIntentOutcome.CREDENTIAL_REFUSED)

        uploader(queue).runRound()

        // The words of the person are never thrown away because a credential was refused; the next round asks for the
        // receipt first.
        assertEquals(1, queue.pending().size)
        assertEquals(0, queue.summary().needsConfirmation)
    }

    @Test
    fun aKeyThatIsNotRegisteredYetKeepsTheIntentInTheQueue() {
        val queue = queue()
        queue.enqueue(intent())
        transport.submitAnswer = WorkIntentAnswer(WorkIntentOutcome.RETRYABLE, code = "key_unknown")

        uploader(queue).runRound()

        // The operator registers the key after the app has shown the material of it, so the words of the person wait
        // instead of being thrown away.
        val state = queue.summary()
        assertEquals(1, state.pending)
        assertEquals(0, state.needsConfirmation)
        assertEquals("key_unknown", state.lastCode)
    }

    @Test
    fun aUuidThatWasUsedForOtherWordsNeedsANewConfirmation() {
        val queue = queue()
        queue.enqueue(intent())
        transport.submitAnswer = WorkIntentAnswer(WorkIntentOutcome.NEEDS_CONFIRMATION, code = "intent_conflict")

        uploader(queue).runRound()

        val state = queue.summary()
        assertEquals(0, state.pending)
        assertEquals(1, state.needsConfirmation)
        assertEquals("intent_conflict", state.lastCode)
    }

    @Test
    fun aSignatureThatDoesNotMatchNeedsANewConfirmation() {
        val queue = queue()
        queue.enqueue(intent())
        transport.submitAnswer = WorkIntentAnswer(WorkIntentOutcome.NEEDS_CONFIRMATION, code = "signature_invalid")

        uploader(queue).runRound()

        // An intent is never signed again behind the back of the person: it ends, and the person confirms again.
        assertEquals(0, queue.pending().size)
        assertEquals("signature_invalid", queue.summary().lastCode)
        assertEquals(1, transport.submits.size)
    }

    @Test
    fun intentsAreSentInTheOrderTheyWereConfirmed() {
        val queue = queue()
        queue.enqueue(intent(intentId = "22222222-2222-4222-8222-222222222222", createdAt = "2026-12-04T10:01:00.000Z"))
        queue.enqueue(intent())
        transport.submitAnswer = WorkIntentAnswer(WorkIntentOutcome.ACCEPTED, dispatch = "pending")

        uploader(queue).runRound()

        assertEquals(2, transport.submits.size)
        assertTrue(transport.submits[0].contains("11111111-1111-4111-8111-111111111111"))
        assertTrue(transport.submits[1].contains("22222222-2222-4222-8222-222222222222"))
    }

    @Test
    fun readingTheStateOfTheControlPlaneSendsNothing() {
        val queue = queue()
        queue.enqueue(intent())
        transport.submitAnswer = WorkIntentAnswer(WorkIntentOutcome.ACCEPTED, dispatch = "pending", queue = "queued")
        val uploader = uploader(queue)
        uploader.runRound()
        assertEquals(1, transport.submits.size)
        transport.receipts.clear()

        // The person asks for the state of the control plane to be read again: it is a read, and no intent is sent.
        transport.receiptAnswer = WorkIntentAnswer(WorkIntentOutcome.ACCEPTED, dispatch = "dispatched", path = "model",
            queue = "sent")
        uploader.requestRefresh()
        uploader.runRound()

        assertEquals(1, transport.submits.size)
        assertEquals(listOf("11111111-1111-4111-8111-111111111111"), transport.receipts)
        assertEquals("dispatched", queue.summary().lastDispatch)
        assertEquals("sent", queue.summary().lastQueue)
    }

    @Test
    fun aRoundThatNobodyAskedForDoesNotReadTheControlPlane() {
        val queue = queue()
        queue.enqueue(intent())
        transport.submitAnswer = WorkIntentAnswer(WorkIntentOutcome.ACCEPTED, dispatch = "pending")
        uploader(queue).runRound()
        transport.receipts.clear()

        uploader(queue).runRound()

        assertTrue(transport.receipts.isEmpty())
    }

    @Test
    fun aControlPlaneThatNoLongerHoldsAnIntentEndsItsRecord() {
        val queue = queue()
        queue.enqueue(intent())
        transport.submitAnswer = WorkIntentAnswer(WorkIntentOutcome.ACCEPTED, dispatch = "pending")
        uploader(queue).runRound()

        transport.receiptAnswer = WorkIntentAnswer(WorkIntentOutcome.NOT_FOUND)
        uploader(queue).refreshSettled()

        val state = queue.summary()
        assertEquals(0, state.accepted)
        assertEquals(1, state.needsConfirmation)
        assertEquals("intent_not_found", state.lastCode)
    }

    @Test
    fun theStateOfTheQueueIsPublishedAfterEveryRound() {
        val queue = queue()
        queue.enqueue(intent())
        transport.submitAnswer = WorkIntentAnswer(WorkIntentOutcome.ACCEPTED, dispatch = "pending")
        val states = ArrayList<WorkIntentQueueState>()

        WorkIntentUploader(queue, transport, 0) { state -> states += state }.runRound()

        assertTrue(states.isNotEmpty())
        assertEquals(1, states.last().accepted)
        assertEquals(0, states.last().pending)
    }

    // ---------------------------------------------------------------- helpers

    /** A queue of its own directory, so one check never sees the intents of another. */
    private fun queue(): WorkIntentQueue = WorkIntentQueue(folder.newFolder())

    /** The uploader of the queue, without a wait between two tries. */
    private fun uploader(queue: WorkIntentQueue): WorkIntentUploader =
        WorkIntentUploader(queue, transport, backoffMillis = 0)

    /** One intent of the person of this device. */
    private fun intent(
        intentId: String = "11111111-1111-4111-8111-111111111111",
        createdAt: String = "2026-12-04T10:00:00.000Z",
    ): WorkIntentEntry = WorkIntentEntry(
        intentId = intentId,
        installationId = "install-one",
        keyId = "key-one",
        text = "请把周五的评审挪到下午三点",
        signature = "IQgH",
        createdAt = createdAt,
        attempted = false,
    )

    /** The door of the control plane: it answers what the check scripts. */
    private class ScriptedTransport : WorkIntentTransport {

        /** The bodies the uploader sent. */
        val submits = ArrayList<String>()

        /** The intents the uploader asked about. */
        val receipts = ArrayList<String>()

        /** The answer of the next send. */
        var submitAnswer = WorkIntentAnswer(WorkIntentOutcome.RETRYABLE)

        /** The answer of the next question about an intent. */
        var receiptAnswer = WorkIntentAnswer(WorkIntentOutcome.NOT_FOUND)

        override fun submit(body: String): WorkIntentAnswer {
            submits += body
            return submitAnswer
        }

        override fun receipt(intentId: String): WorkIntentAnswer {
            receipts += intentId
            return receiptAnswer
        }
    }
}
