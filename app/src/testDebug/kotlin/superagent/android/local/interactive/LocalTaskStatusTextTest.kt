package superagent.android.local.interactive

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.node.NodeServiceState
import superagent.android.node.NodeStatusText
import superagent.android.worker.AndroidWorkerModelRouteMeta
import superagent.android.worker.AndroidWorkerModelState

/**
 * The texts of the states of the screen.
 *
 * A control plane that is not connected never reads as a disabled local task, and a model
 * that is configured is never called an offline model: the screen says only what it knows.
 */
class LocalTaskStatusTextTest {

    @Test
    fun aDisconnectedControlPlaneNeverDisablesTheLocalTask() {
        val disconnected = LocalTaskStatusText.controlPlane(NodeServiceState(false, ""))

        assertTrue(disconnected.contains("未连接"))
        assertTrue(disconnected.contains("不影响本地任务"))
    }

    @Test
    fun aConnectedControlPlaneIsStillNotARequirement() {
        assertTrue(LocalTaskStatusText.controlPlane(NodeServiceState(true, NodeStatusText.CONNECTED)).contains("独立运行"))
        assertTrue(LocalTaskStatusText.controlPlane(NodeServiceState(true, NodeStatusText.RECONNECTING)).contains("不可达"))
    }

    @Test
    fun anOfflinePhoneIsNamedAsTheReasonOfAFailingRequest() {
        assertTrue(LocalTaskStatusText.deviceNetwork(online = false).contains("未联网"))
        assertTrue(LocalTaskStatusText.deviceNetwork(online = true).contains("已联网"))
    }

    @Test
    fun aModelThatIsNotConfiguredAsksForTheSettings() {
        val absent = LocalTaskStatusText.model(AndroidWorkerModelState.Absent, null)
        val unreadable = LocalTaskStatusText.model(AndroidWorkerModelState.Unreadable, null)
        val available = LocalTaskStatusText.model(
            AndroidWorkerModelState.Available,
            AndroidWorkerModelRouteMeta("openai-compatible", "gpt-4o-mini", "https://api.example.com", null),
        )

        assertTrue(absent.contains("尚未配置"))
        assertTrue(unreadable.contains("无法解密"))
        assertTrue(available.contains("已配置"))
        // The reachability of the endpoint is never claimed before a run.
        assertFalse(available.contains("离线"))
    }

    @Test
    fun theRefusalOfAStartIsShortAndActionable() {
        assertNull(LocalTaskStatusText.refusal(LocalTaskStart.Admitted(1L)))
        assertTrue(LocalTaskStatusText.refusal(LocalTaskStart.Busy)!!.contains("取消"))
        assertTrue(LocalTaskStatusText.refusal(LocalTaskStart.Blank)!!.contains("输入"))
        assertTrue(LocalTaskStatusText.refusal(LocalTaskStart.TooLong)!!.contains("缩短"))
    }

    @Test
    fun theRetentionNoteNeverClaimsAResume() {
        // The history is kept on this device only, and a run that was in flight is never resumed.
        assertTrue(LocalTaskStatusText.RETENTION_NOTE.contains("本机"))
        assertTrue(LocalTaskStatusText.RETENTION_NOTE.contains("不参与备份"))
        assertTrue(LocalTaskStatusText.RETENTION_NOTE.contains("被中断"))
        assertTrue(LocalTaskStatusText.RETENTION_NOTE.contains("不会自动恢复"))
    }
}
