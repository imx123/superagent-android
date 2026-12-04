package superagent.android.memory.candidate

/**
 * The names of the refusals of the control plane, as the user of this device reads them.
 *
 * The text says what happened and what the person of this device may do about it. It never
 * carries the text of a candidate and never claims that a candidate was approved: a
 * candidate the control plane took waits there for its own review, and this device does not
 * know its result.
 */
internal object MemoryIngressReason {

    /** The text of a refusal, for the user interface. */
    fun describe(code: String): String = when (code) {
        "" -> ""
        "intent_closed" -> "这个意图已经关闭，请重新确认后再提交。"
        "intent_conflict" -> "这个意图已经用于另一条声明，请重新确认。"
        "key_conflict" -> "这个密钥名已经登记了另一把密钥，请重新登记。"
        "key_unknown" -> "控制端还没有登记这把密钥，请让操作员登记；登记之后会自动重试。"
        "key_revoked" -> "这把密钥已被撤销，请重新确认。"
        "installation_retired" -> "这个安装已被新的安装取代，请重新确认。"
        "signature_invalid" -> "签名与正文不一致，请重新确认。"
        "scope_not_permitted" -> "控制端不允许在这个范围里声明，请换一个范围。"
        "source_not_owned" -> "控制端没有这条处置记录，请换一条已送达的处置记录。"
        "submit_refused" -> "控制端拒绝写入这个候选，请重新确认。"
        "invalid_request" -> "请求不符合控制端的约定，请重新确认。"
        "node_unknown" -> "控制端没有登记这个节点。"
        "node_not_android" -> "控制端没有把这个节点当作 Android 节点。"
        "internal_error" -> "控制端内部出错，稍后会自动重试。"
        "local_request_too_large" -> "内容太长，控制端不会收下。"
        else -> code
    }

    /** Where a candidate waits at the control plane, as the user of this device reads it. */
    fun describeStatus(status: String): String = when (status) {
        "" -> ""
        "queued" -> "已提交，等待控制端审核（还没有通过审核）"
        "pending_human_confirm" -> "已提交，等待人工确认（还没有通过审核）"
        else -> "已提交（$status）"
    }

    /**
     * What was decided about one candidate, as the user of this device reads it.
     *
     * The text of a state this device never learned is "未知": a record of an older build, a
     * record that was never asked about and an answer that was lost are all unknown, and unknown
     * is never shown as approved.
     */
    fun describeReview(review: String): String = when (review) {
        MemoryIngressReview.PENDING -> "等待审核（还没有通过审核）"
        MemoryIngressReview.APPROVED -> "已通过审核"
        MemoryIngressReview.REJECTED -> "未通过审核"
        else -> "未知（本机还没有拿到控制端的审核结果）"
    }
}
