package superagent.android.worker

import java.io.File
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * The outbox of the reports of a worker.
 *
 * A report has to wait on the disk until the control plane took it, and it has to keep its
 * identity and its payload stable while it waits. These checks look at the bytes of the outbox
 * and at the bodies that leave it, because both can be checked without a network and without a
 * control plane.
 */
class AndroidWorkerReportOutboxTest {

    private val json = Json { ignoreUnknownKeys = false }

    /** A report of a session that is going on. */
    private fun report(
        callKey: String = "0123456789abcdef0123456789abcdef",
        sessionId: String = "worker-a",
        nodeId: String = "node-1",
        backendId: String = "android-native",
        ticketId: String = "t",
        assignmentId: String = "a",
        assignmentEpoch: Long = 0L,
        sessionLifecycleEpoch: Long = 0L,
        toolTokenVersion: Long = 0L,
        state: AndroidWorkerReportState = AndroidWorkerReportState.PROGRESS,
        summary: String = "half way",
        question: String? = null,
    ): AndroidWorkerReportRecord = AndroidWorkerReportRecord(
        callKey = callKey,
        sessionId = sessionId,
        nodeId = nodeId,
        backendId = backendId,
        ticketId = ticketId,
        assignmentId = assignmentId,
        assignmentEpoch = assignmentEpoch,
        sessionLifecycleEpoch = sessionLifecycleEpoch,
        toolTokenVersion = toolTokenVersion,
        report = AndroidWorkerReport(state = state, summary = summary, question = question),
    )

    @Test
    fun aReportThatWasWrittenIsReadBackTheSameWay() {
        val directory = temporaryDirectory()
        val record = report()
        AndroidWorkerReportOutbox(directory).append(record)

        val reopened = AndroidWorkerReportOutbox(directory)
        val pending = reopened.pending("node-1", "android-native")

        assertEquals(1, pending.size)
        assertEquals(record.callKey, pending[0].callKey)
        assertEquals(record.sessionId, pending[0].sessionId)
        assertEquals(record.ticketId, pending[0].ticketId)
        assertEquals(record.assignmentId, pending[0].assignmentId)
        assertEquals(AndroidWorkerReportState.PROGRESS, pending[0].report.state)
        assertEquals("half way", pending[0].report.summary)
        assertNull(pending[0].report.question)
    }

    @Test
    fun theSameReportIsNotWrittenTwice() {
        val outbox = AndroidWorkerReportOutbox(temporaryDirectory())
        val record = report()

        val first = outbox.append(record)
        val second = outbox.append(record)

        assertTrue(first is AndroidWorkerReportAppendResult.Appended)
        assertTrue(second is AndroidWorkerReportAppendResult.AlreadyPending)
        assertEquals(1, outbox.pending("node-1", "android-native").size)
    }

    @Test
    fun anotherBodyUnderTheSameCallKeyIsRefused() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        val record = report()
        outbox.append(record)

        // The same call key with another payload would be a second report under one identity.
        val forged = File(
            File(directory, AndroidWorkerReportOutbox.PENDING_DIRECTORY),
            record.callKey + ".json",
        )
        forged.writeText(report(summary = "another text").toJsonBody(), StandardCharsets.UTF_8)

        try {
            outbox.append(record)
            fail("Another body under the same call key was accepted")
        } catch (expected: AndroidWorkerReportConflictException) {
            assertTrue(expected.message!!.contains(record.callKey))
        }
    }

    @Test
    fun aDamagedReportIsRefusedInsteadOfSkipped() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        val record = report()
        outbox.append(record)

        File(
            File(directory, AndroidWorkerReportOutbox.PENDING_DIRECTORY),
            record.callKey + ".json",
        ).writeText("{\"callKey\":\"nonsense\"}", StandardCharsets.UTF_8)

        try {
            outbox.pending("node-1", "android-native")
            fail("A damaged report was read as a report")
        } catch (expected: AndroidWorkerReportCorruptException) {
            assertTrue(expected.message!!.contains(record.callKey))
        }
    }

    @Test
    fun aFileThatIsNotAReportIsRefused() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        outbox.append(report())

        File(
            File(directory, AndroidWorkerReportOutbox.PENDING_DIRECTORY),
            "stray.txt",
        ).writeText("hello", StandardCharsets.UTF_8)

        try {
            outbox.pending("node-1", "android-native")
            fail("A file that is not a report was accepted")
        } catch (expected: AndroidWorkerReportCorruptException) {
            assertTrue(expected.message!!.contains("not a report"))
        }
    }

    @Test
    fun onlyTheReportsOfTheNodeAndTheBackendAreReturned() {
        val outbox = AndroidWorkerReportOutbox(temporaryDirectory())
        outbox.append(report(callKey = "11111111111111111111111111111111"))
        outbox.append(report(callKey = "22222222222222222222222222222222", nodeId = "node-2"))

        val pending = outbox.pending("node-1", "android-native")

        assertEquals(1, pending.size)
        assertEquals("node-1", pending[0].nodeId)
    }

    @Test
    fun anAcceptedReportLeavesTheOutbox() {
        val outbox = AndroidWorkerReportOutbox(temporaryDirectory())
        val record = report()
        outbox.append(record)

        assertTrue(outbox.acknowledge(record))
        assertTrue(outbox.pending("node-1", "android-native").isEmpty())
    }

    @Test
    fun aReportThatIsNotWaitingIsNotAcknowledged() {
        val outbox = AndroidWorkerReportOutbox(temporaryDirectory())

        assertFalse(outbox.acknowledge(report()))
    }

    @Test
    fun aRefusedReportIsMovedIntoTheDeadLetters() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        val record = report()
        outbox.append(record)

        assertTrue(outbox.deadLetter(record, AndroidWorkerReportRefusal.NOT_ACCEPTED))
        assertTrue(outbox.pending("node-1", "android-native").isEmpty())

        val dead = File(
            File(directory, AndroidWorkerReportOutbox.DEAD_LETTER_DIRECTORY),
            record.callKey + ".json",
        )
        assertTrue(dead.isFile)

        val stored = json.parseToJsonElement(dead.readText(StandardCharsets.UTF_8)).jsonObject
        assertEquals("not-accepted", stored["refusal"]?.jsonPrimitive?.content)
    }

    @Test
    fun theNameOfAReportIsItsCallKeyAndNothingElse() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        val record = report()
        outbox.append(record)

        val file = File(
            File(directory, AndroidWorkerReportOutbox.PENDING_DIRECTORY),
            record.callKey + ".json",
        )
        assertTrue(file.isFile)
        // The name of the file is built from the call key alone, so no value of the report can
        // steer the write out of the directory of the outbox.
        assertEquals(1, file.parentFile.listFiles()!!.size)
    }

    @Test
    fun anOutboxThatIsFullRefusesAnotherReport() {
        val directory = temporaryDirectory()
        val outbox = AndroidWorkerReportOutbox(directory)
        val pending = File(directory, AndroidWorkerReportOutbox.PENDING_DIRECTORY)
        assertTrue(pending.mkdirs())
        repeat(AndroidWorkerReportOutbox.MAX_PENDING) { index ->
            File(pending, "%032x".format(index) + ".json").writeText("{}", StandardCharsets.UTF_8)
        }

        try {
            outbox.append(report())
            fail("A report was written into an outbox that is full")
        } catch (expected: AndroidWorkerReportCapacityException) {
            assertTrue(expected.message!!.contains("as many reports"))
        }
    }

    /**
     * The request of a report carries the three generations of the control plane at its top
     * level, because the control plane reads them there.
     */
    @Test
    fun theRequestCarriesTheThreeGenerationsAtTheTopLevel() {
        val request = report(
            assignmentEpoch = 7L,
            sessionLifecycleEpoch = 3L,
            toolTokenVersion = 5L,
        ).request()

        val body = json.parseToJsonElement(request.toJsonBody()).jsonObject

        assertEquals(
            setOf(
                "ticketId",
                "assignmentId",
                "callKey",
                "report",
                "assignmentEpoch",
                "sessionLifecycleEpoch",
                "toolTokenVersion",
            ),
            body.keys,
        )
        assertEquals("7", body["assignmentEpoch"]?.jsonPrimitive?.content)
        assertEquals("3", body["sessionLifecycleEpoch"]?.jsonPrimitive?.content)
        assertEquals("5", body["toolTokenVersion"]?.jsonPrimitive?.content)

        val report = body["report"]?.jsonObject
        assertNotNull(report)
        assertEquals("progress", report!!["state"]?.jsonPrimitive?.content)
        assertEquals("half way", report["summary"]?.jsonPrimitive?.content)
        // The question is only carried when the model asked one.
        assertNull(report["question"])
    }

    @Test
    fun aQuestionIsCarriedWhenTheModelAskedOne() {
        val body = json.parseToJsonElement(
            report(question = "which branch?").request().toJsonBody(),
        ).jsonObject

        assertEquals(
            "which branch?",
            body["report"]?.jsonObject?.get("question")?.jsonPrimitive?.content,
        )
    }

    /**
     * The confirmation carries the request of the report as it was sent, so the control plane
     * can match the confirmation with the report it already holds.
     */
    @Test
    fun theConfirmationCarriesTheExactRequestOfTheReport() {
        val record = report(assignmentEpoch = 7L, sessionLifecycleEpoch = 3L, toolTokenVersion = 5L)

        val confirm = json.parseToJsonElement(record.confirmBody()).jsonObject

        assertEquals("node-1", confirm["nodeId"]?.jsonPrimitive?.content)
        assertEquals("android-native", confirm["backendId"]?.jsonPrimitive?.content)
        assertEquals("t", confirm["ticketId"]?.jsonPrimitive?.content)
        assertEquals("a", confirm["assignmentId"]?.jsonPrimitive?.content)
        assertEquals(record.callKey, confirm["callKey"]?.jsonPrimitive?.content)

        // The body of the confirmation is the very same request that is sent to the control
        // plane.
        assertEquals(
            json.parseToJsonElement(record.request().toJsonBody()),
            confirm["body"],
        )
    }

    @Test
    fun theOutboxHoldsNoSecret() {
        val record = report()

        val body = record.toJsonBody()

        listOf("token", "apiKey", "authorization", "bearer", "secret", "password").forEach {
            assertTrue("The record carries a field named $it", !body.contains(it))
        }
    }

    @Test
    fun aCallKeyThatIsNotUsableIsRefused() {
        try {
            report(callKey = "not a key")
            fail("A report with an unusable call key was accepted")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("call key"))
        }
    }

    @Test
    fun twoReportsOfTwoCallsHaveTwoCallKeys() {
        val identity = AndroidWorkerReportIdentity(
            sessionId = "worker-a",
            assignmentId = "a",
            ticketId = "t",
            assignmentEpoch = 0L,
            sessionLifecycleEpoch = 0L,
        )

        val first = AndroidWorkerReportCallKey.derive(identity, "thread-1/1")
        val second = AndroidWorkerReportCallKey.derive(identity, "thread-1/2")

        assertNotEquals(first, second)
        assertTrue(AndroidWorkerReportCallKey.isCallKey(first))
    }

    /** The same identity and the same invocation always have the same call key. */
    @Test
    fun theCallKeyOfAnInvocationIsStable() {
        val identity = AndroidWorkerReportIdentity(
            sessionId = "worker-a",
            assignmentId = "a",
            ticketId = "t",
            assignmentEpoch = 0L,
            sessionLifecycleEpoch = 0L,
        )

        assertEquals(
            AndroidWorkerReportCallKey.derive(identity, "thread-1/7"),
            AndroidWorkerReportCallKey.derive(identity, "thread-1/7"),
        )
    }

    /** Two workers never share a call key, even for the same invocation. */
    @Test
    fun theCallKeyIsScopedByTheIdentityOfTheWorker() {
        val first = AndroidWorkerReportIdentity("worker-a", "a", "t", 0L, 0L)
        val second = AndroidWorkerReportIdentity("worker-b", "a", "t", 0L, 0L)

        assertNotEquals(
            AndroidWorkerReportCallKey.derive(first, "thread-1/1"),
            AndroidWorkerReportCallKey.derive(second, "thread-1/1"),
        )
    }

    /** A directory of the test that is removed when the test is done. */
    private fun temporaryDirectory(): File {
        val directory = File.createTempFile("report-outbox", "")
        assertTrue(directory.delete())
        assertTrue(directory.mkdirs())
        directory.deleteOnExit()
        return directory
    }
}
