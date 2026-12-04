package superagent.android.memory.candidate

import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The queue of the memory candidates of this device, on the disk.
 *
 * The checks walk the promises the queue makes to the person of the device: the intent and the
 * evidence of it are on the disk before the person is told that the candidate is saved, a
 * candidate that waits survives a restart of the app, and a candidate that is settled leaves
 * behind a record without its text and without its signature.
 */
class MemoryCandidateQueueTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    @Test
    fun theIntentAndItsEvidenceAreOnTheDiskBeforeTheSuccess() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        val entry = statement()

        assertTrue(queue.enqueue(entry))

        val pending = queue.pending()
        assertEquals(1, pending.size)
        assertEquals(entry.intentId, pending.first().intentId)
        assertEquals(entry.content, pending.first().content)
        assertEquals(entry.signature, pending.first().signature)
        // The file of the candidate holds the text and the signature, so a candidate that was
        // confirmed is never lost and never signed again.
        val body = pendingFile(entry.intentId).readText()
        assertTrue(body.contains(entry.content))
        assertTrue(body.contains(entry.signature))
    }

    @Test
    fun theFileOfACandidateHoldsNoCredentialAndNoOtherField() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        val entry = statement()

        queue.enqueue(entry)

        val root = Json.parseToJsonElement(pendingFile(entry.intentId).readText()) as JsonObject
        assertEquals(
            setOf(
                "intentId",
                "installationId",
                "keyId",
                "scopeType",
                "scopeId",
                "content",
                "signature",
                "sourceKind",
                "dispositionId",
                "createdAt",
                "attempted",
                "lastCode",
            ),
            root.keys,
        )
        // The credential of the node is never part of a candidate.
        assertFalse(pendingFile(entry.intentId).readText().contains("Bearer"))
    }

    @Test
    fun aCandidateThatWaitsSurvivesARestartOfTheApp() {
        val first = MemoryCandidateQueue(folder.newFolder("queue"))
        val entry = statement()
        first.enqueue(entry)

        // A new process reads the very same directory.
        val second = MemoryCandidateQueue(File(folder.root, "queue"))

        val pending = second.pending()
        assertEquals(1, pending.size)
        assertEquals(entry.intentId, pending.first().intentId)
        assertEquals(entry.content, pending.first().content)
        assertEquals(entry.signature, pending.first().signature)
    }

    @Test
    fun theSameIntentIsNeverWrittenTwice() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        val entry = statement()

        assertTrue(queue.enqueue(entry))
        assertFalse(queue.enqueue(entry))

        assertEquals(1, queue.pending().size)
    }

    @Test
    fun aSettledCandidateKeepsARecordWithoutItsTextAndItsSignature() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        val entry = statement()
        queue.enqueue(entry)

        queue.settle(entry, MemoryCandidateState.SUBMITTED, "queued", "")

        assertFalse(pendingFile(entry.intentId).exists())
        val record = settledFile(entry.intentId).readText()
        assertFalse(record.contains(entry.content))
        assertFalse(record.contains(entry.signature))
        // The record keeps what the operator needs for the reconciliation.
        assertTrue(record.contains(entry.intentId))
        assertTrue(record.contains(entry.installationId))
        assertTrue(record.contains(entry.keyId))
    }

    @Test
    fun theStateOfTheQueueCountsWhatHappenedAndNeverClaimsAnApproval() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        val entry = statement()
        queue.enqueue(entry)

        val waiting = queue.summary()
        assertEquals(1, waiting.pending)
        assertEquals(0, waiting.submitted)
        assertEquals(0, waiting.needsConfirmation)

        queue.settle(entry, MemoryCandidateState.SUBMITTED, "pending_human_confirm", "")

        val settled = queue.summary()
        assertEquals(0, settled.pending)
        assertEquals(1, settled.submitted)
        assertEquals(0, settled.needsConfirmation)
        // The place the candidate waits at the control plane is known; the result of the review
        // of the control plane is not.
        assertEquals("pending_human_confirm", settled.lastStatus)
    }

    @Test
    fun theLastRefusalOfACandidateThatWaitsIsPartOfTheState() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        val entry = statement()
        queue.enqueue(entry)

        assertTrue(queue.markRefusal(entry.intentId, "key_unknown"))

        assertEquals("key_unknown", queue.summary().lastCode)
        assertEquals(1, queue.summary().pending)
    }

    @Test
    fun aRecordWhoseReviewWasNeverLearnedIsUnknownAndNeverApproved() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        val entry = statement()
        queue.enqueue(entry)
        queue.settle(entry, MemoryCandidateState.SUBMITTED, "queued", "")

        val state = queue.summary()

        // The control plane took the candidate; what it decided about it is not known here.
        assertEquals(1, state.submitted)
        assertEquals(1, state.reviewUnknown)
        assertEquals(0, state.reviewApproved)
        assertEquals(0, state.reviewPending)
        assertEquals(0, state.reviewRejected)
    }

    @Test
    fun theReviewOfARecordSurvivesARestartAndCountsOnce() {
        val directory = folder.newFolder("queue")
        val first = MemoryCandidateQueue(directory)
        val entry = statement()
        first.enqueue(entry)
        first.settle(entry, MemoryCandidateState.SUBMITTED, "queued", "")

        assertTrue(first.markReview(entry.intentId, MemoryIngressReview.APPROVED))
        // The same answer again is not a second write, and a state that is not one of the closed
        // list is never written down.
        assertTrue(first.markReview(entry.intentId, MemoryIngressReview.APPROVED))
        assertFalse(first.markReview(entry.intentId, "probably-fine"))

        val second = MemoryCandidateQueue(File(folder.root, "queue"))
        val record = second.settled().single()
        assertEquals(MemoryIngressReview.APPROVED, record.review)
        val state = second.summary()
        assertEquals(1, state.reviewApproved)
        assertEquals(0, state.reviewUnknown)
    }

    @Test
    fun aRecordOfAnOlderBuildCarriesNoReviewAndIsStillRead() {
        val directory = folder.newFolder("queue")
        val entry = statement()
        MemoryCandidateQueue(directory).let { queue ->
            queue.enqueue(entry)
            queue.settle(entry, MemoryCandidateState.SUBMITTED, "queued", "")
        }
        // A file that was written before the review was ever asked about.
        val file = File(File(directory, "settled"), "${entry.intentId}.json")
        val body = Json.parseToJsonElement(file.readText()) as JsonObject
        val older = JsonObject(body.filterKeys { it != "review" })
        file.writeText(older.toString())

        val record = MemoryCandidateQueue(directory).settled().single()

        assertEquals(entry.intentId, record.intentId)
        assertEquals("", record.review)
    }

    @Test
    fun theReviewOfACandidateThatWasRefusedForGoodIsNotWritten() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))
        val entry = statement()
        queue.enqueue(entry)
        queue.settle(entry, MemoryCandidateState.NEEDS_CONFIRMATION, "", "key_revoked")

        assertFalse(queue.markReview(entry.intentId, MemoryIngressReview.APPROVED))

        assertEquals("", queue.settled().single().review)
        assertEquals(0, queue.summary().reviewApproved)
    }

    @Test
    fun anIntentThatIsNotUsableIsRefused() {
        val queue = MemoryCandidateQueue(folder.newFolder("queue"))

        val failure = runCatching { queue.enqueue(statement(intentId = "mem one")) }

        assertTrue(failure.isFailure)
        assertTrue(failure.exceptionOrNull() is MemoryCandidateStoreException)
    }

    // ---------------------------------------------------------------- helpers

    /** The file that holds the candidate of the given intent. */
    private fun pendingFile(intentId: String): File =
        File(File(folder.root, "queue/pending"), "$intentId.json")

    /** The file that holds the record of the candidate of the given intent. */
    private fun settledFile(intentId: String): File =
        File(File(folder.root, "queue/settled"), "$intentId.json")

    /** One candidate of the person of this device. */
    private fun statement(
        intentId: String = "mem-one",
        content: String = "我喜欢用中文写代码。",
        signature: String = "IQgH",
    ): MemoryCandidateEntry = MemoryCandidateEntry(
        intentId = intentId,
        installationId = "install-one",
        keyId = "key-one",
        scopeType = "user_global",
        scopeId = "global",
        content = content,
        signature = signature,
        sourceKind = MemoryCandidateSourceKind.USER_STATEMENT,
        dispositionId = "",
        createdAt = "2026-12-03T10:00:00.000Z",
        attempted = false,
    )
}
