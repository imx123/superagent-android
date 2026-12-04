package superagent.android.local.intent

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The queue of the intents of this device.
 *
 * The checks walk what the queue promises: an intent is on the disk before the person is told
 * that it is saved, a restart of the process finds it again with its own words and its own
 * signature, one UUID is never written twice, and a settled intent keeps no words.
 */
class WorkIntentQueueTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    @Test
    fun anIntentWaitsWithItsOwnWordsAndItsOwnSignature() {
        val queue = WorkIntentQueue(folder.newFolder("queue"))

        assertTrue(queue.enqueue(intent()))

        val waiting = queue.pending()
        assertEquals(1, waiting.size)
        assertEquals("11111111-1111-4111-8111-111111111111", waiting[0].intentId)
        assertEquals("请把周五的评审挪到下午三点", waiting[0].text)
        assertEquals("IQgH", waiting[0].signature)
        assertFalse(waiting[0].attempted)
        assertEquals(1, queue.summary().pending)
    }

    @Test
    fun anIntentIsFoundAgainAfterARestartOfTheProcess() {
        val directory = folder.newFolder("queue")
        WorkIntentQueue(directory).enqueue(intent())

        // A new instance over the same directory is what a restart of the process sees.
        val restarted = WorkIntentQueue(directory)
        val waiting = restarted.pending()
        assertEquals(1, waiting.size)
        assertEquals("请把周五的评审挪到下午三点", waiting[0].text)
        assertEquals("IQgH", waiting[0].signature)
        assertEquals("install-one", waiting[0].installationId)
        assertEquals("key-one", waiting[0].keyId)
        assertEquals("2026-12-04T10:00:00.000Z", waiting[0].createdAt)
    }

    @Test
    fun oneUuidIsNeverWrittenTwice() {
        val queue = WorkIntentQueue(folder.newFolder("queue"))

        assertTrue(queue.enqueue(intent()))
        // The same UUID offered again — a confirmation that was repeated after a crash — is not a second intent.
        assertFalse(queue.enqueue(intent(text = "别的话")))

        assertEquals(1, queue.pending().size)
        assertEquals("请把周五的评审挪到下午三点", queue.pending()[0].text)
    }

    @Test
    fun aSettledIntentKeepsNoWordsAndNoSignature() {
        val queue = WorkIntentQueue(folder.newFolder("queue"))
        queue.enqueue(intent())

        assertTrue(queue.settle(intent(), WorkIntentState.ACCEPTED, "pending", "model", "queued", "", "",
            "2026-12-04T10:01:00.000Z"))

        assertEquals(0, queue.pending().size)
        val records = queue.settled()
        assertEquals(1, records.size)
        assertEquals(WorkIntentState.ACCEPTED, records[0].state)
        assertEquals("pending", records[0].dispatch)
        assertEquals("queued", records[0].queue)
        // The words of the person are written down once, in the queue of the control plane, and not a second time here.
        val body = File(File(File(folder.root, "queue"), WorkIntentQueue.SETTLED_DIRECTORY),
            "11111111-1111-4111-8111-111111111111.json").readText()
        assertFalse(body.contains("请把周五的评审挪到下午三点"))
        assertFalse(body.contains("IQgH"))
    }

    @Test
    fun aRefusalForGoodEndsTheIntentAndKeepsItsName() {
        val queue = WorkIntentQueue(folder.newFolder("queue"))
        queue.enqueue(intent())

        queue.settle(intent(), WorkIntentState.NEEDS_CONFIRMATION, "", "", "", "", "intent_conflict",
            "2026-12-04T10:01:00.000Z")

        val state = queue.summary()
        assertEquals(0, state.pending)
        assertEquals(1, state.needsConfirmation)
        assertEquals("intent_conflict", state.lastCode)
    }

    @Test
    fun theStateOfAnIntentTheControlPlaneHoldsIsWhatItSaid() {
        val queue = WorkIntentQueue(folder.newFolder("queue"))
        queue.enqueue(intent())
        queue.settle(intent(), WorkIntentState.ACCEPTED, "pending", "model", "queued", "", "",
            "2026-12-04T10:01:00.000Z")

        // A later read brings the record up to date; it never makes this device claim more than the control plane said.
        queue.refreshSettled("11111111-1111-4111-8111-111111111111", "dispatched", "fast", "assigned", "ticket-1", "")

        val state = queue.summary()
        assertEquals(1, state.accepted)
        assertEquals("dispatched", state.lastDispatch)
        assertEquals("assigned", state.lastQueue)
        assertEquals("ticket-1", state.lastTicketId)
    }

    @Test
    fun aControlPlaneThatNoLongerHoldsAnIntentEndsItsRecord() {
        val queue = WorkIntentQueue(folder.newFolder("queue"))
        queue.enqueue(intent())
        queue.settle(intent(), WorkIntentState.ACCEPTED, "pending", "model", "queued", "", "",
            "2026-12-04T10:01:00.000Z")

        queue.refreshSettled("11111111-1111-4111-8111-111111111111", "unknown", "unknown", "unknown", "",
            "intent_not_found")

        val state = queue.summary()
        assertEquals(0, state.accepted)
        assertEquals(1, state.needsConfirmation)
        assertEquals("intent_not_found", state.lastCode)
    }

    @Test
    fun twoDeploymentsAndTwoNodesNeverShareAQueue() {
        // The partition is what keeps an intent of one control plane from ever being sent to another one.
        assertTrue(WorkIntentQueue.partition("https://one.example", "node-a") !=
            WorkIntentQueue.partition("https://two.example", "node-a"))
        assertTrue(WorkIntentQueue.partition("https://one.example", "node-a") !=
            WorkIntentQueue.partition("https://one.example", "node-b"))
        assertEquals(WorkIntentQueue.partition("https://one.example", "node-a"),
            WorkIntentQueue.partition("https://one.example/", " node-a "))
    }

    @Test
    fun theQueueRefusesANameItCannotUse() {
        val queue = WorkIntentQueue(folder.newFolder("queue"))
        try {
            queue.enqueue(intent(intentId = "../escape"))
            throw AssertionError("a name with a path separator must be refused")
        } catch (expected: WorkIntentStoreException) {
            assertTrue(expected.message!!.contains("not usable"))
        }
    }

    /** One intent of the person of this device. */
    private fun intent(
        intentId: String = "11111111-1111-4111-8111-111111111111",
        text: String = "请把周五的评审挪到下午三点",
    ): WorkIntentEntry = WorkIntentEntry(
        intentId = intentId,
        installationId = "install-one",
        keyId = "key-one",
        text = text,
        signature = "IQgH",
        createdAt = "2026-12-04T10:00:00.000Z",
        attempted = false,
    )
}
