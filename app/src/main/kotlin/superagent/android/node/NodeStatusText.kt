package superagent.android.node

/**
 * The console text of the node.
 *
 * Every message is generic and free of the endpoint, the credential and the command payload, so
 * it can be shown to a person without leaking anything.
 */
internal object NodeStatusText {
    const val CONNECTED = "已连接控制端，等待指令"
    const val REGISTERED = "已注册，状态已上报"
    const val HEARTBEAT = "已确认心跳指令"
    const val UNSUPPORTED = "已拒绝暂不支持的指令"
    const val REGISTRATION_REFUSED = "注册请求不被接受，已拒绝"
    const val RECONNECTING = "连接中断，正在重连…"
    const val RESUMING = "按控制端要求恢复读取位置"
    const val TRUST_REJECTED = "证书验证失败，连接已停止；请在 Windows 核对证书。"
    const val CREDENTIAL_REJECTED = "凭据被控制端拒绝，连接已停止"
    const val CONFIGURATION_REJECTED = "连接配置不被接受，连接已停止"
    const val PROTOCOL_ERROR = "控制端返回的数据无法识别，连接已停止"
    const val OBSERVATION_REJECTED = "控制端未接受回执，连接已停止"
    const val SESSION_EXPIRED = "会话已失效，正在重新注册"
    const val INVALID_CONFIGURATION = "连接配置无效，未启动"
    const val PAUSED = "节点连接已暂停"

    /** The messages that travel over the wire. They never contain a payload or a secret. */
    const val MESSAGE_UNSUPPORTED = "The android node does not support this command type."
    const val MESSAGE_IDENTITY_MISMATCH = "The registration names another node."
    const val MESSAGE_NOT_REGISTERED = "The node is not registered in this session."
}
