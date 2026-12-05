package superagent.android.phone

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import java.util.concurrent.Executors
import java.util.concurrent.Future
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import superagent.android.BuildConfig
import superagent.android.memory.candidate.MemoryBase64Url
import superagent.android.memory.candidate.MemoryInstallationException
import superagent.android.memory.candidate.MemoryInstallationManager
import superagent.android.memory.candidate.MemoryInstallationStore
import superagent.android.memory.candidate.MemoryStatementSigner
import superagent.android.node.NodeConnectionActivity
import superagent.android.node.NodeConnectionHost
import superagent.android.node.NodeCredentialStore
import superagent.android.node.NodeEnrollment
import superagent.android.node.NodeTls
import superagent.android.node.PhoneLanAccess

/**
 * The pairing of this phone with its Windows control plane, as a host that can live inside another page.
 *
 * The person types the address of the computer, the phone shows six digits, and the operator on the
 * computer agrees when the digits match. Nothing is copied by hand: no token, no certificate. A
 * pairing in flight is abandoned the moment the page is not the one in front, exactly as leaving the
 * screen did; the challenge of the server expires on its own and cannot be redeemed without a fresh
 * signature of the installation key.
 *
 * @param onBack the way out of the page.
 * @param onAdvanced the old manual credentials and the worker settings, which the pairing replaced.
 * @param active true while this page is the one in front of the others.
 */
@Composable
internal fun PhonePairHost(onBack: () -> Unit, onAdvanced: () -> Unit, active: Boolean = true) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val controller = remember(context) { PhonePairController(context.applicationContext) }
    val lanGrant = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) controller.requestStart(activity)
        else controller.say("没有局域网访问权限，未配对。也可以使用 Tailscale。", alarm = true)
    }

    // The page follows the flag of the page: it reads what is saved when it comes to the front, and
    // it abandons a pairing in flight the moment it is not the page in front any more.
    DisposableEffect(active) {
        if (active) controller.refreshSaved() else controller.leave()
        onDispose { }
    }
    DisposableEffect(Unit) {
        onDispose { controller.shutdown() }
    }

    // The six digits are the secret of a pairing in flight, so the window is protected while one is
    // running. A build that protects its windows anyway keeps its own protection.
    val secure = controller.busy
    DisposableEffect(activity, secure) {
        val window = activity?.window
        val added = secure && window != null && !BuildConfig.PROTECT_SENSITIVE_WINDOWS
        if (added) window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        onDispose { if (added) window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { TrialTopBar("配对 Windows", onBack) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            TrialSection("电脑地址") {
                Text(
                    if (controller.saved.isEmpty()) "输入电脑地址，然后在电脑上核对一次。无需复制令牌或证书。"
                    else "已保存的配对：${controller.saved}。日常使用无需再次配对。",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OutlinedTextField(
                    value = controller.input,
                    onValueChange = controller::type,
                    singleLine = true,
                    enabled = !controller.busy,
                    label = { Text("电脑 IP 或主机名") },
                    placeholder = { Text("100.64.1.2 或电脑的 Tailscale 名") },
                    modifier = Modifier.fillMaxWidth(),
                )
                TrialNote("默认 HTTPS 443；其他端口可填 IP:端口。")
                if (!controller.busy) {
                    Button(
                        onClick = { if (controller.requestStart(activity)) lanGrant.launch(PhoneLanAccess.PERMISSION) },
                        enabled = controller.input.isNotBlank(),
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text(if (controller.saved.isEmpty()) "配对" else "重新配对") }
                }
            }
            if (controller.code.isNotEmpty()) {
                TrialSection("六位码") {
                    Text(controller.code, style = MaterialTheme.typography.displayMedium.tabular())
                    TrialNote("在电脑控制面的「手机配对」核对这六位数字。完全一致才点同意，不一致请拒绝。")
                }
            }
            if (controller.busy) {
                OutlinedButton(
                    onClick = {
                        controller.abandon()
                        controller.say("已取消，本机不会领取此配对。", alarm = false)
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("取消配对") }
            }
            if (controller.status.isNotBlank()) {
                if (controller.alarm) TrialAlarm(controller.status)
                else Text(controller.status, style = MaterialTheme.typography.bodyMedium)
            }
            if (!controller.busy) {
                TextButton(
                    onClick = onAdvanced,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) { Text("高级：旧版手动凭据与 Worker（已弃用）") }
            }
        }
    }
    if (controller.replace) {
        TrialSheet(
            title = "替换本机已保存的配对？",
            dismiss = controller::dismissReplace,
            actionLabel = "继续配对",
            action = {
                controller.replace = false
                controller.start()
            },
        ) {
            Text(
                "只在电脑同意并成功领取后替换。若节点或电脑改变，原任务历史可能不可用。已启动的 Worker 会暂停，须自行重新开启。",
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
}

/** Attended enrollment only: backgrounding the screen abandons the transaction. */
class PhonePairActivity : TrialActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            TrialTheme {
                PhonePairHost(
                    onBack = { finish() },
                    onAdvanced = { startActivity(Intent(this, NodeConnectionActivity::class.java)) },
                )
            }
        }
    }
}

/**
 * The state and the work of the pairing.
 *
 * It holds no window of its own: it takes the context of the page and it only reports what happened,
 * so the same pairing can live inside another page and on its own. Every change of the state is made
 * on the main thread.
 */
private class PhonePairController(private val context: Context) {
    private val store = NodeCredentialStore(context)
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var epoch = 0L
    private var current: PhonePairTransport? = null
    private var operation: Future<*>? = null
    private var prior: NodeEnrollment? = null

    var input by mutableStateOf("")
    var saved by mutableStateOf("")
    var busy by mutableStateOf(false)
    var code by mutableStateOf("")
    var status by mutableStateOf("")
    var alarm by mutableStateOf(false)
    var replace by mutableStateOf(false)

    fun type(text: String) { input = text.take(350) }

    fun say(text: String, alarm: Boolean) {
        status = text
        this.alarm = alarm
    }

    /** What is saved on this phone right now, as the page shows it. */
    fun refreshSaved() {
        saved = runCatching { store.readMeta()?.endpoint.orEmpty() }.getOrElse { "无法读取，请查看高级配置" }
    }

    /**
     * Starts the pairing when the address is one and the local network is allowed.
     *
     * Returns true when the caller has to ask for the local network permission first; the caller asks
     * and calls this again, so the address and the saved pairing are read again after the answer.
     */
    fun requestStart(activity: Activity?): Boolean {
        if (busy) return false
        val address = runCatching { PhonePairProtocol.address(input) }.getOrElse { say(message("address"), true); return false }
        if (PhoneLanAccess.missing(context, address)) {
            if (activity == null) {
                say("无法申请局域网权限，请从系统设置里允许后重试。", alarm = true)
                return false
            }
            return true
        }
        prior = runCatching { store.read() }.getOrElse {
            say("原配对无法读取，没有覆盖。可在高级配置中检查。", alarm = true)
            return false
        }
        if (prior != null) replace = true else start()
        return false
    }

    /** The pairing itself: begin, reveal, then poll until the computer agrees or the challenge is over. */
    fun start() {
        if (busy) return
        val address = runCatching { PhonePairProtocol.address(input) }.getOrElse { say(message("address"), true); return }
        val before = prior
        val serial = ++epoch
        busy = true
        code = ""
        say("正在联系电脑…", alarm = false)
        val transport = PhonePairTransport()
        current = transport
        fun active() { if (epoch != serial || Thread.currentThread().isInterrupted) throw InterruptedException() }
        operation = io.submit {
            try {
                transport.open(address)
                active()
                val signer = MemoryStatementSigner()
                val install = try { MemoryInstallationManager.open(context).forPairing() }
                    catch (_: MemoryInstallationException) { throw PairingProblem("installation") }
                demand(signer.keyId() == install.keyId && signer.publicKeyDer()?.let(MemoryBase64Url::encode) == install.publicKey, "installation")
                val label = Build.MODEL.orEmpty().filter { it.isLetterOrDigit() || it in " ._-" }.trim().take(48).ifEmpty { "Android" }
                val claim = PhonePairProtocol.Claim(install, label, PhonePairProtocol.nonce())
                val reply = transport.post("begin", buildJsonObject { put("commitment", claim.commitment) })
                transport.selectOrigin(PhonePairProtocol.str(reply, "origin"))
                val now = System.currentTimeMillis()
                val session = PhonePairProtocol.challenge(claim, reply, transport.origin, transport.pin, now)
                val deadline = SystemClock.elapsedRealtime() + (session.expires - now)
                active()
                val reveal = transport.post("reveal", session.revealBody(signer::sign))
                demand(reveal.keys == setOf("state") && PhonePairProtocol.str(reveal, "state") == "pending")
                main.post { if (serial == epoch) { code = session.code; say("等待电脑确认，请留在本页。", alarm = false) } }
                while (true) {
                    Thread.sleep(2500)
                    active()
                    demand(SystemClock.elapsedRealtime() < deadline && System.currentTimeMillis() < session.expires, "expired")
                    val poll = transport.post("poll", session.pollBody(signer::sign))
                    when (PhonePairProtocol.str(poll, "state")) {
                        "pending" -> demand(poll.keys == setOf("state"))
                        "rejected" -> throw PairingProblem("rejected")
                        "expired" -> throw PairingProblem("expired")
                        "approved" -> {
                            val grant = session.grant(poll)
                            active()
                            main.post {
                                if (serial == epoch) {
                                    try {
                                        demand(SystemClock.elapsedRealtime() < deadline, "expired")
                                        demand(store.read() == before, "changed")
                                        demand(MemoryInstallationStore.open(context).read() == install && signer.keyId() == install.keyId, "installation")
                                        store.write(grant, rePair = true)
                                        NodeConnectionHost.requestPause(context)
                                        saved = grant.endpoint
                                        say("已配对。返回任务页即可使用；断网不需要重新配对。", alarm = false)
                                    } catch (_: Exception) {
                                        say("无法保存本次配对。请重新发起配对，不要卸载应用。", alarm = true)
                                    }
                                    abandon()
                                }
                            }
                            break
                        }
                        else -> throw PairingProblem("invalid_peer")
                    }
                }
            } catch (e: Exception) {
                main.post {
                    if (serial == epoch) {
                        say(message((e as? PairingProblem)?.reason ?: if (NodeTls.trustFailure(e)) "trust" else "network"), alarm = true)
                        abandon()
                    }
                }
            } finally {
                transport.close()
            }
        }
    }

    private fun message(reason: String) = when (reason) {
        "address" -> "请输入 IP、主机名或 IP:端口，只支持 HTTPS，不能包含路径或帐号。"
        "route" -> "证书上的主机名未解析到这台电脑。请启用 Tailscale DNS、填写可访问的全名，或让局域网证书包含该 IP。"
        "installation" -> "安装密钥与本机记录不一致，未配对。请检查高级配置。"
        "expired" -> "配对码已失效，请重新点配对。"
        "rejected" -> "电脑已拒绝，本机没有更改。"
        "rate" -> "配对请求过于频繁，请稍后再试。"
        "unavailable" -> "电脑未提供新版配对服务，或请求已失效。"
        "trust", "hostname", "invalid_peer" -> "未能验证这台电脑。请检查地址、HTTPS 证书，或直接使用电脑的 Tailscale 全名。"
        "refused" -> "电脑未接受此配对请求。请检查控制面的配对状态。"
        else -> "连接未证实，未保存。请检查网络、Windows 配对服务和地址，再重新配对。"
    }

    /** Ends the pairing in flight. The phone never claims a pairing it did not finish. */
    fun abandon() {
        epoch++
        current?.close()
        current = null
        operation?.cancel(true)
        operation = null
        prior = null
        code = ""
        busy = false
        replace = false
    }

    fun dismissReplace() {
        replace = false
        prior = null
    }

    /** The page is not the one in front any more. */
    fun leave() {
        if (busy || replace) {
            abandon()
            say("离开页面后已取消。需要时请重新配对。", alarm = false)
        }
    }

    /** The page left the composition. */
    fun shutdown() {
        abandon()
        io.shutdownNow()
    }
}
