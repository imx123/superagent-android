package superagent.android.local.intent

/**
 * The names of the refusals of the control plane, as the user of this device reads them.
 *
 * The text says what happened and what the person of this device may do about it. It never carries
 * the words of an intent and never claims that a Ticket, an Assignment or a result exists: an
 * intent the control plane holds is an intent the control plane holds, and nothing more.
 */
internal object WorkIntentReason {

    /** The text of a refusal, for the user interface. */
    fun describe(code: String): String = when (code) {
        "" -> ""
        "intent_conflict" -> "这个 UUID 已经用于另一段话，请重新确认。"
        "intent_not_found" -> "控制端已经不持有这条意图，请重新确认后再提交。"
        "key_unknown" -> "控制端还没有登记这把密钥，请让操作员登记；登记之后会自动重试。"
        "key_revoked" -> "这把密钥已被撤销，请重新确认。"
        "installation_retired" -> "这个安装已被新的安装取代，请重新确认。"
        "signature_invalid" -> "签名与这段话不一致，请重新确认。"
        "invalid_request" -> "请求不符合控制端的约定，请重新确认。"
        "node_unknown" -> "控制端没有登记这个节点。"
        "node_not_android" -> "控制端没有把这个节点当作 Android 节点。"
        "router_refused" -> "控制端的 Router 暂时不收这条消息，稍后会自动重试。"
        "router_failed" -> "控制端没能把这条消息交给 Router，稍后会自动重试。"
        "internal_error" -> "控制端内部出错，稍后会自动重试。"
        "local_request_too_large" -> "内容太长，控制端不会收下。"
        else -> code
    }

    /**
     * How far an intent got at the control plane, as the user of this device reads it.
     *
     * The distinction is the one the control plane itself makes: holding the words is not handing
     * them to anything. `unknown` is said out loud, because a state the control plane's durable
     * data does not hold is not a state this device may round to a nicer word.
     */
    fun describeDispatch(dispatch: String): String = when (dispatch) {
        "" -> ""
        "pending" -> "控制端已接单，还没有交给 Router 或任何工作"
        "dispatched" -> "控制端已接单，并已交给 Router 或它自己的规则处理（不等于已经建了作业）"
        "failed" -> "控制端投递失败：它没能把这段话交出去"
        "unconfirmed" -> "控制端无法确认是否送达：它不会自动再送一次"
        "unknown" -> "控制端无法说明进展：它自己的记录里没有这条状态"
        else -> "控制端状态：$dispatch"
    }
}
