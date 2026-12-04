package superagent.android.local.interactive

import cc.noharry.agent.TurnResult
import cc.noharry.agent.TurnStatus
import java.io.IOException

/**
 * The outcome of one run of a local task, as the screen shows it.
 *
 * The outcome never carries a raw exception, a provider header or a body of a response of
 * the endpoint: a failure is a short actionable sentence and nothing else.
 */
internal sealed interface LocalTaskRunOutcome {

    /** The turn completed and the model answered with prose. */
    data class Succeeded(val text: String) : LocalTaskRunOutcome

    /**
     * The turn did not complete.
     *
     * [needsModelConfiguration] is true when the model of this device is the reason, so the
     * screen can point at the settings instead of asking the user to retry.
     */
    data class Failed(val message: String, val needsModelConfiguration: Boolean = false) : LocalTaskRunOutcome

    /** The run was cancelled by the user of this device. */
    data object Cancelled : LocalTaskRunOutcome
}

/** Maps a finished turn and a failure of a run onto the outcome the screen shows. */
internal object LocalTaskTurnProjection {

    /** The answer of a turn that completed without any prose. */
    const val EMPTY_ANSWER = "模型没有返回文字内容，请换一种问法再试。"

    /** The outcome of a turn that really ended. */
    fun of(result: TurnResult): LocalTaskRunOutcome =
        if (result.status != TurnStatus.COMPLETED) {
            LocalTaskRunOutcome.Failed(failureMessage(result.status.toString()))
        } else {
            ofCompleted(result.finalResponse)
        }

    /** The outcome of a completed turn, by the prose it carries. */
    fun ofCompleted(prose: String?): LocalTaskRunOutcome =
        if (prose.isNullOrBlank()) LocalTaskRunOutcome.Failed(EMPTY_ANSWER) else LocalTaskRunOutcome.Succeeded(prose.trim())

    /**
     * The outcome of a run that threw.
     *
     * Only the kind of the failure is read. The message of the failure is never shown, because
     * it may carry a body of a response, a header of the provider or a value of the route.
     */
    fun ofFailure(failure: Throwable): LocalTaskRunOutcome = when (failure) {
        is IOException -> LocalTaskRunOutcome.Failed("无法连接已配置的模型端点，请检查手机网络与端点地址。")
        is IllegalStateException -> LocalTaskRunOutcome.Failed("本地任务运行时暂时不可用，请稍后重试。")
        else -> LocalTaskRunOutcome.Failed("任务运行失败，请稍后重试。")
    }

    /** The message of a turn that did not complete, by the state the runtime reported. */
    fun failureMessage(status: String): String =
        when (status.lowercase().replace("_", "").replace("-", "")) {
            "aborted", "abort" -> "模型端点中止了这次回答，请稍后重试。"
            "blocked", "block" -> "模型端点拒绝了这次请求，请检查模型与密钥设置。"
            "interrupted", "interrupt" -> "本次回答被中断，请重新运行。"
            "maxtokens", "maxtokenbudget", "maxtoken" -> "回答达到长度上限，请把问题拆小后再试。"
            else -> "本次任务没有完成，请稍后重试。"
        }
}
