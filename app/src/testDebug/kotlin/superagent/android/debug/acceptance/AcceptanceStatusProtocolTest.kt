package superagent.android.debug.acceptance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reader of the status of a run.
 *
 * The contract of the host is exact, so the reader refuses an answer that does not fit it. The
 * tests below walk through the refusals and through the rules that decide whether a run may be
 * called passed.
 */
class AcceptanceStatusProtocolTest {

    private val runId = "run-abc12345"

    private fun refusal(text: String): String {
        try {
            AcceptanceStatusProtocol.parse(text, runId)
        } catch (failure: AcceptanceError) {
            return failure.code
        }
        throw AssertionError("the status was accepted")
    }

    private fun status(
        runId: String = this.runId,
        state: String = "running",
        steps: String = "[{\"id\":\"node\",\"state\":\"passed\"}]",
    ): String = "{\"runId\":\"$runId\",\"state\":\"$state\",\"steps\":$steps}"

    @Test
    fun aValidStatusIsRead() {
        val parsed = AcceptanceStatusProtocol.parse(
            status(steps = "[{\"id\":\"node\",\"state\":\"passed\",\"detail\":\"已连接\"}]"),
            runId,
        )

        assertEquals(runId, parsed.runId)
        assertEquals(AcceptancePhase.RUNNING, parsed.phase)
        assertEquals(1, parsed.steps.size)
        assertEquals("node", parsed.steps[0].id)
        assertEquals(AcceptanceStepPhase.PASSED, parsed.steps[0].phase)
        assertEquals("已连接", parsed.steps[0].detail)
    }

    @Test
    fun aStatusOfAnotherRunIsRefused() {
        assertEquals("run_mismatch", refusal(status(runId = "run-other")))
    }

    @Test
    fun anUnknownStateIsRefused() {
        assertEquals("protocol_violation", refusal(status(state = "starting")))
    }

    @Test
    fun anUnknownStepStateIsRefused() {
        assertEquals(
            "protocol_violation",
            refusal(status(steps = "[{\"id\":\"node\",\"state\":\"ok\"}]")),
        )
    }

    @Test
    fun anUnknownFieldIsRefused() {
        assertEquals(
            "protocol_violation",
            refusal("{\"runId\":\"$runId\",\"state\":\"running\",\"steps\":[],\"extra\":1}"),
        )
    }

    @Test
    fun anUnknownFieldOfAStepIsRefused() {
        assertEquals(
            "protocol_violation",
            refusal(status(steps = "[{\"id\":\"node\",\"state\":\"passed\",\"command\":\"rm -rf\"}]")),
        )
    }

    @Test
    fun aMissingFieldIsRefused() {
        assertEquals("protocol_violation", refusal("{\"runId\":\"$runId\",\"state\":\"running\"}"))
    }

    @Test
    fun aStepThatIsNoObjectIsRefused() {
        assertEquals("protocol_violation", refusal(status(steps = "[\"node\"]")))
    }

    @Test
    fun aRunThatIsStillGoingOnContinues() {
        val parsed = AcceptanceStatusProtocol.parse(status(), runId)

        assertEquals(AcceptanceOutcome.CONTINUE, AcceptanceStatusProtocol.decide(parsed))
    }

    @Test
    fun aRunWhoseStepsPassedIsPassed() {
        val parsed = AcceptanceStatusProtocol.parse(
            status(state = "passed", steps = "[{\"id\":\"node\",\"state\":\"passed\"}]"),
            runId,
        )

        assertEquals(AcceptanceOutcome.PASSED, AcceptanceStatusProtocol.decide(parsed))
    }

    @Test
    fun aRunThatNeedsAPersonIsNotAPlainPass() {
        val parsed = AcceptanceStatusProtocol.parse(
            status(
                state = "passed",
                steps = "[{\"id\":\"node\",\"state\":\"passed\"},{\"id\":\"lock\",\"state\":\"manual\"}]",
            ),
            runId,
        )

        assertEquals(AcceptanceOutcome.PASSED_WITH_MANUAL, AcceptanceStatusProtocol.decide(parsed))
    }

    @Test
    fun aFailedStepOverrulesTheStateOfTheRun() {
        val parsed = AcceptanceStatusProtocol.parse(
            status(
                state = "passed",
                steps = "[{\"id\":\"node\",\"state\":\"passed\"},{\"id\":\"model\",\"state\":\"failed\"}]",
            ),
            runId,
        )

        assertEquals(AcceptanceOutcome.FAILED, AcceptanceStatusProtocol.decide(parsed))
    }

    @Test
    fun aFailedRunIsFailed() {
        val parsed = AcceptanceStatusProtocol.parse(
            status(state = "failed", steps = "[{\"id\":\"node\",\"state\":\"failed\"}]"),
            runId,
        )

        assertEquals(AcceptanceOutcome.FAILED, AcceptanceStatusProtocol.decide(parsed))
    }

    @Test
    fun theStepsThatWereNotObservedAsPassedAreNamed() {
        val parsed = AcceptanceStatusProtocol.parse(
            status(
                state = "running",
                steps = "[{\"id\":\"node\",\"state\":\"passed\"}," +
                    "{\"id\":\"lock\",\"state\":\"manual\"}," +
                    "{\"id\":\"model\",\"state\":\"pending\"}]",
            ),
            runId,
        )

        val unverified = AcceptanceStatusProtocol.unverified(parsed)

        assertEquals(2, unverified.size)
        assertEquals(listOf("lock", "model"), unverified.map { it.id })
    }

    @Test
    fun aDetailIsOnlyTextAndNeverAnAction() {
        val parsed = AcceptanceStatusProtocol.parse(
            status(steps = "[{\"id\":\"node\",\"state\":\"passed\",\"detail\":\"<b>done</b>\"}]"),
            runId,
        )

        assertTrue(parsed.steps[0].detail!!.contains("<b>done</b>"))
    }
}
