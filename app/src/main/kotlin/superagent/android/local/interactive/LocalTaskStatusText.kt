package superagent.android.local.interactive

import superagent.android.node.NodeServiceState
import superagent.android.node.NodeStatusText
import superagent.android.worker.AndroidWorkerModelRouteMeta
import superagent.android.worker.AndroidWorkerModelState

/**
 * The short texts of the states the screen shows.
 *
 * The three states are separate on purpose: the network of the phone, the connection to the
 * control plane and the reachability of the model are three different things. A control plane
 * that is not connected never disables a local task, and a model that answers is never an
 * "offline model": the screen only ever says what it knows.
 */
internal object LocalTaskStatusText {

    /** The state of the network of the phone, as the system reports it. */
    fun deviceNetwork(online: Boolean): String = if (online) {
        "手机网络：已联网"
    } else {
        "手机网络：未联网，模型端点可能不可达"
    }

    /** The state of the connection to the control plane. */
    fun controlPlane(state: NodeServiceState): String = when {
        !state.running -> "控制面：未连接（不影响本地任务）"
        state.status == NodeStatusText.CONNECTED -> "控制面：已连接（本地任务仍独立运行）"
        state.status == NodeStatusText.RECONNECTING -> "控制面：暂时不可达，正在重连"
        else -> "控制面：连接尚未确认"
    }

    /** The state of the model that is configured on this device. */
    fun model(state: AndroidWorkerModelState, meta: AndroidWorkerModelRouteMeta?): String = when (state) {
        AndroidWorkerModelState.Absent -> "模型：尚未配置，请先在“模型设置”中保存"
        AndroidWorkerModelState.Unreadable -> "模型：本机保存的设置无法解密，请重新填写并保存"
        AndroidWorkerModelState.Available -> if (meta == null) {
            "模型：已配置"
        } else {
            "模型：已配置（是否可达以运行结果为准）"
        }
    }

    /** The phase of the newest run. */
    fun phase(phase: LocalTaskPhase): String = when (phase) {
        LocalTaskPhase.IDLE -> "状态：尚未运行"
        LocalTaskPhase.RUNNING -> "状态：运行中…"
        LocalTaskPhase.SUCCEEDED -> "状态：已完成"
        LocalTaskPhase.FAILED -> "状态：失败"
        LocalTaskPhase.CANCELLED -> "状态：已取消"
        LocalTaskPhase.INTERRUPTED -> "状态：上次运行被中断"
    }

    /** The label of one entry of the history. */
    fun entryPhase(phase: LocalTaskPhase): String = when (phase) {
        LocalTaskPhase.IDLE -> "未运行"
        LocalTaskPhase.RUNNING -> "运行中"
        LocalTaskPhase.SUCCEEDED -> "成功"
        LocalTaskPhase.FAILED -> "失败"
        LocalTaskPhase.CANCELLED -> "已取消"
        LocalTaskPhase.INTERRUPTED -> "被中断"
    }

    /** The reason a start was refused, or null when the start was admitted. */
    fun refusal(start: LocalTaskStart): String? = when (start) {
        is LocalTaskStart.Admitted -> null
        LocalTaskStart.Busy -> "已有任务在运行，请等待完成或先取消。"
        LocalTaskStart.Blank -> "请先输入要问的内容。"
        LocalTaskStart.TooLong -> "输入过长，请缩短后再运行。"
    }

    /**
     * The note about the retention of the history.
     *
     * The history is kept on this device only, in the private directory of the app and outside of
     * the backup, and it is bounded. A run that was in flight when the app went away is shown as
     * interrupted and is never resumed: the next run is the next tap.
     */
    const val RETENTION_NOTE =
        "问题发往你配置的模型。历史只保存在本机（应用私有目录、不参与备份、条数有限），" +
            "进程退出时还在运行的任务会显示为被中断，不会自动恢复，也不会被标成完成。"
}
