package superagent.android.local.interactive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The process state of the local task screen.
 *
 * The session starts nothing and writes nothing: it admits one run at a time, records the
 * outcome of that run and keeps a bounded history in memory.
 */
class LocalTaskSessionTest {

    @Test
    fun aStartIsAdmittedOnlyWhileNothingRuns() {
        val session = LocalTaskSession()

        val first = session.tryStart("first")

        assertTrue(first is LocalTaskStart.Admitted)
        assertTrue(session.isRunning())
        assertEquals(LocalTaskPhase.RUNNING, session.phase())

        // A second tap while the first run is in flight never reaches the model.
        assertEquals(LocalTaskStart.Busy, session.tryStart("second"))
        assertEquals(1, session.snapshot().size)

        session.complete((first as LocalTaskStart.Admitted).id, LocalTaskRunOutcome.Succeeded("answer"))

        assertFalse(session.isRunning())
        assertEquals(LocalTaskPhase.SUCCEEDED, session.phase())
        assertTrue(session.tryStart("second") is LocalTaskStart.Admitted)
    }

    @Test
    fun aBlankOrTooLongPromptIsRefusedWithoutARun() {
        val session = LocalTaskSession()

        assertEquals(LocalTaskStart.Blank, session.tryStart("   "))
        assertEquals(LocalTaskStart.TooLong, session.tryStart("x".repeat(LocalTaskSession.MAX_PROMPT_LENGTH + 1)))

        assertFalse(session.isRunning())
        assertTrue(session.snapshot().isEmpty())
    }

    @Test
    fun aCancelWinsOverALateResult() {
        val session = LocalTaskSession()
        val id = (session.tryStart("question") as LocalTaskStart.Admitted).id

        assertTrue(session.cancel())

        // The run that was cancelled reports a success afterwards. The late answer never
        // replaces the cancellation the user already saw.
        session.complete(id, LocalTaskRunOutcome.Succeeded("late answer"))

        val entry = session.snapshot().single()
        assertEquals(LocalTaskPhase.CANCELLED, entry.phase)
        assertEquals(LocalTaskSession.CANCELLED_TEXT, entry.text)
        assertFalse(session.isRunning())
    }

    @Test
    fun aCancelWithoutARunIsRefused() {
        val session = LocalTaskSession()

        assertFalse(session.cancel())
        assertEquals(LocalTaskPhase.IDLE, session.phase())
    }

    @Test
    fun aResultOfAnotherRunIsDropped() {
        val session = LocalTaskSession()
        val first = (session.tryStart("first") as LocalTaskStart.Admitted).id
        session.complete(first, LocalTaskRunOutcome.Succeeded("first answer"))
        val second = (session.tryStart("second") as LocalTaskStart.Admitted).id

        // The first run answers again while the second one is in flight.
        session.complete(first, LocalTaskRunOutcome.Succeeded("stale answer"))
        session.complete(second, LocalTaskRunOutcome.Failed("模型端点拒绝了这次请求，请检查模型与密钥设置。"))

        val entries = session.snapshot()
        assertEquals(2, entries.size)
        assertEquals("first answer", entries[0].text)
        assertEquals(LocalTaskPhase.SUCCEEDED, entries[0].phase)
        assertEquals(LocalTaskPhase.FAILED, entries[1].phase)
    }

    @Test
    fun anUnavailableRouteIsAFailureThatAsksForTheSettings() {
        val session = LocalTaskSession()
        val id = (session.tryStart("question") as LocalTaskStart.Admitted).id

        session.complete(
            id,
            LocalTaskRunOutcome.Failed("尚未在本机配置模型，请先在下方“模型设置”中保存。", needsModelConfiguration = true),
        )

        val entry = session.snapshot().single()
        assertEquals(LocalTaskPhase.FAILED, entry.phase)
        assertTrue(entry.needsModelConfiguration)
        assertNull(LocalTaskStatusText.refusal(LocalTaskStart.Admitted(id)))
    }

    @Test
    fun theHistoryIsBoundedAndKeepsTheNewestRuns() {
        val session = LocalTaskSession(capacity = 3)

        repeat(5) { index ->
            val id = (session.tryStart("prompt $index") as LocalTaskStart.Admitted).id
            session.complete(id, LocalTaskRunOutcome.Succeeded("answer $index"))
        }

        val entries = session.snapshot()
        assertEquals(3, entries.size)
        assertEquals(listOf("prompt 2", "prompt 3", "prompt 4"), entries.map { it.prompt })
    }

    @Test
    fun aListenerSeesEveryChangeAndIsReleasedOnce() {
        val session = LocalTaskSession()
        var changes = 0
        val listener = session.addListener { changes++ }

        val id = (session.tryStart("question") as LocalTaskStart.Admitted).id
        session.complete(id, LocalTaskRunOutcome.Succeeded("answer"))
        listener.close()
        listener.close()
        session.tryStart("another")

        assertEquals(2, changes)
    }
}
