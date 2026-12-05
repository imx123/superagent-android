package superagent.android.node

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.currentStateAsState
import java.lang.ref.WeakReference
import java.net.URI
import java.util.Locale
import superagent.android.local.interactive.LocalTaskActivity
import superagent.android.local.intent.WorkIntentActivity
import superagent.android.memory.candidate.MemoryCandidateActivity
import superagent.android.memory.candidate.MemoryCandidateStatus
import superagent.android.memory.candidate.MemoryQueueState
import superagent.android.nativeschedule.LocalReminderActivity
import superagent.android.nativecapability.NativeToolsActivity
import superagent.android.phone.TrialActivity
import superagent.android.phone.TrialNote
import superagent.android.phone.TrialSection
import superagent.android.phone.TrialSheet
import superagent.android.phone.TrialTheme
import superagent.android.phone.TrialTopBar
import superagent.android.phone.WorkState
import superagent.android.policy.PolicyManagement

/**
 * The screen that provisions the node credential and that starts and stops the node
 * service.
 *
 * The bearer is typed by the user, sealed by [NodeCredentialStore] and never shown
 * again. The screen owns no connection any more: the network lives in
 * [NodeConnectionService], so the node keeps receiving commands while the screen is
 * hidden, the device is locked or another app is in the foreground. The screen only
 * observes the service and hands it the explicit start and stop actions of the user.
 *
 * The screen is a Compose page of this project: the state is a line and a word
 * together, so a reader who cannot tell the lines apart still reads the word. The word
 * never softens the state: a connection that was not confirmed is never written as one.
 *
 * The page itself lives in [NodeConnectionHost], a host that can sit inside another page
 * and that owns the state and the life of the page. This class is only the thin shell
 * that opens that host as a screen of its own.
 */
class NodeConnectionActivity : TrialActivity() {

    internal companion object {
        const val PREFS_NAME = "node_connection_prefs"

        /** A control request that waits for the next `onStart` of the screen. */
        const val KEY_PENDING_ACTION = "pending_action"
        const val ACTION_CONNECT = "connect"
        const val ACTION_PAUSE = "pause"

        private const val FINGERPRINT_LENGTH = 64
        private const val MAX_NODE_ID_LENGTH = 128
        private const val MAX_CREDENTIAL_LENGTH = 4096
        private val HOST_NAME = Regex("^[A-Za-z0-9._~%-]+$")
        private val IPV6_HOST = Regex("^\\[[0-9A-Fa-f:.]+]$")

        /** Accepts an HTTPS origin only, without credentials, path, query or fragment. */
        internal fun validateEndpoint(raw: String): String? {
            if (raw.isEmpty() || raw.any { it.isWhitespace() }) return null
            if (raw.contains('@')) return null
            val uri = try {
                URI(raw)
            } catch (failure: Exception) {
                return null
            }
            if (!uri.isAbsolute) return null
            if (!uri.scheme.equals("https", ignoreCase = true)) return null
            if (uri.rawUserInfo != null || uri.userInfo != null) return null
            if (uri.rawQuery != null || uri.rawFragment != null) return null
            if (uri.rawPath != null && uri.rawPath != "/" && uri.rawPath.isNotEmpty()) return null
            val authority = uri.rawAuthority ?: return null
            val (host, port) = splitAuthority(authority) ?: return null
            if (port != null && (port < 1 || port > 65535)) return null
            return buildString {
                append("https://")
                append(host)
                if (port != null) append(':').append(port)
            }
        }

        /** Splits an authority into its host and its optional port, or rejects it. */
        private fun splitAuthority(authority: String): Pair<String, Int?>? {
            if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                if (close < 0) return null
                val host = authority.substring(0, close + 1)
                if (!host.matches(IPV6_HOST)) return null
                val rest = authority.substring(close + 1)
                if (rest.isEmpty()) return host.lowercase(Locale.US) to null
                if (!rest.startsWith(":")) return null
                val port = rest.substring(1)
                if (port.isEmpty() || port.any { !it.isDigit() }) return null
                return host.lowercase(Locale.US) to (port.toIntOrNull() ?: return null)
            }
            val colon = authority.indexOf(':')
            if (colon < 0) {
                if (!authority.matches(HOST_NAME)) return null
                return authority.lowercase(Locale.US) to null
            }
            val host = authority.substring(0, colon)
            val port = authority.substring(colon + 1)
            if (!host.matches(HOST_NAME)) return null
            if (port.isEmpty() || port.any { !it.isDigit() }) return null
            return host.lowercase(Locale.US) to (port.toIntOrNull() ?: return null)
        }

        /** Accepts an optional SHA-256 fingerprint and normalises it to lower case hex. */
        internal fun validateFingerprint(raw: String): String? {
            if (raw.isEmpty()) return null
            val cleaned = raw.replace(":", "").replace(" ", "").replace("-", "").lowercase(Locale.US)
            if (cleaned.length != FINGERPRINT_LENGTH) return null
            if (cleaned.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
            return cleaned
        }

        /** Accepts a node id without whitespace, so it stays a single header value. */
        internal fun validateNodeId(raw: String): String? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.length > MAX_NODE_ID_LENGTH) return null
            if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
            return trimmed
        }

        /** Accepts a bearer without control characters, so it stays a single value. */
        internal fun validateCredential(raw: String): String? {
            if (raw.isEmpty() || raw.length > MAX_CREDENTIAL_LENGTH) return null
            if (raw.any { it.isISOControl() }) return null
            return raw
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        // The bearer never reaches the autofill service. Compose has no switch for a single
        // field, so the whole window is excluded while the screen is open.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
        setContent {
            TrialTheme {
                NodeConnectionHost(onBack = { finish() })
            }
        }
    }
}

/**
 * The page of the node connection, as a host that can live inside another page.
 *
 * The host owns the state of the page and the life of its subscriptions, and it is told
 * whether it is the page in the foreground:
 *
 * - while it is, it takes the bridge of the debug surface, it catches up with the
 *   credential store, it listens to the state of the service and to the state of the
 *   queue of the memory candidates, and it applies the control request that waited for
 *   it;
 * - while it is not, it keeps what the person typed and it touches nothing: no
 *   subscription, no request, no service action;
 * - when it leaves the composition, it lets go of everything.
 *
 * The host needs no activity of its own: it takes the context, the activity and the
 * lifecycle of the place it is composed in, and it only reports how to go back.
 */
@Composable
internal fun NodeConnectionHost(onBack: () -> Unit, active: Boolean = true) {
    val context = LocalContext.current
    val activity = LocalActivity.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateAsState()
    val store = remember(context) { NodeCredentialStore(context) }
    val preferences = remember(context) {
        context.getSharedPreferences(NodeConnectionActivity.PREFS_NAME, Context.MODE_PRIVATE)
    }
    // The credential is read once while the page is composed, so the form starts with what
    // the store holds and never shows an empty field for a credential that is already there.
    val initial = remember(store) { readCredentialSnapshot(store) }
    val state = remember(store, preferences, initial) {
        NodeConnectionState(context.applicationContext, store, preferences, initial)
    }

    // The permission of the notifications is only needed so the running service is visible
    // in the task manager of the system, so the connection never waits for it.
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        // The connection does not depend on the notification permission.
        state.launchService()
    }
    // The permission of the local network is asked for inside the flow the person triggered.
    val localNetworkPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            state.onConnectClicked()
        } else {
            state.setStatus("本地网络未授权；可在系统设置中重新允许，然后手动重连。")
        }
    }
    SideEffect {
        state.askLocalNetwork = { localNetworkPermission.launch(PhoneLanAccess.PERMISSION) }
        state.askNotifications = { notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS) }
    }

    // The page is in the foreground while it is the destination in front and while the
    // place around it is on the screen.
    val attached = active && lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    DisposableEffect(attached) {
        if (attached) {
            state.enterForeground()
        }
        onDispose {
            if (attached) state.leaveForeground()
        }
    }
    DisposableEffect(state) {
        onDispose {
            state.destroy()
        }
    }

    /** Opens a screen of this app, with or without an activity around it. */
    fun openScreen(target: Class<*>) {
        val intent = Intent(context, target)
        val starter = activity
        if (starter != null) {
            starter.startActivity(intent)
            return
        }
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    NodeConnectionPage(
        statusText = state.statusText,
        serviceRunning = state.serviceRunning,
        endpointText = state.endpointText,
        nodeIdText = state.nodeIdText,
        bearerText = state.bearerText,
        fingerprintText = state.fingerprintText,
        credentialState = state.credentialState,
        credentialWord = state.credentialWord,
        memoryState = state.memoryState,
        memoryWord = state.memoryWord,
        notificationNoteOpen = state.notificationNoteOpen,
        onBack = onBack,
        onEndpoint = { state.endpointText = it },
        onNodeId = { state.nodeIdText = it },
        onBearer = { state.bearerText = it },
        onFingerprint = { state.fingerprintText = it },
        onConnect = { state.onConnectClicked() },
        onStop = { state.onStopClicked() },
        onSave = { state.onSaveClicked() },
        onClear = { state.onClearClicked() },
        onPolicy = { PolicyManagement.openScreen(activity ?: context) },
        onMemory = { openScreen(MemoryCandidateActivity::class.java) },
        onLocalTask = { openScreen(LocalTaskActivity::class.java) },
        onNativeTools = { openScreen(NativeToolsActivity::class.java) },
        onReminder = { openScreen(LocalReminderActivity::class.java) },
        onWorkIntent = { openScreen(WorkIntentActivity::class.java) },
        onNotificationAllowed = { state.onNotificationAllowed() },
    )
}

/**
 * The state of the page of the node connection.
 *
 * The host holds this object as long as the page is composed, so what the person typed
 * survives a switch to another destination and is there again when the page comes back
 * to the front. The object also answers the bridge of the debug surface, which may empty
 * the form when the credential was removed from the outside.
 */
private class NodeConnectionState(
    private val context: Context,
    val store: NodeCredentialStore,
    private val preferences: SharedPreferences,
    initial: CredentialSnapshot,
) : NodeConnectionScreen {

    /** The form of the enrollment. The bearer lives here and nowhere else. */
    var endpointText by mutableStateOf(initial.endpoint)
    var nodeIdText by mutableStateOf(initial.nodeId)
    var bearerText by mutableStateOf("")
    var fingerprintText by mutableStateOf(initial.fingerprint)

    /** The last line the page shows about itself. */
    var statusText by mutableStateOf("状态：服务未运行")

    /** The state of the credential in the encrypted store, as the store reports it. */
    var credentialState by mutableStateOf(initial.state)
    var credentialWord by mutableStateOf(initial.word)

    /** The state of the queue of the memory candidates, as the service publishes it. */
    var memoryState by mutableStateOf(WorkState.Live)
    var memoryWord by mutableStateOf("待发送 0 · 已提交 0 · 需重新确认 0")

    /** True while the service runs, so the page offers the stop and the reconnect. */
    var serviceRunning by mutableStateOf(false)

    /** True while the note about the notification permission is open. */
    var notificationNoteOpen by mutableStateOf(false)

    /** Asks the person for the permission of the local network of this device. */
    var askLocalNetwork: (() -> Unit)? = null

    /** Asks the person for the permission of the notifications of the service. */
    var askNotifications: (() -> Unit)? = null

    /** True while the page listens to the service and to the queue of the candidates. */
    var listening = false
        private set

    /** The subscription on the service state, it lives while the page is in the foreground. */
    private var stateObserver: AutoCloseable? = null

    /** The subscription on the state of the queue of the memory candidates. */
    private var memoryObserver: AutoCloseable? = null

    // ------------------------------------------------------------ lifecycle

    /**
     * The page comes to the foreground.
     *
     * The bridge of the debug surface is taken, the form catches up with the store, the
     * service and the queue of the candidates are watched, and the control request that
     * waited for the page is applied.
     */
    fun enterForeground() {
        listening = true
        NodeConnectionHost.attach(this)
        // The credential may have been cleared from the debug surface while the page was
        // hidden, so the form catches up with the store on every return.
        refreshCredentialState()
        // The service replays its current state right away and delivers every later change
        // on the main thread, so the page shows the truth of a service that survived a lock
        // or a switch to another app.
        stateObserver = NodeConnectionService.observe { state -> renderServiceState(state) }
        // The queue of the memory candidates belongs to the node, so its state is published
        // by the service and the page only shows it.
        memoryObserver = MemoryCandidateStatus.observe { state -> renderMemoryState(state) }
        applyPendingAction()
        NodeConnectionService.resumeFromForeground(context)
    }

    /** The page leaves the foreground: the subscriptions are gone, the service keeps running. */
    fun leaveForeground() {
        listening = false
        releaseObserver()
        releaseMemoryObserver()
        NodeConnectionHost.detach(this)
    }

    /** The page is gone: the bridge of the debug surface forgets it. */
    fun destroy() {
        listening = false
        releaseObserver()
        releaseMemoryObserver()
        NodeConnectionHost.destroy(this)
    }

    /** Drops the subscription on the service state, the service itself keeps running. */
    private fun releaseObserver() {
        val observer = stateObserver ?: return
        stateObserver = null
        try {
            observer.close()
        } catch (failure: Exception) {
            // The subscription is gone either way.
        }
    }

    /** Drops the subscription on the state of the queue. */
    private fun releaseMemoryObserver() {
        val observer = memoryObserver ?: return
        memoryObserver = null
        try {
            observer.close()
        } catch (failure: Exception) {
            // The subscription is gone either way.
        }
    }

    // ------------------------------------------------------------- actions

    /**
     * The explicit start action of the user.
     *
     * The typed credential is validated and sealed first, the saved configuration is
     * compared with the form and only then the service is asked to start. The service
     * reads the credential from the encrypted store on its own, so no secret travels
     * with the intent and the page never holds the bearer in memory.
     */
    fun onConnectClicked() {
        val typed = bearerText.trim()
        if (typed.isNotEmpty() && !persistEnrollment(typed)) return
        when (store.inspect()) {
            NodeCredentialState.Absent -> {
                setStatus("提示：尚未保存节点凭据，请先输入 Bearer 并保存。")
                return
            }
            NodeCredentialState.Unreadable -> {
                setStatus("提示：本机凭据无法解密，请重新输入 Bearer 并保存。")
                return
            }
            NodeCredentialState.Available -> Unit
        }
        val saved = try {
            store.readMeta()
        } catch (unreadable: NodeCredentialUnreadableException) {
            setStatus("提示：本机凭据无法解密，请重新输入 Bearer 并保存。")
            return
        } ?: return
        val shown = displayedTarget()
        if (shown != null && shown != saved) {
            setStatus("提示：连接参数与已保存的凭据不一致，请先更新凭据。")
            return
        }
        if (PhoneLanAccess.missing(context, saved.endpoint)) {
            setStatus("直连局域网的 Windows 主控需要本地网络权限。拒绝后不会改走其他连接。")
            try {
                askLocalNetwork?.invoke()
            } catch (failure: Exception) {
                // The permission stays ungranted, the person can grant it in the settings.
            }
            return
        }
        ensureNotificationPermissionThenStart()
    }

    /**
     * Asks for the notification permission inside the flow the user triggered.
     *
     * The permission is only needed so the running service is visible in the system
     * task manager. A refusal never blocks the connection, the service is started
     * either way and its state stays visible in the task manager of the system.
     */
    private fun ensureNotificationPermissionThenStart() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            launchService()
            return
        }
        notificationNoteOpen = true
    }

    /** The person allowed the notifications of the service: the connection goes on. */
    fun onNotificationAllowed() {
        notificationNoteOpen = false
        requestNotificationPermission()
    }

    /** Asks for the permission of the notifications, the service starts either way. */
    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            launchService()
            return
        }
        try {
            askNotifications?.invoke()
        } catch (failure: Exception) {
            launchService()
        }
    }

    /** Saves the typed credential without starting anything. */
    fun onSaveClicked() {
        val typed = bearerText.trim()
        if (typed.isEmpty()) {
            setStatus("提示：请输入节点 Bearer 后再保存。")
            return
        }
        persistEnrollment(typed)
    }

    /** Stops the service and removes the local credential. */
    fun onClearClicked() {
        haltService()
        store.clear()
        clearUiState()
    }

    /** The explicit stop action of the user, the credential stays untouched. */
    fun onStopClicked() {
        haltService()
        setStatus("状态：已停止连接")
    }

    /** Drops the credential that was cleared from outside the page. Main thread only. */
    override fun applyExternalClear() {
        clearUiState()
    }

    /** Empties the form after the credential was removed. */
    private fun clearUiState() {
        endpointText = ""
        nodeIdText = ""
        bearerText = ""
        fingerprintText = ""
        refreshCredentialState()
        setStatus("状态：已清除本机凭据")
    }

    /** Validates and seals the typed credential, then wipes it from the field. */
    private fun persistEnrollment(credential: String): Boolean {
        val endpoint = NodeConnectionActivity.validateEndpoint(endpointText.trim())
        if (endpoint == null) {
            setStatus("提示：端点必须是 HTTPS 源，例如 https://node.example.ts.net")
            return false
        }
        val nodeId = nodeIdText.trim()
        if (nodeId.isEmpty()) {
            setStatus("提示：请填写节点 ID。")
            return false
        }
        val fingerprint = NodeConnectionActivity.validateFingerprint(fingerprintText.trim())
        if (fingerprint == null) {
            setStatus("提示：证书指纹必须是 64 位十六进制的 SHA-256 值。")
            return false
        }
        val next = NodeEnrollment(endpoint, nodeId, credential, fingerprint)
        val result = try {
            store.write(next)
        } catch (failure: Exception) {
            setStatus("提示：凭据保存失败（${failure.javaClass.simpleName}）。")
            return false
        }
        // An actual trust change never leaves a Worker connected on the old credentials.
        if (result == NodeEnrollmentWriteResult.Changed) haltService()
        bearerText = ""
        refreshCredentialState()
        setStatus(when (result) {
            NodeEnrollmentWriteResult.Unchanged -> "状态：连接设置未更改，主动通知授权已保留"
            NodeEnrollmentWriteResult.Changed -> "状态：凭据已加密保存在本机；如需主动通知，请重新授权来源"
        })
        return true
    }

    // ------------------------------------------------------------ the service

    /**
     * Applies a control request that was made while the page was hidden.
     *
     * A background start is restricted by the platform, so the request waits in the
     * preferences of the page until the page is visible again. The service reads the
     * credential from the encrypted store on its own, so no secret travels with the
     * intent. Main thread only.
     */
    fun applyPendingAction(): Boolean {
        val action = preferences.getString(NodeConnectionActivity.KEY_PENDING_ACTION, null) ?: return false
        preferences.edit().remove(NodeConnectionActivity.KEY_PENDING_ACTION).apply()
        when (action) {
            NodeConnectionActivity.ACTION_CONNECT -> launchService()
            NodeConnectionActivity.ACTION_PAUSE -> {
                haltService()
                setStatus("状态：已停止连接")
            }
            else -> return false
        }
        return true
    }

    /** Starts the service, the credential is read by the service itself. */
    fun launchService() {
        val started = NodeConnectionHost.startService(context)
        NodeConnectionHost.publishPending(started)
        if (started) {
            setStatus("状态：服务已启动，正在连接…")
        } else {
            setStatus("状态：系统未允许启动后台服务，请稍后再试。")
        }
    }

    /** Stops the service, the credential stays untouched. */
    private fun haltService() {
        NodeConnectionHost.publishPending(false)
        NodeConnectionHost.stopService(context)
    }

    // ----------------------------------------------------------------- state

    /** Shows the state the service publishes, the page never invents one. */
    private fun renderServiceState(state: NodeServiceState) {
        if (!listening) return
        if (state.running) NodeConnectionHost.publishPending(false)
        serviceRunning = state.running
        setStatus("状态：" + state.status)
    }

    /**
     * Shows the state of the queue of the memory candidates.
     *
     * The state is the one the service published: a candidate the control plane took is not a
     * candidate that was approved, so the page counts it as submitted and never as approved.
     */
    private fun renderMemoryState(state: MemoryQueueState) {
        if (!listening) return
        memoryWord = "待发送 ${state.pending} · 已提交 ${state.submitted} · 需重新确认 ${state.needsConfirmation}"
        memoryState = when {
            state.needsConfirmation > 0 -> WorkState.Flag
            state.pending > 0 -> WorkState.Waiting
            else -> WorkState.Live
        }
    }

    private fun refreshCredentialState() {
        when (store.inspect()) {
            NodeCredentialState.Absent -> {
                credentialWord = "未保存"
                credentialState = WorkState.Waiting
            }
            NodeCredentialState.Available -> {
                credentialWord = "已加密保存在本机"
                credentialState = WorkState.Live
                val meta = try {
                    store.readMeta()
                } catch (unreadable: NodeCredentialUnreadableException) {
                    null
                }
                if (meta != null) {
                    if (endpointText.isEmpty()) endpointText = meta.endpoint
                    if (nodeIdText.isEmpty()) nodeIdText = meta.nodeId
                    if (fingerprintText.isEmpty()) {
                        meta.tlsFingerprint?.let { fingerprintText = it }
                    }
                }
            }
            NodeCredentialState.Unreadable -> {
                credentialWord = "无法解密，请重新录入"
                credentialState = WorkState.Flag
            }
        }
    }

    private fun displayedTarget(): NodeEnrollmentMeta? {
        val endpoint = endpointText.trim()
        val nodeId = nodeIdText.trim()
        if (endpoint.isEmpty() && nodeId.isEmpty()) return null
        val fingerprint = NodeConnectionActivity.validateFingerprint(fingerprintText.trim())
        return NodeEnrollmentMeta(endpoint, nodeId, fingerprint)
    }

    fun setStatus(text: String) {
        statusText = text
    }
}

/**
 * The page of the node connection, as the bridge of the debug surface sees it.
 *
 * The bridge only needs to know whether the page is in the foreground and how to empty
 * the form when the credential was removed from the outside.
 */
internal interface NodeConnectionScreen {
    /** Empties the form after the credential was removed outside of the page. */
    fun applyExternalClear()
}

/** The credential as the store reports it, with the form that goes with it. */
private data class CredentialSnapshot(
    /** The word of the credential, as the store reports it. */
    val word: String,
    /** The state of the credential, as the store reports it. */
    val state: WorkState,
    /** The endpoint the store holds. */
    val endpoint: String,
    /** The node id the store holds. */
    val nodeId: String,
    /** The fingerprint the store holds. */
    val fingerprint: String,
)

/** Reads the credential of the store, so the form starts with what the store holds. */
private fun readCredentialSnapshot(store: NodeCredentialStore): CredentialSnapshot =
    when (store.inspect()) {
        NodeCredentialState.Absent -> CredentialSnapshot("未保存", WorkState.Waiting, "", "", "")
        NodeCredentialState.Available -> {
            val meta = try {
                store.readMeta()
            } catch (unreadable: NodeCredentialUnreadableException) {
                null
            }
            CredentialSnapshot(
                word = "已加密保存在本机",
                state = WorkState.Live,
                endpoint = meta?.endpoint ?: "",
                nodeId = meta?.nodeId ?: "",
                fingerprint = meta?.tlsFingerprint ?: "",
            )
        }
        NodeCredentialState.Unreadable ->
            CredentialSnapshot("无法解密，请重新录入", WorkState.Flag, "", "", "")
    }

/** The visible state of the screen, as the debug surface sees it. */
internal data class NodeHostState(
    /** True while the screen is in the foreground. */
    val foreground: Boolean,
    /** True while the service is actually running. */
    val serviceRunning: Boolean,
    /** True while a connect request is on its way but the service did not run yet. */
    val connecting: Boolean,
    /** True while a connect request waits for the next `onStart` of the screen. */
    val queued: Boolean,
    /** The last generic status text of the service. */
    val status: String,
)

/** The outcome of a control request. */
internal data class NodeHostAction(
    /** True when the request was handed to the service right away. */
    val applied: Boolean,
    /** True when the request waits for the next `onStart` of the screen. */
    val deferred: Boolean,
    /** True when the local credential was removed. */
    val cleared: Boolean = false,
    /** A sanitized error code, never a secret. */
    val error: String? = null,
)

/**
 * The same process bridge between the debug control surface and the foreground screen.
 *
 * The service owns the connection, the bridge only knows whether the screen is visible
 * and hands the requests of the debug surface to the service, or to the screen when the
 * platform forbids a background start. The screen is only referenced weakly, so the
 * bridge can never keep it alive, and the bridge never starts an activity on its own.
 */
internal object NodeConnectionHost {

    /** Serializes the credential store against a concurrent provisioning and clearing. */
    val storeLock = Any()

    /** How long a start request stays in the "connecting" state before it is given up. */
    private const val PENDING_WINDOW_MS = 60_000L

    private val lock = Any()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var screenRef: WeakReference<NodeConnectionScreen>? = null
    private var foreground = false

    /** True while a start was requested and the service did not report a run yet. */
    @Volatile
    private var pending = false

    /** The moment the pending start was requested. */
    @Volatile
    private var pendingSince = 0L

    /** Called by the screen when it comes to the foreground. */
    fun attach(screen: NodeConnectionScreen) {
        synchronized(lock) {
            screenRef = WeakReference(screen)
            foreground = true
        }
    }

    /** Called by the screen when it leaves the foreground. */
    fun detach(screen: NodeConnectionScreen) {
        synchronized(lock) {
            val current = screenRef?.get()
            if (current == null || current === screen) {
                screenRef = null
                foreground = false
            }
        }
    }

    /** Called by the screen when it is gone. */
    fun destroy(screen: NodeConnectionScreen) {
        synchronized(lock) {
            val current = screenRef?.get()
            if (current == null || current === screen) {
                screenRef = null
                foreground = false
            }
        }
    }

    /** Records that a start was requested and the service did not report a run yet. */
    fun publishPending(value: Boolean) {
        if (value) {
            pendingSince = SystemClock.elapsedRealtime()
            pending = true
        } else {
            pending = false
        }
    }

    /**
     * The state of the service, independent of the visibility of the screen.
     *
     * A hidden screen and a start that was only requested are never a running node. A
     * connect request that waits for the next `onStart` of the screen is a queued
     * request, so it never reads as online either.
     */
    fun currentState(context: Context): NodeHostState {
        val isForeground = synchronized(lock) { foreground }
        val snapshot = NodeConnectionService.snapshot()
        if (snapshot.running) {
            pending = false
        } else if (pending &&
            SystemClock.elapsedRealtime() - pendingSince > PENDING_WINDOW_MS
        ) {
            pending = false
        }
        val queued = preferences(context).getString(NodeConnectionActivity.KEY_PENDING_ACTION, null) ==
            NodeConnectionActivity.ACTION_CONNECT
        return NodeHostState(
            foreground = isForeground,
            serviceRunning = snapshot.running,
            connecting = pending,
            queued = queued,
            status = snapshot.status,
        )
    }

    /**
     * Asks for a connection, the credential stays where it is.
     *
     * A start is only handed to the service while the screen is visible, because the
     * platform forbids a background start of a foreground service. Otherwise the
     * request waits in the preferences of the screen and is applied on its next
     * `onStart`, where the very same start runs. A service that already runs keeps its
     * connection in the meantime.
     */
    fun requestConnect(context: Context): NodeHostAction {
        if (foregroundScreen() == null) {
            pending = true
            preferences(context).edit()
                .putString(NodeConnectionActivity.KEY_PENDING_ACTION, NodeConnectionActivity.ACTION_CONNECT)
                .commit()
            return NodeHostAction(applied = false, deferred = true)
        }
        // The screen is visible, so the start is allowed. The service reads the
        // credential from the encrypted store on its own, so no secret travels with the
        // intent.
        val started = startService(context)
        pending = started
        return NodeHostAction(
            applied = started,
            deferred = false,
            error = if (started) null else "start_refused",
        )
    }

    /** Stops the service, the credential stays where it is. */
    fun requestPause(context: Context): NodeHostAction {
        pending = false
        preferences(context).edit()
            .remove(NodeConnectionActivity.KEY_PENDING_ACTION)
            .commit()
        stopService(context)
        return NodeHostAction(applied = true, deferred = false)
    }

    /** Removes the local credential and stops the service. */
    fun requestClear(context: Context): NodeHostAction {
        pending = false
        stopService(context)
        synchronized(storeLock) {
            NodeCredentialStore(context.applicationContext).clear()
        }
        preferences(context).edit()
            .remove(NodeConnectionActivity.KEY_PENDING_ACTION)
            .commit()
        val screen = foregroundScreen()
        if (screen == null) {
            return NodeHostAction(applied = false, deferred = false, cleared = true)
        }
        mainHandler.post { screen.applyExternalClear() }
        return NodeHostAction(applied = true, deferred = false, cleared = true)
    }

    /** The screen in the foreground, or null. Only a weak reference is kept. */
    private fun foregroundScreen(): NodeConnectionScreen? = synchronized(lock) {
        if (!foreground) return@synchronized null
        screenRef?.get()
    }

    /**
     * Starts the node service.
     *
     * The service reads the credential from the encrypted store on its own, so no
     * secret travels with the intent. The answer is false when the system refuses the
     * start.
     */
    fun startService(context: Context): Boolean {
        return try {
            NodeConnectionService.start(context.applicationContext)
        } catch (failure: Exception) {
            false
        }
    }

    /** Stops the node service, the credential stays in the encrypted store. */
    fun stopService(context: Context) {
        try {
            NodeConnectionService.stop(context.applicationContext)
        } catch (failure: Exception) {
            // The service is gone either way.
        }
    }

    /** The preferences of the screen, the same file the screen itself uses. */
    private fun preferences(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(
            NodeConnectionActivity.PREFS_NAME,
            Context.MODE_PRIVATE,
        )
}

/**
 * The page of the node connection.
 *
 * The status, the credential and the queue of the memory candidates are three different
 * things, so they are three blocks, and each of them carries a line and a word together.
 */
@Composable
private fun NodeConnectionPage(
    statusText: String,
    serviceRunning: Boolean,
    endpointText: String,
    nodeIdText: String,
    bearerText: String,
    fingerprintText: String,
    credentialState: WorkState,
    credentialWord: String,
    memoryState: WorkState,
    memoryWord: String,
    notificationNoteOpen: Boolean,
    onBack: () -> Unit,
    onEndpoint: (String) -> Unit,
    onNodeId: (String) -> Unit,
    onBearer: (String) -> Unit,
    onFingerprint: (String) -> Unit,
    onConnect: () -> Unit,
    onStop: () -> Unit,
    onSave: () -> Unit,
    onClear: () -> Unit,
    onPolicy: () -> Unit,
    onMemory: () -> Unit,
    onLocalTask: () -> Unit,
    onNativeTools: () -> Unit,
    onReminder: () -> Unit,
    onWorkIntent: () -> Unit,
    onNotificationAllowed: () -> Unit,
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { TrialTopBar("旧版手动连接", onBack) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            // The pairing replaced this way of connecting: the page stays for a phone that still
            // carries old credentials and for the worker settings, and it says so.
            TrialSection("新版用配对码连接电脑") {
                TrialNote("这里的手动凭据已弃用：新配对请回「配对 Windows」用六位码完成。保留本页是为了仍用旧凭据的手机，以及下面的 Worker 设置。")
            }
            TrialSection("状态", state = statusStateOf(statusText), word = statusWordOf(statusText)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onConnect,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) {
                        Text(if (serviceRunning) "重新连接" else "连接")
                    }
                    OutlinedButton(
                        onClick = onStop,
                        enabled = serviceRunning,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) {
                        Text("停止连接")
                    }
                }
            }
            TrialSection("凭据", state = credentialState, word = credentialWord) {
                OutlinedTextField(
                    value = endpointText,
                    onValueChange = onEndpoint,
                    label = { Text("https://主机:端口（仅 HTTPS 源，无路径与查询）") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = nodeIdText,
                    onValueChange = onNodeId,
                    label = { Text("节点 ID") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                SecretField(
                    value = bearerText,
                    onValueChange = onBearer,
                    label = "节点 Bearer（只保存在本机加密存储中）",
                )
                OutlinedTextField(
                    value = fingerprintText,
                    onValueChange = onFingerprint,
                    label = { Text("证书 SHA-256 指纹（64 位十六进制，请与 Windows 核对）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                TrialNote("Bearer 只会写入本机加密存储，界面不会回显，也不会写入剪贴板。")
                // One action per row: at a large font a label this long breaks inside a half-width
                // button, and a broken word is worse than a taller page.
                Button(
                    onClick = onSave,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("保存 / 更新凭据")
                }
                OutlinedButton(
                    onClick = onClear,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("清除凭据")
                }
            }
            TrialSection("记忆", state = memoryState, word = memoryWord) { }
            TrialSection("其他屏幕") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(
                        onClick = onPolicy,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text("会话权限")
                    }
                    FilledTonalButton(
                        onClick = onMemory,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text("记忆")
                    }
                    FilledTonalButton(
                        onClick = onLocalTask,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text("本地任务")
                    }
                    FilledTonalButton(
                        onClick = onNativeTools,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text("本机工具")
                    }
                    FilledTonalButton(
                        onClick = onReminder,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text("本机提醒")
                    }
                    FilledTonalButton(
                        onClick = onWorkIntent,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text("提交到控制面")
                    }
                }
            }
        }
    }
    if (notificationNoteOpen) {
        TrialSheet(
            title = "通知权限说明",
            dismiss = {},
            actionLabel = "继续连接",
            action = onNotificationAllowed,
        ) {
            Text(
                "后台连接服务需要通知权限，才能在系统任务管理里显示它是否在运行。" +
                    "拒绝通知不会阻止连接，服务仍会在后台运行并接收指令。",
            )
        }
    }
}

/**
 * The field of the bearer.
 *
 * The mask is the visible form of the secret, the clipboard of the screen is closed so the
 * masked text cannot be copied out, and the state of the field never reaches the bundle of
 * the activity, so the secret is never written down by the platform.
 */
@Composable
private fun SecretField(value: String, onValueChange: (String) -> Unit, label: String) {
    val clipboard = LocalClipboardManager.current
    val closed = remember(clipboard) {
        object : ClipboardManager by clipboard {
            override fun getText(): AnnotatedString? = null
            override fun setText(annotatedString: AnnotatedString) = Unit
            override fun hasText(): Boolean = false
        }
    }
    CompositionLocalProvider(LocalClipboardManager provides closed) {
        OutlinedTextField(
            value = value,
            onValueChange = onValueChange,
            label = { Text(label) },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(
                keyboardType = KeyboardType.Password,
                autoCorrectEnabled = false,
            ),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

/**
 * The line of the status.
 *
 * A hint that asks the person for something is a flag, a service that is on its way is
 * waiting, a service that never ran is stopped, and a state nobody confirmed is
 * unconfirmed.
 */
private fun statusStateOf(text: String): WorkState = when {
    text.startsWith("提示：") -> WorkState.Flag
    text.startsWith("本地网络未授权") -> WorkState.Flag
    text == "状态：服务未运行" -> WorkState.Stopped
    text == "状态：已停止连接" -> WorkState.Stopped
    text == "状态：节点连接已暂停" -> WorkState.Stopped
    text == "状态：已清除本机凭据" -> WorkState.Stopped
    text.startsWith("状态：服务已启动") -> WorkState.Waiting
    text.contains("正在重连") -> WorkState.Waiting
    text.contains("正在重新注册") -> WorkState.Waiting
    text.contains("恢复读取位置") -> WorkState.Waiting
    text == "状态：已连接控制端，等待指令" -> WorkState.Live
    text.startsWith("状态：已注册") -> WorkState.Live
    text.startsWith("状态：已确认心跳指令") -> WorkState.Live
    text.startsWith("状态：凭据已加密保存在本机") -> WorkState.Live
    text.startsWith("状态：系统未允许启动后台服务") -> WorkState.Flag
    text.contains("已停止") -> WorkState.Flag
    else -> WorkState.Unconfirmed
}

/** The word of the status, without the prefix the block already carries. */
private fun statusWordOf(text: String): String = when {
    text.startsWith("状态：") -> text.removePrefix("状态：")
    text.startsWith("提示：") -> text.removePrefix("提示：")
    else -> text
}
