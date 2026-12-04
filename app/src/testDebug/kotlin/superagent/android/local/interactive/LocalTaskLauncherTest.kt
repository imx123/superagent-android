package superagent.android.local.interactive

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The races of the runs of the local task screen.
 *
 * A second tap while a run is in flight never reaches the runner, and a cancel that races with
 * the end of a run leaves the cancellation the user saw in place.
 */
class LocalTaskLauncherTest {

    @Test
    fun aCancelWhileAdmittingTheTaskNeverStartsTheModel() {
        val session = LocalTaskSession()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val runner = LocalTaskRunner { throw AssertionError("Cancelled task started a model call") }
        val launcher = LocalTaskLauncher(session, scope)
        try {
            session.addListener { if (session.isRunning()) launcher.cancel() }.use {
                assertTrue(launcher.start(runner, "question") is LocalTaskStart.Admitted)
            }
            assertEquals(LocalTaskPhase.CANCELLED, session.snapshot().single().phase)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aSecondStartNeverReachesTheModel() = runBlocking {
        val session = LocalTaskSession()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val release = CompletableDeferred<Unit>()
        val calls = AtomicInteger()
        val runner = LocalTaskRunner {
            calls.incrementAndGet()
            release.await()
            LocalTaskRunOutcome.Succeeded("answer")
        }
        val launcher = LocalTaskLauncher(session, scope)
        try {
            assertTrue(launcher.start(runner, "first") is LocalTaskStart.Admitted)
            assertEquals(LocalTaskStart.Busy, launcher.start(runner, "second"))

            release.complete(Unit)
            while (session.isRunning()) delay(10)

            assertEquals(1, calls.get())
            assertEquals(1, session.snapshot().size)
            assertEquals(LocalTaskPhase.SUCCEEDED, session.snapshot().single().phase)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aCancelEndsTheRunAndALateAnswerIsDropped() = runBlocking {
        val session = LocalTaskSession()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val release = CompletableDeferred<Unit>()
        val runner = LocalTaskRunner {
            release.await()
            LocalTaskRunOutcome.Succeeded("late answer")
        }
        val launcher = LocalTaskLauncher(session, scope)
        try {
            val admitted = launcher.start(runner, "question") as LocalTaskStart.Admitted

            assertTrue(launcher.cancel())
            // Nothing runs any more, so a second cancel is refused instead of cancelling a later run.
            assertFalse(launcher.cancel())

            release.complete(Unit)
            // The cancelled job may still unwind; a result that arrives afterwards is dropped.
            session.complete(admitted.id, LocalTaskRunOutcome.Succeeded("late answer"))
            delay(50)

            val entry = session.snapshot().single()
            assertEquals(LocalTaskPhase.CANCELLED, entry.phase)
            assertEquals(LocalTaskSession.CANCELLED_TEXT, entry.text)
            assertFalse(session.isRunning())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aRefusedStartNeverTouchesTheRunner() = runBlocking {
        val session = LocalTaskSession()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val calls = AtomicInteger()
        val runner = LocalTaskRunner {
            calls.incrementAndGet()
            LocalTaskRunOutcome.Succeeded("answer")
        }
        val launcher = LocalTaskLauncher(session, scope)
        try {
            assertEquals(LocalTaskStart.Blank, launcher.start(runner, "  "))

            assertEquals(0, calls.get())
            assertTrue(session.snapshot().isEmpty())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun aRunnerThatThrowsBecomesAShortFailureWithoutItsMessage() = runBlocking {
        val session = LocalTaskSession()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val runner = LocalTaskRunner { throw IllegalStateException("Bearer secret-value must never be shown") }
        val launcher = LocalTaskLauncher(session, scope)
        try {
            launcher.start(runner, "question")
            while (session.isRunning()) delay(10)

            val entry = session.snapshot().single()
            assertEquals(LocalTaskPhase.FAILED, entry.phase)
            assertFalse(entry.text.contains("secret-value"))
            assertEquals(LocalTaskTurnProjection.ofFailure(IllegalStateException("x")).let {
                (it as LocalTaskRunOutcome.Failed).message
            }, entry.text)
        } finally {
            scope.cancel()
        }
    }
}
