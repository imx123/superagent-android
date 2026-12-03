package superagent.android.worker

import java.io.File
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The terminal receipt outbox of the worker.
 *
 * The outbox has to keep a receipt of a finished session until the control plane accepted it,
 * and it has to keep the identity of the receipt stable while it does. These tests check the
 * identity against the digest of the canonical bytes of the receipt, and they check that a
 * receipt that was written once is read back exactly as it was written.
 */
class AndroidWorkerReceiptOutboxTest {

    private val json = Json { ignoreUnknownKeys = false }

    /** A receipt of a session that was stopped on purpose. */
    private fun stoppedReceipt(): AndroidWorkerTerminalReceipt = AndroidWorkerTerminalReceipt(
        nodeId = "node-1",
        backendId = "android-native",
        ticketId = "ticket-9",
        assignmentId = "assign-3",
        controlSessionId = "ctl-7",
        status = AndroidWorkerTerminalReceiptStatus.STOPPED,
        at = "2026-11-30T12:00:00.000Z",
        bootId = "boot-1",
        eventId = 4,
        assignmentEpoch = 7,
        sessionLifecycleEpoch = 3,
    )

    /** A receipt of another session of another node. */
    private fun archivedReceipt(): AndroidWorkerTerminalReceipt = AndroidWorkerTerminalReceipt(
        nodeId = "node-2",
        backendId = "android-native",
        ticketId = "ticket-10",
        assignmentId = "assign-4",
        controlSessionId = "ctl-8",
        status = AndroidWorkerTerminalReceiptStatus.ARCHIVED,
        at = "2026-11-30T12:00:00.000Z",
        bootId = "boot-2",
        eventId = 5,
        assignmentEpoch = 8,
        sessionLifecycleEpoch = 4,
    )

    /**
     * The receipt of the golden case of the control plane.
     *
     * The values are the ones the control plane names in its own test, so the identity of
     * this receipt is the identity the control plane derives for the same values.
     */
    private fun goldenReceipt(): AndroidWorkerTerminalReceipt = AndroidWorkerTerminalReceipt(
        nodeId = "phone",
        backendId = "android-native",
        ticketId = "t",
        assignmentId = "a",
        controlSessionId = "worker-a",
        status = AndroidWorkerTerminalReceiptStatus.STOPPED,
        at = "2026-11-30T12:00:00.000Z",
        bootId = "run-1",
        eventId = 7,
        assignmentEpoch = 2,
        sessionLifecycleEpoch = 3,
    )

    @Test
    fun theIdentityIsTheDigestOfTheCanonicalBytes() {
        val receipt = stoppedReceipt()

        assertEquals(
            "e7c1e27aa926cc9b388dc075e4411d3a",
            receipt.receiptId,
        )
    }

    @Test
    fun theCanonicalBytesAreTheJsonArrayOfTheValues() {
        val receipt = stoppedReceipt()

        assertEquals(
            "[\"node-1\",\"android-native\",\"ticket-9\",\"assign-3\",\"ctl-7\"," +
                "7,3,\"stopped\",\"boot-1\",4]",
            receipt.canonicalHashInput(),
        )
    }

    /**
     * The identity of the golden case is the identity the control plane derives.
     *
     * The control plane hashes the array of the values of a receipt in the order it names
     * them, without the instant of the receipt, and takes the first half of the hex digest.
     */
    @Test
    fun theIdentityOfTheGoldenCaseIsTheIdentityOfTheControlPlane() {
        val receipt = goldenReceipt()

        assertEquals(
            "[\"phone\",\"android-native\",\"t\",\"a\",\"worker-a\",2,3,\"stopped\",\"run-1\",7]",
            receipt.canonicalHashInput(),
        )
        assertEquals(
            "bef0e510fbf94f2c3a6632d030429df7",
            receipt.receiptId,
        )
    }

    /**
     * The instant of a receipt is not part of its identity.
     *
     * The control plane does not hash the instant into the identity of a receipt, so a
     * receipt of another instant has the same identity and is the same receipt for the
     * control plane.
     */
    @Test
    fun theInstantIsNotPartOfTheIdentity() {
        val receipt = stoppedReceipt()
        val later = receipt.copy(at = "2026-12-01T08:30:00.000Z")

        assertEquals(receipt.receiptId, later.receiptId)
    }

    /**
     * The event id of a receipt is a number and not a text.
     *
     * The control plane reads the event id as a number, so a body that carries it as a text
     * is refused when it is read back.
     */
    @Test
    fun theEventIdIsANumberAndNotAText() {
        val receipt = stoppedReceipt()

        val body = json.parseToJsonElement(receipt.toJsonBody()).jsonObject
        val eventId = body["eventId"]?.jsonPrimitive

        assertNotNull(eventId)
        assertTrue("The event id is written as a text", !eventId!!.isString)
        assertEquals("4", eventId!!.content)
    }

    @Test
    fun anotherReceiptHasAnotherIdentity() {
        assertNotEquals(stoppedReceipt().receiptId, archivedReceipt().receiptId)
    }

    @Test
    fun theIdentityOfAnotherReceiptIsTheDigestOfItsOwnBytes() {
        assertEquals(
            "dd08e8ee3b667132d3459f97239743ae",
            archivedReceipt().receiptId,
        )
    }

    @Test
    fun theIdentityOfAFailedReceiptIsTheDigestOfItsOwnBytes() {
        val failed = stoppedReceipt().copy(status = AndroidWorkerTerminalReceiptStatus.FAILED)

        assertEquals(
            "8b8879a29718f2a55dc30aa5872747f7",
            failed.receiptId,
        )
    }

    @Test
    fun theStatusIsPartOfTheIdentity() {
        val stopped = stoppedReceipt()
        val failed = stopped.copy(status = AndroidWorkerTerminalReceiptStatus.FAILED)

        assertNotEquals(stopped.receiptId, failed.receiptId)
    }

    /**
     * The instant is part of the body and not of the identity.
     *
     * A receipt of the same identity with another instant is refused as a conflict, so the
     * receipt that is stored is never written over by another body.
     */
    @Test
    fun anotherInstantUnderTheSameIdentityIsAConflict() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val receipt = stoppedReceipt()
        outbox.append(receipt)

        val later = receipt.copy(at = "2026-12-01T08:30:00.000Z")
        assertEquals(receipt.receiptId, later.receiptId)

        try {
            outbox.append(later)
            fail("A receipt with another instant under the same identity was accepted")
        } catch (expected: AndroidWorkerReceiptConflictException) {
            assertTrue(expected.message!!.contains(receipt.receiptId))
        }
    }

    /**
     * A body of an older draft is refused instead of being read as a receipt.
     *
     * The older draft carried the event id as a text, so the control plane could never read
     * it as the number it is now. Such a file is refused instead of being read.
     */
    @Test
    fun aBodyOfAnOlderDraftIsRefused() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val receipt = stoppedReceipt()
        outbox.append(receipt)

        val old = "{\"nodeId\":\"node-1\",\"backendId\":\"android-native\"," +
            "\"ticketId\":\"ticket-9\",\"assignmentId\":\"assign-3\"," +
            "\"controlSessionId\":\"ctl-7\",\"status\":\"stopped\"," +
            "\"at\":\"2026-11-30T12:00:00.000Z\",\"bootId\":\"boot-1\"," +
            "\"eventId\":\"evt-4\",\"receiptId\":\"${receipt.receiptId}\"," +
            "\"assignmentEpoch\":7,\"sessionLifecycleEpoch\":3}"
        File(
            File(directory, AndroidWorkerReceiptOutbox.PENDING_DIRECTORY),
            receipt.receiptId + ".json",
        ).writeText(old, StandardCharsets.UTF_8)

        try {
            outbox.pending(receipt.nodeId, receipt.backendId)
            fail("A body of an older draft was read as a receipt")
        } catch (expected: AndroidWorkerReceiptCorruptException) {
            assertTrue(expected.message!!.contains(receipt.receiptId))
        }
    }

    @Test
    fun theBodyCarriesTheIdentityAndTheValuesItWasDerivedFrom() {
        val receipt = stoppedReceipt()

        val body = json.parseToJsonElement(receipt.toJsonBody()).jsonObject

        assertEquals(
            setOf(
                "nodeId",
                "backendId",
                "ticketId",
                "assignmentId",
                "controlSessionId",
                "status",
                "at",
                "bootId",
                "eventId",
                "receiptId",
                "assignmentEpoch",
                "sessionLifecycleEpoch",
            ),
            body.keys,
        )
        assertEquals(receipt.receiptId, body["receiptId"]?.jsonPrimitive?.content)
        assertEquals("stopped", body["status"]?.jsonPrimitive?.content)
        assertEquals("7", body["assignmentEpoch"]?.jsonPrimitive?.content)
    }

    @Test
    fun aReceiptThatWasWrittenIsReadBackTheSameWay() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val receipt = stoppedReceipt()

        outbox.append(receipt)

        val reopened = AndroidWorkerReceiptOutbox(directory)
        val pending = reopened.pending(receipt.nodeId, receipt.backendId)

        assertEquals(1, pending.size)
        assertEquals(receipt.receiptId, pending[0].receiptId)
        assertEquals(receipt.at, pending[0].at)
        assertEquals(receipt.status, pending[0].status)
    }

    @Test
    fun theSameReceiptIsNotWrittenTwice() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val receipt = stoppedReceipt()

        val first = outbox.append(receipt)
        val second = outbox.append(receipt)

        assertTrue(first is AndroidWorkerReceiptAppendResult.Appended)
        assertTrue(second is AndroidWorkerReceiptAppendResult.AlreadyPending)
        assertEquals(1, outbox.pending(receipt.nodeId, receipt.backendId).size)
    }

    @Test
    fun anotherBodyUnderTheSameIdentityIsRefused() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val receipt = stoppedReceipt()
        outbox.append(receipt)

        val other = File(directory, AndroidWorkerReceiptOutbox.PENDING_DIRECTORY)
        val forged = File(other, receipt.receiptId + ".json")
        forged.writeText(archivedReceipt().toJsonBody(), StandardCharsets.UTF_8)

        try {
            outbox.append(receipt)
            fail("A receipt with another body under the same identity was accepted")
        } catch (expected: AndroidWorkerReceiptConflictException) {
            assertTrue(expected.message!!.contains(receipt.receiptId))
        }
    }

    @Test
    fun aDamagedReceiptIsRefusedInsteadOfSkipped() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val receipt = stoppedReceipt()
        outbox.append(receipt)

        val file = File(
            File(directory, AndroidWorkerReceiptOutbox.PENDING_DIRECTORY),
            receipt.receiptId + ".json",
        )
        file.writeText("{\"nodeId\":\"node-1\"}", StandardCharsets.UTF_8)

        try {
            outbox.pending(receipt.nodeId, receipt.backendId)
            fail("A damaged receipt was read as a receipt")
        } catch (expected: AndroidWorkerReceiptCorruptException) {
            assertTrue(expected.message!!.contains(receipt.receiptId))
        }
    }

    @Test
    fun aReceiptThatDoesNotCarryItsOwnIdentityIsRefused() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val receipt = stoppedReceipt()
        outbox.append(receipt)

        val file = File(
            File(directory, AndroidWorkerReceiptOutbox.PENDING_DIRECTORY),
            receipt.receiptId + ".json",
        )
        file.writeText(archivedReceipt().toJsonBody(), StandardCharsets.UTF_8)

        try {
            outbox.pending(receipt.nodeId, receipt.backendId)
            fail("A receipt with another identity was read as a receipt")
        } catch (expected: AndroidWorkerReceiptCorruptException) {
            assertTrue(expected.message!!.contains(receipt.receiptId))
        }
    }

    @Test
    fun aFileThatIsNotAReceiptIsRefused() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        outbox.append(stoppedReceipt())

        File(
            File(directory, AndroidWorkerReceiptOutbox.PENDING_DIRECTORY),
            "stray.txt",
        ).writeText("hello", StandardCharsets.UTF_8)

        try {
            outbox.pending("node-1", "android-native")
            fail("A file that is not a receipt was accepted")
        } catch (expected: AndroidWorkerReceiptCorruptException) {
            assertTrue(expected.message!!.contains("not a receipt"))
        }
    }

    @Test
    fun onlyTheReceiptsOfTheNodeAndTheBackendAreReturned() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        outbox.append(stoppedReceipt())
        outbox.append(archivedReceipt())

        val pending = outbox.pending("node-1", "android-native")

        assertEquals(1, pending.size)
        assertEquals("node-1", pending[0].nodeId)
    }

    @Test
    fun theNumberOfReturnedReceiptsIsBounded() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        outbox.append(stoppedReceipt())
        outbox.append(archivedReceipt())

        val pending = outbox.pending("node-1", "android-native", limit = 0)

        assertTrue(pending.isEmpty())
    }

    @Test
    fun anAcceptedReceiptLeavesTheOutbox() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val receipt = stoppedReceipt()
        outbox.append(receipt)

        assertTrue(outbox.acknowledge(receipt))
        assertTrue(outbox.pending(receipt.nodeId, receipt.backendId).isEmpty())
    }

    @Test
    fun aReceiptThatIsNotWaitingIsNotAcknowledged() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)

        assertTrue(!outbox.acknowledge(stoppedReceipt()))
    }

    @Test
    fun aReceiptThatIsNotTheStoredOneIsNotAcknowledged() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val receipt = stoppedReceipt()
        outbox.append(receipt)

        val other = receipt.copy(status = AndroidWorkerTerminalReceiptStatus.FAILED)

        assertTrue(!outbox.acknowledge(other))
        assertEquals(1, outbox.pending(receipt.nodeId, receipt.backendId).size)
    }

    @Test
    fun aRefusedReceiptIsMovedIntoTheDeadLetters() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val receipt = stoppedReceipt()
        outbox.append(receipt)

        assertTrue(outbox.deadLetter(receipt, AndroidWorkerReceiptRefusal.NOT_ACCEPTED))
        assertTrue(outbox.pending(receipt.nodeId, receipt.backendId).isEmpty())

        val dead = File(
            File(directory, AndroidWorkerReceiptOutbox.DEAD_LETTER_DIRECTORY),
            receipt.receiptId + ".json",
        )
        assertTrue(dead.isFile)

        val record = json.parseToJsonElement(dead.readText(StandardCharsets.UTF_8)).jsonObject
        assertEquals("not-accepted", record["refusal"]?.jsonPrimitive?.content)
        assertEquals(
            receipt.receiptId,
            (record["receipt"] as JsonObject)["receiptId"]?.jsonPrimitive?.content,
        )
    }

    @Test
    fun aReceiptThatIsNotTheStoredOneIsNotRefusedForGood() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val receipt = stoppedReceipt()
        outbox.append(receipt)

        val other = receipt.copy(status = AndroidWorkerTerminalReceiptStatus.FAILED)

        assertTrue(!outbox.deadLetter(other, AndroidWorkerReceiptRefusal.NOT_ACCEPTED))
        assertEquals(1, outbox.pending(receipt.nodeId, receipt.backendId).size)
    }

    @Test
    fun theNameOfAReceiptIsItsIdentityAndNothingElse() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val receipt = stoppedReceipt()
        outbox.append(receipt)

        val file = File(
            File(directory, AndroidWorkerReceiptOutbox.PENDING_DIRECTORY),
            receipt.receiptId + ".json",
        )
        assertTrue(file.isFile)

        // The name of the file is built from the identity of the receipt alone, so no value
        // of the receipt can steer the write out of the directory of the outbox.
        assertEquals(1, file.parentFile.listFiles()!!.size)
    }

    @Test
    fun anOutboxThatIsFullRefusesAnotherReceipt() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReceiptOutbox(directory)
        val pending = File(directory, AndroidWorkerReceiptOutbox.PENDING_DIRECTORY)
        assertTrue(pending.mkdirs())
        repeat(AndroidWorkerReceiptOutbox.MAX_PENDING) { index ->
            File(pending, "%032x".format(index) + ".json").writeText("{}", StandardCharsets.UTF_8)
        }

        try {
            outbox.append(stoppedReceipt())
            fail("A receipt was written into an outbox that is full")
        } catch (expected: AndroidWorkerReceiptCapacityException) {
            assertTrue(expected.message!!.contains("as many receipts"))
        }
    }

    @Test
    fun theReceiptHoldsNoSecret() {
        val receipt = stoppedReceipt()

        val body = receipt.toJsonBody()

        listOf("token", "apiKey", "authorization", "bearer", "secret", "password").forEach {
            assertTrue("The body carries a field named $it", !body.contains(it))
        }
    }

    @Test
    fun anUnusableValueIsRefused() {
        try {
            AndroidWorkerTerminalReceipt(
                nodeId = "node 1",
                backendId = "android-native",
                ticketId = "ticket-9",
                assignmentId = "assign-3",
                controlSessionId = "ctl-7",
                status = AndroidWorkerTerminalReceiptStatus.STOPPED,
                at = "2026-11-30T12:00:00.000Z",
                bootId = "boot-1",
                eventId = 4,
                assignmentEpoch = 7,
                sessionLifecycleEpoch = 3,
            )
            fail("A receipt with an unusable value was accepted")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("node id"))
        }
    }

    @Test
    fun anEpochThatIsOutOfRangeIsRefused() {
        try {
            AndroidWorkerTerminalReceipt(
                nodeId = "node-1",
                backendId = "android-native",
                ticketId = "ticket-9",
                assignmentId = "assign-3",
                controlSessionId = "ctl-7",
                status = AndroidWorkerTerminalReceiptStatus.STOPPED,
                at = "2026-11-30T12:00:00.000Z",
                bootId = "boot-1",
                eventId = 4,
                assignmentEpoch = AndroidWorkerTerminalReceiptId.MAX_EPOCH + 1,
                sessionLifecycleEpoch = 3,
            )
            fail("A receipt with an epoch that is out of range was accepted")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("assignment epoch"))
        }
    }

    /**
     * An event id of zero is refused.
     *
     * The control plane counts its events from one, so an event id of zero is not an event
     * of the control plane.
     */
    @Test
    fun anEventIdOfZeroIsRefused() {
        try {
            AndroidWorkerTerminalReceipt(
                nodeId = "node-1",
                backendId = "android-native",
                ticketId = "ticket-9",
                assignmentId = "assign-3",
                controlSessionId = "ctl-7",
                status = AndroidWorkerTerminalReceiptStatus.STOPPED,
                at = "2026-11-30T12:00:00.000Z",
                bootId = "boot-1",
                eventId = 0,
                assignmentEpoch = 7,
                sessionLifecycleEpoch = 3,
            )
            fail("A receipt with an event id of zero was accepted")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("event id"))
        }
    }

    /**
     * An event id that is out of range is refused.
     *
     * The control plane reads the event id as an exact integer, so a number that does not
     * fit into an exact integer is not an event id of the control plane.
     */
    @Test
    fun anEventIdThatIsOutOfRangeIsRefused() {
        try {
            AndroidWorkerTerminalReceipt(
                nodeId = "node-1",
                backendId = "android-native",
                ticketId = "ticket-9",
                assignmentId = "assign-3",
                controlSessionId = "ctl-7",
                status = AndroidWorkerTerminalReceiptStatus.STOPPED,
                at = "2026-11-30T12:00:00.000Z",
                bootId = "boot-1",
                eventId = AndroidWorkerTerminalReceiptId.MAX_EVENT_ID + 1,
                assignmentEpoch = 7,
                sessionLifecycleEpoch = 3,
            )
            fail("A receipt with an event id that is out of range was accepted")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("event id"))
        }
    }

    /** A directory of the test that is removed when the test is done. */
    private fun temporaryDirectory(): File {
        val directory = File.createTempFile("receipt-outbox", "")
        assertTrue(directory.delete())
        assertTrue(directory.mkdirs())
        directory.deleteOnExit()
        return directory
    }
}
