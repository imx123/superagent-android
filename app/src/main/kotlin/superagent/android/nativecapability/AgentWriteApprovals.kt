package superagent.android.nativecapability

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.material3.Text
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import superagent.android.phone.TrialSheet

internal data class WritePreview(val id: String, val summary: String)

// Only the human-facing host has answer(). No tool parses or accepts an approval/token argument.
// Waiting runs on the local task IO thread, never on the UI thread. Nothing persists or replays.
internal class WriteApprovalQueue(private val timeoutMs: Long = 60_000) {
    private data class Pending(val preview: WritePreview,val latch: CountDownLatch = CountDownLatch(1),var yes: Boolean = false)
    private val lock = Any()
    private var host: Any? = null
    private var current: Pending? = null
    private val state = MutableStateFlow<WritePreview?>(null)
    val previews = state.asStateFlow()

    fun resume(owner: Any) = synchronized(lock) {
        if(host !== owner) { cancelLocked(); host = owner }
    }
    fun pause(owner: Any) = synchronized(lock) {
        if(host === owner) { host = null; cancelLocked() }
    }
    private fun cancelLocked() {
        current?.let { it.yes = false; it.latch.countDown() }
        current = null
        state.value = null
    }
    fun answer(owner: Any, id: String, yes: Boolean) = synchronized(lock) {
        current?.takeIf { host === owner && it.preview.id == id && it.latch.count > 0 }?.let {
            it.yes = yes
            it.latch.countDown()
            state.value = null
        }
        Unit
    }
    fun await(summary: String, stillAllowed: () -> Boolean): Boolean {
        if(!stillAllowed()) return false
        val p = synchronized(lock) {
            if(host == null || current != null) return false
            Pending(WritePreview(UUID.randomUUID().toString(),summary)).also { current = it; state.value = it.preview }
        }
        try {
            val start = System.nanoTime()
            while(stillAllowed() && (System.nanoTime()-start)/1_000_000 < timeoutMs) {
                if(p.latch.await(150,TimeUnit.MILLISECONDS))
                    return synchronized(lock) { current === p && host != null && p.yes } && stillAllowed()
            }
            return false
        } catch(e: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        } finally {
            synchronized(lock) { if(current === p) cancelLocked() }
        }
    }
}

internal val deviceWriteApprovals = WriteApprovalQueue()

@Composable
internal fun AgentWriteConfirmationHost() {
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        fun update() {
            if(owner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) deviceWriteApprovals.resume(owner)
            else deviceWriteApprovals.pause(owner)
        }
        val observer = LifecycleEventObserver { _, _ -> update() }
        owner.lifecycle.addObserver(observer)
        update()
        onDispose { owner.lifecycle.removeObserver(observer); deviceWriteApprovals.pause(owner) }
    }
    val p by deviceWriteApprovals.previews.collectAsState()
    p?.let { item ->
        TrialSheet("智能体请求修改本机数据", { deviceWriteApprovals.answer(owner,item.id,false) },
            "同意这一次修改", { deviceWriteApprovals.answer(owner,item.id,true) }) {
            Text(item.summary)
            Text("此操作仅确认本条提议。关闭、切走或超时不会写入。")
        }
    }
}
