package superagent.android.memory.candidate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The uploader of the memory candidates of this device.
 *
 * The checks walk the whole path of a candidate: the first send, the lost answer, the receipt
 * the control plane hands out for the original intent, the refusal for good and the two kinds
 * of source. The door of the control plane is a script of the test, so nothing is sent and no
 * device is needed.
 */
class MemoryCandidateUploaderTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    /** The door of the control plane, scripted by the test. */
    private val transport = ScriptedTransport()

    @Test
    fun theCandidateIsSentAndSettlesAsSubmitted() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        queue.enqueue(statement())
        transport.submitAnswer = MemoryIngressAnswer(MemoryIngressOutcome.ACCEPTED, status = "queued")

        uploader(queue).runRound()

        assertEquals(1, transport.submits.size)
        val state = queue.summary()
        assertEquals(0, state.pending)
        assertEquals(1, state.submitted)
        // The candidate waits at the control plane; the result of its review is not known here.
        assertEquals("queued", state.lastStatus)
    }

    @Test
    fun aLostAnswerIsReconciledByTheOriginalIntent() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        queue.enqueue(statement())
        transport.submitAnswer = MemoryIngressAnswer(MemoryIngressOutcome.RETRYABLE)

        uploader(queue).runRound()

        // The answer was lost, so the candidate stays in the queue.
        assertEquals(1, transport.submits.size)
        assertEquals(1, queue.pending().size)

        // The next round asks the control plane for the receipt of the intent first.
        transport.receiptAnswer = MemoryIngressAnswer(MemoryIngressOutcome.NOT_FOUND)
        uploader(queue).runRound()

        assertEquals(listOf("mem-one"), transport.receipts)
        assertEquals(2, transport.submits.size)
        // The candidate is sent again under the very same intent, so the control plane never
        // writes a second candidate for one statement.
        assertTrue(transport.submits[0].contains("\"intentId\":\"mem-one\""))
        assertTrue(transport.submits[1].contains("\"intentId\":\"mem-one\""))
    }

    @Test
    fun aCandidateTheControlPlaneAlreadyHoldsIsNotSentAgain() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        queue.enqueue(statement())
        transport.submitAnswer = MemoryIngressAnswer(MemoryIngressOutcome.RETRYABLE)
        uploader(queue).runRound()
        assertEquals(1, transport.submits.size)

        // The control plane holds the intent already, so the receipt is the answer.
        transport.receiptAnswer = MemoryIngressAnswer(MemoryIngressOutcome.ACCEPTED, status = "queued")
        uploader(queue).runRound()

        assertEquals(1, transport.submits.size)
        assertEquals(0, queue.pending().size)
        assertEquals(1, queue.summary().submitted)
    }

    @Test
    fun aClosedIntentNeedsANewConfirmation() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        queue.enqueue(statement())
        transport.submitAnswer = MemoryIngressAnswer(MemoryIngressOutcome.CLOSED, code = "intent_closed")

        uploader(queue).runRound()

        val state = queue.summary()
        assertEquals(0, state.pending)
        assertEquals(1, state.needsConfirmation)
        assertEquals("intent_closed", state.lastCode)
    }

    @Test
    fun aKeyThatIsNotRegisteredYetKeepsTheCandidateInTheQueue() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        queue.enqueue(statement())
        transport.submitAnswer = MemoryIngressAnswer(MemoryIngressOutcome.RETRYABLE, code = "key_unknown")

        uploader(queue).runRound()

        // The operator registers the key after the app has shown the material of it, so the
        // statement of the person waits instead of being thrown away.
        val state = queue.summary()
        assertEquals(1, state.pending)
        assertEquals(0, state.needsConfirmation)
        assertEquals("key_unknown", state.lastCode)
    }

    @Test
    fun aKeyThatWasTakenAwayNeedsANewConfirmation() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        queue.enqueue(statement())
        transport.submitAnswer = MemoryIngressAnswer(MemoryIngressOutcome.NEEDS_CONFIRMATION, code = "key_revoked")

        uploader(queue).runRound()

        val state = queue.summary()
        assertEquals(0, state.pending)
        assertEquals(1, state.needsConfirmation)
        assertEquals("key_revoked", state.lastCode)
    }

    @Test
    fun aStatementCarriesItsTextAndItsSignature() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        queue.enqueue(statement())
        transport.submitAnswer = MemoryIngressAnswer(MemoryIngressOutcome.ACCEPTED, status = "queued")

        uploader(queue).runRound()

        val body = transport.submits.first()
        assertTrue(body.contains("\"content\":\"我喜欢用中文写代码。\""))
        assertTrue(body.contains("\"signature\":\"IQgH\""))
        assertTrue(body.contains("\"source\":{\"kind\":\"user_statement\"}"))
    }

    @Test
    fun anObservationCarriesNoTextAndNoSignature() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        queue.enqueue(observation())
        transport.submitAnswer = MemoryIngressAnswer(MemoryIngressOutcome.ACCEPTED, status = "queued")

        uploader(queue).runRound()

        val body = transport.submits.first()
        // The source of an observation never borrows the clothes of a statement of the person.
        assertFalse(body.contains("\"content\""))
        assertFalse(body.contains("\"signature\""))
        assertFalse(body.contains("\"keyId\""))
        assertTrue(body.contains("\"source\":{\"kind\":\"external_event\",\"dispositionId\":\"disp-one\"}"))
    }

    @Test
    fun theStateOfTheQueueIsPublishedAfterEveryRound() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        queue.enqueue(statement())
        transport.submitAnswer = MemoryIngressAnswer(MemoryIngressOutcome.ACCEPTED, status = "queued")
        val states = ArrayList<MemoryQueueState>()

        MemoryCandidateUploader(queue, transport, 0) { state -> states += state }.runRound()

        assertTrue(states.isNotEmpty())
        val last = states.last()
        assertEquals(1, last.submitted)
        assertEquals(0, last.pending)
    }

    // ---------------------------------------------------------------- helpers

    /** The uploader of the queue, without a wait between two tries. */
    private fun uploader(queue: MemoryCandidateQueue): MemoryCandidateUploader =
        MemoryCandidateUploader(queue, transport, backoffMillis = 0)

    /** One statement of the person of this device. */
    private fun statement(): MemoryCandidateEntry = MemoryCandidateEntry(
        intentId = "mem-one",
        installationId = "install-one",
        keyId = "key-one",
        scopeType = "user_global",
        scopeId = "global",
        content = "我喜欢用中文写代码。",
        signature = "IQgH",
        sourceKind = MemoryCandidateSourceKind.USER_STATEMENT,
        dispositionId = "",
        createdAt = "2026-12-03T10:00:00.000Z",
        attempted = false,
    )

    /** One observation the control plane already recorded. */
    private fun observation(): MemoryCandidateEntry = MemoryCandidateEntry(
        intentId = "mem-two",
        installationId = "install-one",
        keyId = "",
        scopeType = "node_env",
        scopeId = "node:node-a",
        content = "",
        signature = "",
        sourceKind = MemoryCandidateSourceKind.EXTERNAL_EVENT,
        dispositionId = "disp-one",
        createdAt = "2026-12-03T10:01:00.000Z",
        attempted = false,
    )

    /** The door of the control plane: it answers what the check scripts. */
    private class ScriptedTransport : MemoryCandidateTransport {

        /** The bodies the uploader sent. */
        val submits = ArrayList<String>()

        /** The intents the uploader asked about. */
        val receipts = ArrayList<String>()

        /** The answer of the next send. */
        var submitAnswer = MemoryIngressAnswer(MemoryIngressOutcome.RETRYABLE)

        /** The answer of the next question about an intent. */
        var receiptAnswer = MemoryIngressAnswer(MemoryIngressOutcome.NOT_FOUND)

        override fun submit(body: String): MemoryIngressAnswer {
            submits += body
            return submitAnswer
        }

        override fun receipt(intentId: String): MemoryIngressAnswer {
            receipts += intentId
            return receiptAnswer
        }
    }
}
