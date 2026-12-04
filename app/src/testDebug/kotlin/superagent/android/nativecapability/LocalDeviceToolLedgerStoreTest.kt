package superagent.android.nativecapability

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The history of the calls of the local device tool on the disk.
 *
 * The checks walk the promises the history makes: the records of an earlier process are still
 * there when the app is opened again, a record holds the name, the state, the moment, the short
 * reason and the session and nothing else, calls that race or that follow each other closely are
 * all kept, and writing the history never hands the tool of a second turn to anybody.
 */
class LocalDeviceToolLedgerStoreTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    @After
    fun theSwitchIsOffAgain() {
        LocalDeviceToolSwitch.revoke()
    }

    @Test
    fun theCallsOfAnEarlierProcessAreStillThere() {
        val file = ledgerFile()
        val first = ledger(file)
        first.record(record(1L, LocalDeviceToolStatus.OK, ""))
        first.record(record(2L, LocalDeviceToolStatus.REFUSED, LocalDeviceToolReason.PERMISSION_MISSING))

        // A new process reads the very same file.
        val second = ledger(file)

        val records = second.snapshot()
        assertEquals(2, records.size)
        assertEquals(LocalDeviceToolStatus.OK, records[0].status)
        assertEquals(LocalDeviceToolReason.PERMISSION_MISSING, records[1].reason)
        assertEquals("session-1", records[1].sessionId)
        assertEquals(2L, second.newest()?.atMillis)
    }

    @Test
    fun aRecordHoldsTheNameTheStateTheTimeTheReasonAndTheSessionAndNothingElse() {
        val file = ledgerFile()
        ledger(file).record(record(1L, LocalDeviceToolStatus.OK, ""))

        val body = file.readText()

        assertEquals(
            setOf("sessionId", "toolName", "status", "reason", "atMillis"),
            (Json.parseToJsonElement(body) as JsonArray).flatMap { element ->
                (element as kotlinx.serialization.json.JsonObject).keys
            }.toSet(),
        )
        // The calendar the person selected, the events that were read, a notification, a file and
        // the credential of the model are never part of a record.
        for (forbidden in listOf("牙医", "Bearer", "apiKey", "calendarId", "title")) {
            assertFalse(body.contains(forbidden))
        }
    }

    @Test
    fun aRecordThatIsNotOneTheGateCouldHaveWrittenIsNotRead() {
        val file = ledgerFile()
        file.parentFile?.mkdirs()
        file.writeText(
            """
            [
              {"sessionId":"s","toolName":"${LocalDeviceToolArguments.TOOL_NAME}","status":"ok","reason":"","atMillis":1},
              {"sessionId":"s","toolName":"${LocalDeviceToolArguments.TOOL_NAME}","status":"probably-fine","reason":"","atMillis":2},
              {"sessionId":"s","toolName":"another-tool","status":"ok","reason":"","atMillis":3},
              {"sessionId":"s","toolName":"${LocalDeviceToolArguments.TOOL_NAME}","status":"ok","reason":"牙医","atMillis":4},
              {"sessionId":"s","toolName":"${LocalDeviceToolArguments.TOOL_NAME}","status":"ok","reason":"","atMillis":"5"}
            ]
            """.trimIndent(),
        )

        val records = ledger(file).snapshot()

        assertEquals(1, records.size)
        assertEquals(1L, records.single().atMillis)
    }

    @Test
    fun aDamagedFileIsNoHistoryAndNeverAGuess() {
        val file = ledgerFile()
        file.parentFile?.mkdirs()
        file.writeText("not json")

        assertTrue(ledger(file).snapshot().isEmpty())
        assertNull(ledger(file).newest())
    }

    @Test
    fun callsThatRaceAreAllKeptAndTheFileIsWhole() {
        val file = ledgerFile()
        val capacity = LocalDeviceToolLedger.MAX_CAPACITY
        val ledger = ledger(file, capacity)
        val callers = 8
        val perCaller = 10
        val start = CountDownLatch(1)
        val done = CountDownLatch(callers)
        val failures = ArrayList<Throwable>()
        val threads = (0 until callers).map { caller ->
            Thread {
                try {
                    start.await()
                    repeat(perCaller) { step ->
                        ledger.record(
                            LocalDeviceToolRecord(
                                sessionId = "session-$caller",
                                toolName = LocalDeviceToolArguments.TOOL_NAME,
                                status = LocalDeviceToolStatus.OK,
                                reason = "",
                                atMillis = caller * 1000L + step,
                            ),
                        )
                    }
                } catch (failure: Throwable) {
                    synchronized(failures) { failures += failure }
                } finally {
                    done.countDown()
                }
            }.apply { start() }
        }

        start.countDown()
        assertTrue(done.await(30, TimeUnit.SECONDS))
        threads.forEach { it.join(30_000) }

        assertTrue(failures.joinToString { it.toString() }, failures.isEmpty())
        // The file is one whole array, and it holds every call that was made.
        val array = Json.parseToJsonElement(file.readText()) as JsonArray
        assertEquals(callers * perCaller, array.size)
        val reopened = ledger(file, capacity).snapshot()
        assertEquals(callers * perCaller, reopened.size)
        assertEquals(
            (0 until callers).flatMap { caller -> (0 until perCaller).map { caller * 1000L + it } }.toSet(),
            reopened.map { it.atMillis }.toSet(),
        )
    }

    @Test
    fun callsThatFollowEachOtherCloselyNeverLoseTheNewestRecord() {
        val file = ledgerFile()
        val ledger = ledger(file)

        repeat(50) { index ->
            ledger.record(record(index.toLong(), LocalDeviceToolStatus.REFUSED, LocalDeviceToolReason.NOT_ENABLED))
        }

        val reopened = ledger(file)
        assertEquals(50, reopened.snapshot().size)
        assertEquals(49L, reopened.newest()?.atMillis)
    }

    @Test
    fun theHistoryIsBoundedAndKeepsTheNewestCalls() {
        val file = ledgerFile()
        val ledger = LocalDeviceToolLedger(capacity = 3, store = LocalDeviceToolLedgerStore(file, capacity = 3))

        repeat(5) { index -> ledger.record(record(index.toLong(), LocalDeviceToolStatus.OK, "")) }

        val records = LocalDeviceToolLedger(capacity = 3, store = LocalDeviceToolLedgerStore(file, capacity = 3)).snapshot()
        assertEquals(listOf(2L, 3L, 4L), records.map { it.atMillis })
    }

    @Test
    fun theRecordsOfThisProcessAreKeptWhenTheHistoryIsOpened() {
        val file = ledgerFile()
        // The process recorded into a ledger that had no file yet, and the screen opens the history.
        val earlier = LocalDeviceToolLedger()
        earlier.record(record(1L, LocalDeviceToolStatus.OK, ""))
        val opened = LocalDeviceToolLedger(store = LocalDeviceToolLedgerStore(file))
        opened.restore(earlier.snapshot())

        assertEquals(listOf(1L), ledger(file).snapshot().map { it.atMillis })
    }

    @Test
    fun writingTheHistoryNeverHandsTheToolToASecondTurn() {
        val file = ledgerFile()
        val ledger = ledger(file)
        // The person turned the tool on for the next turn.
        LocalDeviceToolSwitch.setEnabled(true)

        // Exactly one turn takes the permit, whatever is written to the disk meanwhile.
        val permit = LocalDeviceToolSwitch.takeNext()
        assertNotNull(permit)
        ledger.record(record(1L, LocalDeviceToolStatus.OK, ""))
        ledger(file).record(record(2L, LocalDeviceToolStatus.OK, ""))

        assertNull(LocalDeviceToolSwitch.takeNext())
        assertFalse(LocalDeviceToolSwitch.enabled)
        // The permit is ended with the turn, and a later turn needs a new choice of the person.
        LocalDeviceToolSwitch.end(permit!!)
        assertNull(LocalDeviceToolSwitch.takeNext())
        assertFalse(LocalDeviceToolSwitch.attached)
    }

    // ---------------------------------------------------------------- helpers

    /** The file of the history of one device. */
    private fun ledgerFile(name: String = "ledger"): File = File(folder.newFolder(name), "ledger.json")

    /** The ledger of a process that reads and writes the given file. */
    private fun ledger(file: File, capacity: Int = LocalDeviceToolLedger.DEFAULT_CAPACITY): LocalDeviceToolLedger =
        LocalDeviceToolLedger(capacity = capacity, store = LocalDeviceToolLedgerStore(file, capacity))

    /** One record of a call. */
    private fun record(atMillis: Long, status: String, reason: String) = LocalDeviceToolRecord(
        sessionId = "session-1",
        toolName = LocalDeviceToolArguments.TOOL_NAME,
        status = status,
        reason = reason,
        atMillis = atMillis,
    )
}
