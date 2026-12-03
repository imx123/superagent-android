package superagent.android.debug.acceptance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The summary of a run.
 *
 * The summary is what a person reads after an acceptance, so it may never claim more than the
 * evidence allows. The tests below check that a manual step keeps the run from being a plain
 * pass, that a refusal keeps its stable code and that the limits are always written down.
 */
class AcceptanceSummaryTest {

    private fun status(
        phase: AcceptancePhase,
        steps: List<AcceptanceStep>,
    ): AcceptanceStatus = AcceptanceStatus("run-abc12345", phase, steps)

    @Test
    fun aRunWhoseStepsPassedIsReportedAsPassed() {
        val summary = AcceptanceSummary.build(
            phase = AcceptanceRunPhase.FINISHED,
            status = status(AcceptancePhase.PASSED, listOf(AcceptanceStep("node", AcceptanceStepPhase.PASSED, null))),
            outcome = AcceptanceOutcome.PASSED,
            error = null,
            elapsedMs = 72_000L,
            notes = emptyList(),
        )

        assertTrue(summary.contains("通过"))
        assertTrue(summary.contains("[通过] node"))
        assertTrue(summary.contains("1 分 12 秒"))
        assertFalse(summary.contains("未验证的步骤"))
    }

    @Test
    fun aStepThatNeedsAPersonIsNamedAsUntested() {
        val summary = AcceptanceSummary.build(
            phase = AcceptanceRunPhase.FINISHED,
            status = status(
                AcceptancePhase.PASSED,
                listOf(
                    AcceptanceStep("node", AcceptanceStepPhase.PASSED, null),
                    AcceptanceStep("lock", AcceptanceStepPhase.MANUAL, "等人工锁屏"),
                ),
            ),
            outcome = AcceptanceOutcome.PASSED_WITH_MANUAL,
            error = null,
            elapsedMs = 1_000L,
            notes = emptyList(),
        )

        assertTrue(summary.contains("需人工确认"))
        assertTrue(summary.contains("未验证的步骤：lock"))
        assertTrue(summary.contains("限制"))
    }

    @Test
    fun aRefusalKeepsItsStableCode() {
        val summary = AcceptanceSummary.build(
            phase = AcceptanceRunPhase.FINISHED,
            status = null,
            outcome = null,
            error = AcceptanceError("tls_pin_mismatch", "与主机的 TLS 握手失败。"),
            elapsedMs = 3_000L,
            notes = emptyList(),
        )

        assertTrue(summary.contains("tls_pin_mismatch"))
        assertTrue(summary.contains("本机侧失败"))
    }

    @Test
    fun aTimeoutIsNotAPass() {
        val summary = AcceptanceSummary.build(
            phase = AcceptanceRunPhase.FINISHED,
            status = status(AcceptancePhase.RUNNING, listOf(AcceptanceStep("lock", AcceptanceStepPhase.MANUAL, null))),
            outcome = null,
            error = AcceptanceError("timeout", "超过 15 分钟仍然没有拿到终态。"),
            elapsedMs = 900_000L,
            notes = emptyList(),
        )

        assertTrue(summary.contains("超时未完成"))
        assertTrue(summary.contains("timeout"))
    }

    @Test
    fun theNotesOfThePreparationAreShown() {
        val summary = AcceptanceSummary.build(
            phase = AcceptanceRunPhase.FINISHED,
            status = status(AcceptancePhase.PASSED, emptyList()),
            outcome = AcceptanceOutcome.PASSED,
            error = null,
            elapsedMs = 1_000L,
            notes = listOf("已把本次验收的节点凭据写入本机加密存储。"),
        )

        assertTrue(summary.contains("已把本次验收的节点凭据写入本机加密存储。"))
    }

    @Test
    fun aDurationIsWrittenForTheUser() {
        assertEquals("0 秒", AcceptanceSummary.formatDuration(0L))
        assertEquals("45 秒", AcceptanceSummary.formatDuration(45_999L))
        assertEquals("1 分", AcceptanceSummary.formatDuration(60_000L))
        assertEquals("1 分 5 秒", AcceptanceSummary.formatDuration(65_000L))
    }
}
