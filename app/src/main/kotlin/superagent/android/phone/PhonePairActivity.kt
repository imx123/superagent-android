package superagent.android.phone

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlinx.serialization.json.*
import superagent.android.memory.candidate.*
import superagent.android.node.*

/** Attended enrollment only: backgrounding the screen abandons the transaction. The server
 * challenge expires independently; it cannot be redeemed without a fresh install-key signature. */
class PhonePairActivity : TrialActivity() {
    private val store by lazy { NodeCredentialStore(applicationContext) }
    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var epoch = 0L
    private var current: PhonePairTransport? = null
    private var operation: Future<*>? = null
    private var input by mutableStateOf("")
    private var saved by mutableStateOf("")
    private var busy by mutableStateOf(false)
    private var code by mutableStateOf("")
    private var status by mutableStateOf("")
    private var replace by mutableStateOf(false)
    private val lanGrant=registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) requestStart() else status="没有局域网访问权限，未配对。也可以使用 Tailscale。"
    }
    private var prior: NodeEnrollment? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        setContent { TrialTheme {
            Surface(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding()
                    .verticalScroll(rememberScrollState()).padding(22.dp), verticalArrangement=Arrangement.spacedBy(14.dp)) {
                    TextButton(onClick = { finish() }) { Text("返回") }
                    Text("配对 Windows", style=MaterialTheme.typography.headlineMedium)
                    Text(if (saved.isEmpty()) "输入电脑地址，然后在电脑上核对一次。无需复制令牌或证书。"
                        else "已保存的配对：$saved。日常使用无需再次配对。")
                    OutlinedTextField(input, { input=it.take(350) }, singleLine=true, enabled=!busy,
                        label={ Text("电脑 IP 或主机名") }, placeholder={ Text("100.64.1.2 或电脑的 Tailscale 名") },
                        modifier=Modifier.fillMaxWidth())
                    Text("默认 HTTPS 443；其他端口可填 IP:端口。", style=MaterialTheme.typography.bodySmall)
                    if (!busy) Button(onClick=::requestStart, enabled=input.isNotBlank()) { Text(if(saved.isEmpty()) "配对" else "重新配对") }
                    if (code.isNotEmpty()) {
                        Text(code,style=MaterialTheme.typography.displayMedium)
                        Text("在电脑控制面的「手机配对」核对这六位数字。完全一致才点同意，不一致请拒绝。")
                    }
                    if (busy) OutlinedButton(onClick={ abandon(); status="已取消，本机不会领取此配对。" }) { Text("取消配对") }
                    if (status.isNotBlank()) Text(status)
                    if (!busy) TextButton(onClick={ startActivity(Intent(this@PhonePairActivity,NodeConnectionActivity::class.java)) }) {
                        Text("高级：手动配置与 Worker")
                    }
                }
                if(replace) TrialSheet("替换本机已保存的配对？", { replace=false; prior=null }, "继续配对", {
                    replace=false; start()
                }) { Text("只在电脑同意并成功领取后替换。若节点或电脑改变，原任务历史可能不可用。已启动的 Worker 会暂停，须自行重新开启。") }
            }
        } }
    }
    override fun onStart() {
        super.onStart()
        saved=runCatching { store.readMeta()?.endpoint.orEmpty() }.getOrElse { "无法读取，请查看高级配置" }
    }
    private fun requestStart() {
        if (busy) return
        val address=runCatching { PhonePairProtocol.address(input) }.getOrElse { status=message("address"); return }
        if (PhoneLanAccess.missing(this,address)) {
            lanGrant.launch(PhoneLanAccess.PERMISSION); return
        }
        prior=runCatching { store.read() }.getOrElse { status="原配对无法读取，没有覆盖。可在高级配置中检查。"; return }
        if (prior != null) replace=true else start()
    }
    private fun start() {
        if (busy) return
        val address=runCatching { PhonePairProtocol.address(input) }.getOrElse { status=message("address"); return }
        val before=prior
        val serial=++epoch
        busy=true; code=""; status="正在联系电脑…"
        val transport=PhonePairTransport(); current=transport
        fun active(){ if (epoch != serial || Thread.currentThread().isInterrupted) throw InterruptedException() }
        operation=io.submit {
            try {
                transport.open(address); active()
                val signer=MemoryStatementSigner()
                val install=try { MemoryInstallationManager.open(applicationContext).forPairing() }
                    catch (_: MemoryInstallationException) { throw PairingProblem("installation") }
                demand(signer.keyId() == install.keyId && signer.publicKeyDer()?.let(MemoryBase64Url::encode) == install.publicKey, "installation")
                val label=Build.MODEL.orEmpty().filter { it.isLetterOrDigit() || it in " ._-" }.trim().take(48).ifEmpty { "Android" }
                val claim=PhonePairProtocol.Claim(install,label,PhonePairProtocol.nonce())
                val reply=transport.post("begin",buildJsonObject { put("commitment",claim.commitment) })
                transport.selectOrigin(PhonePairProtocol.str(reply,"origin"))
                val now=System.currentTimeMillis()
                val session=PhonePairProtocol.challenge(claim,reply,transport.origin,transport.pin,now)
                val deadline=SystemClock.elapsedRealtime() + (session.expires-now)
                active()
                val reveal=transport.post("reveal",session.revealBody(signer::sign))
                demand(reveal.keys == setOf("state") && PhonePairProtocol.str(reveal,"state")=="pending")
                runOnUiThread { if(serial==epoch) { code=session.code; status="等待电脑确认，请留在本页。" } }
                while(true) {
                    Thread.sleep(2500); active()
                    demand(SystemClock.elapsedRealtime()<deadline && System.currentTimeMillis()<session.expires,"expired")
                    val poll=transport.post("poll",session.pollBody(signer::sign))
                    when (PhonePairProtocol.str(poll,"state")) {
                        "pending" -> demand(poll.keys==setOf("state"))
                        "rejected" -> throw PairingProblem("rejected")
                        "expired" -> throw PairingProblem("expired")
                        "approved" -> {
                            val grant=session.grant(poll)
                            active()
                            runOnUiThread {
                                if(serial==epoch) {
                                    try {
                                        demand(SystemClock.elapsedRealtime()<deadline,"expired")
                                        demand(store.read()==before,"changed")
                                        demand(MemoryInstallationStore.open(this).read()==install && signer.keyId()==install.keyId,"installation")
                                        store.write(grant)
                                        NodeConnectionHost.requestPause(this)
                                        saved=grant.endpoint
                                        status="已配对。返回任务页即可使用；断网不需要重新配对。"
                                    } catch (_: Exception) { status="无法保存本次配对。请重新发起配对，不要卸载应用。" }
                                    abandon()
                                }
                            }
                            break
                        }
                        else -> throw PairingProblem("invalid_peer")
                    }
                }
            } catch (e: Exception) {
                runOnUiThread { if(serial==epoch) {
                    status=message((e as? PairingProblem)?.reason ?: if (NodeTls.trustFailure(e)) "trust" else "network")
                    abandon()
                } }
            } finally { transport.close() }
        }
    }
    private fun message(reason: String)=when(reason){
        "address" -> "请输入 IP、主机名或 IP:端口，只支持 HTTPS，不能包含路径或帐号。"
        "route" -> "证书上的主机名未解析到这台电脑。请启用 Tailscale DNS、填写可访问的全名，或让局域网证书包含该 IP。"
        "installation" -> "安装密钥与本机记录不一致，未配对。请检查高级配置。"
        "expired" -> "配对码已失效，请重新点配对。"
        "rejected" -> "电脑已拒绝，本机没有更改。"
        "rate" -> "配对请求过于频繁，请稍后再试。"
        "unavailable" -> "电脑未提供新版配对服务，或请求已失效。"
        "trust","hostname","invalid_peer" -> "未能验证这台电脑。请检查地址、HTTPS 证书，或直接使用电脑的 Tailscale 全名。"
        "refused" -> "电脑未接受此配对请求。请检查控制面的配对状态。"
        else -> "连接未证实，未保存。请检查网络、Windows 配对服务和地址，再重新配对。"
    }
    private fun abandon(){
        epoch++; current?.close(); current=null; operation?.cancel(true); operation=null
        prior=null; code=""; busy=false; replace=false
    }
    override fun onStop(){ if(busy || replace) { abandon(); status="离开页面后已取消。需要时请重新配对。" }; super.onStop() }
    override fun onDestroy(){ abandon(); io.shutdownNow(); super.onDestroy() }
}
