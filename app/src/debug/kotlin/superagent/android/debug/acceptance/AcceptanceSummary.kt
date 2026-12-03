package superagent.android.debug.acceptance

/**
 * The phase of the run on the phone.
 *
 * The phase says what the phone is doing. It never says that the acceptance itself passed, that
 * is the decision of the host and the summary shows it.
 */
internal enum class AcceptanceRunPhase {
    /** Nothing runs. */
    IDLE,

    /** The device is prepared and the node service is started. */
    PREPARING,

    /** The host is running the diagnostics. */
    RUNNING,

    /** The user asked the run to stop. */
    STOPPING,

    /** The run is over. */
    FINISHED,
}

/**
 * The summary of a run.
 *
 * The summary is written for a person who reads the result of an acceptance. It names the
 * conclusion, every step of the host, the steps that were not observed as passed and the limits
 * of what this tool can say.
 *
 * The summary never claims more than the evidence allows. A step that needs a person stays
 * "需人工确认", a run that timed out stays "超时未完成", and the line about the physical test
 * says that the result comes from the host and was not repeated on this device.
 */
internal object AcceptanceSummary {

    /** The limits of what this tool reports. */
    const val LIMITATIONS = "限制：锁屏、Doze 与系统强制回收需要人工操作；主机没有给出证据的步骤只显示“需人工确认”，不算通过。" +
        "本结果来自主机返回的状态，本机没有做物理链路复测。"

    /** The text of a step, with the state the host reported. */
    fun stepLabel(step: AcceptanceStep): String {
        val state = when (step.phase) {
            AcceptanceStepPhase.PENDING -> "待执行"
            AcceptanceStepPhase.RUNNING -> "执行中"
            AcceptanceStepPhase.PASSED -> "通过"
            AcceptanceStepPhase.FAILED -> "失败"
            AcceptanceStepPhase.MANUAL -> "需人工确认"
        }
        val detail = step.detail?.takeIf { it.isNotBlank() }?.let { "：$it" } ?: ""
        return "[$state] ${step.id}$detail"
    }

    /**
     * Builds the summary of a run.
     *
     * The conclusion is the decision of the host, the manual steps are named separately and the
     * limits are always written down, so a reader of the summary cannot mistake an untested
     * behaviour for a passed one.
     */
    fun build(
        phase: AcceptanceRunPhase,
        status: AcceptanceStatus?,
        outcome: AcceptanceOutcome?,
        error: AcceptanceError?,
        elapsedMs: Long,
        notes: List<String>,
    ): String {
        val lines = mutableListOf<String>()
        lines += "结论：" + conclusion(phase, outcome, error)
        val runLabel = status?.runId?.take(AcceptancePairing.RUN_LABEL_LENGTH) ?: "—"
        lines += "运行：$runLabel    用时：${formatDuration(elapsedMs)}"
        if (error != null) {
            lines += "原因：${error.message}（${error.code}）"
        }
        if (status != null) {
            lines += "步骤："
            if (status.steps.isEmpty()) {
                lines += "  （主机没有报告任何步骤）"
            } else {
                status.steps.forEach { lines += "  " + stepLabel(it) }
            }
            val unverified = AcceptanceStatusProtocol.unverified(status)
            if (unverified.isNotEmpty()) {
                lines += "未验证的步骤：" + unverified.joinToString(separator = "、") { it.id }
            }
        } else if (phase == AcceptanceRunPhase.FINISHED) {
            lines += "步骤：（本次没有拿到主机状态）"
        }
        if (notes.isNotEmpty()) {
            lines += "本次处理："
            notes.forEach { lines += "  · $it" }
        }
        lines += LIMITATIONS
        return lines.joinToString(separator = "\n")
    }

    /** The conclusion of a run, in one line. */
    private fun conclusion(
        phase: AcceptanceRunPhase,
        outcome: AcceptanceOutcome?,
        error: AcceptanceError?,
    ): String = when {
        outcome == AcceptanceOutcome.PASSED -> "通过（主机报告的每一步都验证通过）"
        outcome == AcceptanceOutcome.PASSED_WITH_MANUAL -> "主机判定通过，但仍有需要人工确认的步骤"
        outcome == AcceptanceOutcome.FAILED -> "失败"
        error?.code == "timeout" -> "超时未完成（未拿到终态的项目按未验证处理）"
        error != null -> "本机侧失败"
        phase == AcceptanceRunPhase.FINISHED -> "已中止（没有结论）"
        else -> "进行中"
    }

    /** A duration in the language of the user. */
    fun formatDuration(millis: Long): String {
        if (millis < 0L) return "0 秒"
        val totalSeconds = millis / 1000L
        val minutes = totalSeconds / 60L
        val seconds = totalSeconds % 60L
        return when {
            minutes <= 0L -> "$seconds 秒"
            seconds == 0L -> "$minutes 分"
            else -> "$minutes 分 $seconds 秒"
        }
    }
}
