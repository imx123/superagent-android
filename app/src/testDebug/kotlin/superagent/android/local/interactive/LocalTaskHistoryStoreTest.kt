package superagent.android.local.interactive

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The history of the local tasks on the disk.
 *
 * The checks walk the promises the history makes to the person of the device: what was asked and
 * what came back is still there when the app is opened again, a run that was in flight when the
 * process went away is interrupted and is never shown as completed, nothing is resumed, and two
 * writes that are close together — or that race — never leave a file that is half of one and half
 * of the other.
 */
class LocalTaskHistoryStoreTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    @Test
    fun anAnswerARefusalAndACancellationAreStillThereAfterARestart() {
        val file = historyFile()
        val first = session(file)

        val answered = (first.tryStart("问题一") as LocalTaskStart.Admitted).id
        first.complete(answered, LocalTaskRunOutcome.Succeeded("回答一"))
        val refused = (first.tryStart("问题二") as LocalTaskStart.Admitted).id
        first.complete(refused, LocalTaskRunOutcome.Failed("尚未在本机配置模型。", needsModelConfiguration = true))
        first.tryStart("问题三")
        assertTrue(first.cancel())

        // A new process reads the very same file.
        val entries = session(file).snapshot()

        assertEquals(listOf("问题一", "问题二", "问题三"), entries.map { it.prompt })
        assertEquals(LocalTaskPhase.SUCCEEDED, entries[0].phase)
        assertEquals("回答一", entries[0].text)
        assertEquals(LocalTaskPhase.FAILED, entries[1].phase)
        assertTrue(entries[1].needsModelConfiguration)
        assertEquals(LocalTaskPhase.CANCELLED, entries[2].phase)
        assertEquals(LocalTaskSession.CANCELLED_TEXT, entries[2].text)
    }

    @Test
    fun aRunThatWasInFlightIsInterruptedAndNeverCompletedOrResumed() {
        val file = historyFile()
        val first = session(file)
        // The process goes away while the run is in flight: nothing is ever recorded for it.
        first.tryStart("还在运行的问题")

        val second = session(file)

        val entry = second.snapshot().single()
        assertEquals(LocalTaskPhase.INTERRUPTED, entry.phase)
        assertEquals(LocalTaskSession.INTERRUPTED_TEXT, entry.text)
        // Nothing runs, and nothing was started by the restore.
        assertFalse(second.isRunning())
        assertEquals(LocalTaskPhase.INTERRUPTED, second.phase())
        // The next run is the next explicit start, and it gets an id of its own.
        val next = second.tryStart("新的问题") as LocalTaskStart.Admitted
        assertTrue(next.id > entry.id)
        assertEquals(2, second.snapshot().size)
    }

    @Test
    fun anInterruptedRunIsShownAsInterruptedOnTheScreen() {
        val text = LocalTaskStatusText.entryPhase(LocalTaskPhase.INTERRUPTED)

        assertTrue(text.contains("中断"))
        assertFalse(text.contains("成功"))
        assertFalse(LocalTaskStatusText.phase(LocalTaskPhase.INTERRUPTED).contains("已完成"))
    }

    @Test
    fun theFileHoldsThePromptAndTheAnswerAndNoCredential() {
        val file = historyFile()
        val session = session(file)
        val id = (session.tryStart("问题") as LocalTaskStart.Admitted).id
        session.complete(id, LocalTaskRunOutcome.Succeeded("回答"))

        val body = file.readText()

        assertTrue(body.contains("问题"))
        assertTrue(body.contains("回答"))
        assertFalse(body.contains("Bearer"))
        assertFalse(body.contains("apiKey"))
    }

    @Test
    fun theHistoryIsBoundedAndKeepsTheNewestRuns() {
        val file = historyFile()
        val session = LocalTaskSession(capacity = 3, history = LocalTaskHistoryStore(file, capacity = 3))

        repeat(5) { index ->
            val id = (session.tryStart("prompt $index") as LocalTaskStart.Admitted).id
            session.complete(id, LocalTaskRunOutcome.Succeeded("answer $index"))
        }

        val entries = LocalTaskHistoryStore(file, capacity = 3).load()
        assertEquals(listOf("prompt 2", "prompt 3", "prompt 4"), entries.map { it.prompt })
    }

    @Test
    fun aDamagedFileIsNoHistoryAndNeverAGuess() {
        val file = historyFile()
        file.parentFile?.mkdirs()
        file.writeText("not json")
        assertTrue(session(file).snapshot().isEmpty())

        file.writeText("""[{"id":1,"prompt":"p","phase":"NOT_A_PHASE","text":"t"}]""")
        assertTrue(session(file).snapshot().isEmpty())

        // A file that is missing is an empty history as well.
        assertTrue(session(historyFile("other")).snapshot().isEmpty())
    }

    @Test
    fun writesThatRaceLeaveTheFileOfOneWholeWrite() {
        val file = historyFile()
        val store = LocalTaskHistoryStore(file)
        val writers = 8
        val start = CountDownLatch(1)
        val done = CountDownLatch(writers)
        val failures = ArrayList<Throwable>()
        val threads = (0 until writers).map { index ->
            Thread {
                try {
                    start.await()
                    store.save(
                        (1..20).map { step ->
                            LocalTaskEntry(
                                id = index * 100L + step,
                                prompt = "writer $index step $step",
                                phase = LocalTaskPhase.SUCCEEDED,
                                text = "answer",
                            )
                        },
                    )
                } catch (failure: Throwable) {
                    synchronized(failures) { failures += failure }
                } finally {
                    done.countDown()
                }
            }.apply { start() }
        }
        // A reader looks at the file itself while the writers do, and it never reads a file that
        // is half written: every body it sees is one whole write of one writer.
        val readerStop = CountDownLatch(1)
        val reader = Thread {
            try {
                while (readerStop.count > 0) {
                    // The file may not be there yet, and a reader may hold it open for a moment.
                    val body = runCatching { file.readText() }.getOrNull() ?: continue
                    if (body.isBlank()) continue
                    val array = Json.parseToJsonElement(body) as JsonArray
                    assertEquals(20, array.size)
                    val writers = array.map { element ->
                        val prompt = ((element as JsonObject)["prompt"] as JsonPrimitive).content
                        prompt.substringBefore(" step")
                    }
                    assertEquals(1, writers.distinct().size)
                }
            } catch (failure: Throwable) {
                synchronized(failures) { failures += failure }
            }
        }.apply { start() }

        start.countDown()
        assertTrue(done.await(30, TimeUnit.SECONDS))
        readerStop.countDown()
        reader.join(30_000)
        threads.forEach { it.join(30_000) }

        assertTrue(failures.joinToString { it.toString() }, failures.isEmpty())
        // The file that is left is one whole write, and it is the newest one that was made.
        val entries = store.load()
        assertEquals(20, entries.size)
        assertEquals(1, entries.map { it.prompt.substringBefore(" step") }.distinct().size)
    }

    @Test
    fun writesThatFollowEachOtherCloselyNeverLoseTheNewestState() {
        val file = historyFile()
        val session = session(file)

        // A run is admitted and completed again and again without a pause: every state is written,
        // and the file holds the last one.
        repeat(30) { index ->
            val id = (session.tryStart("prompt $index") as LocalTaskStart.Admitted).id
            session.complete(id, LocalTaskRunOutcome.Succeeded("answer $index"))
        }

        val entries = LocalTaskHistoryStore(file).load()
        assertEquals(20, entries.size)
        assertEquals("prompt 29", entries.last().prompt)
        assertEquals("answer 29", entries.last().text)
        assertTrue(entries.none { it.phase == LocalTaskPhase.RUNNING })
    }

    // ---------------------------------------------------------------- helpers

    /** The file of the history of one device. */
    private fun historyFile(name: String = "queue"): File = File(folder.newFolder(name), "history.json")

    /** The session of a process that reads and writes the given file. */
    private fun session(file: File): LocalTaskSession = LocalTaskSession(history = LocalTaskHistoryStore(file))
}
