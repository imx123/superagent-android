package superagent.android.node

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.lang.ref.WeakReference
import java.net.URI
import java.util.Locale
import superagent.android.BuildConfig
import superagent.android.memory.candidate.MemoryCandidateActivity
import superagent.android.memory.candidate.MemoryCandidateStatus
import superagent.android.memory.candidate.MemoryQueueState
import superagent.android.local.interactive.LocalTaskActivity
import superagent.android.local.intent.WorkIntentActivity
import superagent.android.nativeschedule.LocalReminderActivity
import superagent.android.nativecapability.NativeToolsActivity

/**
 * The screen that provisions the node credential and that starts and stops the node
 * service.
 *
 * The bearer is typed by the user, sealed by [NodeCredentialStore] and never shown
 * again. The screen owns no connection any more: the network lives in
 * [NodeConnectionService], so the node keeps receiving commands while the screen is
 * hidden, the device is locked or another app is in the foreground. The screen only
 * observes the service and hands it the explicit start and stop actions of the user.
 */
class NodeConnectionActivity : Activity() {

    internal companion object {
        const val PREFS_NAME = "node_connection_prefs"

        /** A control request that waits for the next `onStart` of the screen. */
        const val KEY_PENDING_ACTION = "pending_action"
        const val ACTION_CONNECT = "connect"
        const val ACTION_PAUSE = "pause"

        private const val FINGERPRINT_LENGTH = 64
        private const val MAX_NODE_ID_LENGTH = 128
        private const val MAX_CREDENTIAL_LENGTH = 4096
        private const val REQUEST_NOTIFICATIONS = 41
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

    private lateinit var store: NodeCredentialStore
    private lateinit var preferences: SharedPreferences
    private lateinit var column: LinearLayout

    private lateinit var endpointInput: EditText
    private lateinit var nodeIdInput: EditText
    private lateinit var bearerInput: EditText
    private lateinit var fingerprintInput: EditText
    private lateinit var statusLabel: TextView
    private lateinit var credentialLabel: TextView
    private lateinit var memoryLabel: TextView
    private lateinit var connectButton: Button
    private lateinit var stopButton: Button

    /** The subscription on the service state, it lives while the screen is visible. */
    private var stateObserver: AutoCloseable? = null

    /** The subscription on the state of the queue of the memory candidates. */
    private var memoryObserver: AutoCloseable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        store = NodeCredentialStore(this)
        preferences = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        buildUi()
        refreshCredentialState()
    }

    override fun onStart() {
        super.onStart()
        NodeConnectionHost.attach(this)
        // The credential may have been cleared from the debug surface while the screen
        // was hidden, so the form catches up with the store on every return.
        refreshCredentialState()
        // The service replays its current state right away and delivers every later
        // change on the main thread, so the screen shows the truth of a service that
        // survived a lock or a switch to another app. The screen is only referenced
        // weakly, so the service can never keep it alive.
        val weak = WeakReference(this)
        stateObserver = NodeConnectionService.observe { state ->
            val target = weak.get() ?: return@observe
            target.renderServiceState(state)
        }
        // The queue of the memory candidates belongs to the node, so its state is published by
        // the service and the screen only shows it.
        val memoryWeak = WeakReference(this)
        memoryObserver = MemoryCandidateStatus.observe { state ->
            val target = memoryWeak.get() ?: return@observe
            target.renderMemoryState(state)
        }
        applyPendingAction()
        NodeConnectionService.resumeFromForeground(this)
    }

    override fun onStop() {
        super.onStop()
        releaseObserver()
        releaseMemoryObserver()
        NodeConnectionHost.detach(this)
    }

    override fun onDestroy() {
        super.onDestroy()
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

    // ----------------------------------------------------------------- ui

    private fun buildUi() {
        val padding = dp(20)
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(column)
        }
        setContentView(scroll)

        column.addView(TextView(this).apply {
            text = "节点连接"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(0, 0, 0, dp(8))
        })

        statusLabel = TextView(this).apply {
            text = "状态：服务未运行"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, 0, 0, dp(8))
        }
        column.addView(statusLabel)

        credentialLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(12))
        }
        column.addView(credentialLabel)

        memoryLabel = TextView(this).apply {
            text = "记忆：待发送 0 · 已提交 0 · 需重新确认 0"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(12))
        }
        column.addView(memoryLabel)

        endpointInput = addField("https://主机:端口（仅 HTTPS 源，无路径与查询）")
        endpointInput.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        nodeIdInput = addField("节点 ID")
        bearerInput = addField("节点 Bearer（只保存在本机加密存储中）")
        configureSecretField(bearerInput)
        fingerprintInput = addField("证书 SHA-256 指纹（64 位十六进制，请与 Windows 核对）")

        column.addView(TextView(this).apply {
            text = "Bearer 只会写入本机加密存储，界面不会回显，也不会写入剪贴板。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(12))
        })

        connectButton = Button(this).apply {
            text = "连接"
            setOnClickListener { onConnectClicked() }
        }
        column.addView(connectButton)

        stopButton = Button(this).apply {
            text = "停止连接"
            setOnClickListener { onStopClicked() }
            isEnabled = false
        }
        column.addView(stopButton)

        val secondary = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val saveButton = Button(this).apply {
            text = "保存 / 更新凭据"
            setOnClickListener { onSaveClicked() }
        }
        val clearButton = Button(this).apply {
            text = "清除凭据"
            setOnClickListener { onClearClicked() }
        }
        secondary.addView(saveButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        secondary.addView(clearButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        column.addView(secondary)
        column.addView(Button(this).apply {
            text = "会话权限"
            setOnClickListener { superagent.android.policy.PolicyManagement.openScreen(this@NodeConnectionActivity) }
        })
        column.addView(Button(this).apply {
            text = "记忆"
            setOnClickListener { openMemoryScreen() }
        })
        column.addView(Button(this).apply {
            text = "本地任务"
            setOnClickListener { openLocalTaskScreen() }
        })
        column.addView(Button(this).apply {
            text = "本机工具"
            setOnClickListener { openNativeToolsScreen() }
        })
        column.addView(Button(this).apply {
            text = "本机提醒"
            setOnClickListener { startActivity(Intent(this@NodeConnectionActivity, LocalReminderActivity::class.java)) }
        })
        column.addView(Button(this).apply {
            text = "提交到控制面"
            setOnClickListener { startActivity(Intent(this@NodeConnectionActivity, WorkIntentActivity::class.java)) }
        })
    }

    /**
     * Opens the screen of the native tools of this device.
     *
     * The screen is not exported and it takes nothing from the intent that opens it, so a
     * grant, a selection and a start can only come from the taps of the person who holds the
     * phone.
     */
    private fun openNativeToolsScreen() {
        startActivity(Intent(this, NativeToolsActivity::class.java))
    }

    /**
     * Opens the screen of the local tasks of this device.
     *
     * The screen needs no enrollment and no control plane, so it stays reachable while the node
     * is not connected. It is not exported and it takes nothing from the intent that opens it.
     */
    private fun openLocalTaskScreen() {
        startActivity(Intent(this, LocalTaskActivity::class.java))
    }

    /**
     * Opens the private screen of the memory candidates of this device.
     *
     * The screen is not exported and it takes nothing from the intent that opens it, so it can
     * only be reached from here.
     */
    private fun openMemoryScreen() {
        startActivity(Intent(this, MemoryCandidateActivity::class.java))
    }

    private fun addField(hintText: String): EditText {
        val field = EditText(this).apply {
            hint = hintText
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(0, dp(6), 0, dp(6))
        }
        column.addView(field)
        return field
    }

    /** The bearer never reaches a saved bundle, the autofill service or the clipboard. */
    private fun configureSecretField(field: EditText) {
        field.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        field.transformationMethod = PasswordTransformationMethod.getInstance()
        field.isSaveEnabled = false
        field.setCustomSelectionActionModeCallback(SelectionGuard)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            field.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
    }

    /** Blocks the selection action mode so a masked bearer cannot be copied out. */
    private object SelectionGuard : ActionMode.Callback {
        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean = false
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean = false
        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false
        override fun onDestroyActionMode(mode: ActionMode) = Unit
    }

    // ------------------------------------------------------------- actions

    /**
     * The explicit start action of the user.
     *
     * The typed credential is validated and sealed first, the saved configuration is
     * compared with the form and only then the service is asked to start. The service
     * reads the credential from the encrypted store on its own, so no secret travels
     * with the intent and the screen never holds the bearer in memory.
     */
    private fun onConnectClicked() {
        val typed = bearerInput.text?.toString().orEmpty().trim()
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
        if (PhoneLanAccess.missing(this, saved.endpoint)) {
            setStatus("直连局域网的 Windows 主控需要本地网络权限。拒绝后不会改走其他连接。")
            PhoneLanAccess.request(this)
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
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            launchService()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("通知权限说明")
            .setMessage(
                "后台连接服务需要通知权限，才能在系统任务管理里显示它是否在运行。" +
                    "拒绝通知不会阻止连接，服务仍会在后台运行并接收指令。",
            )
            .setPositiveButton("继续连接") { _, _ -> requestNotificationPermission() }
            .setCancelable(false)
            .show()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            launchService()
            return
        }
        try {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        } catch (failure: Exception) {
            launchService()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == PhoneLanAccess.REQUEST) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) onConnectClicked()
            else setStatus("本地网络未授权；可在系统设置中重新允许，然后手动重连。")
            return
        }
        if (requestCode != REQUEST_NOTIFICATIONS) return
        // The connection does not depend on the notification permission.
        launchService()
    }

    /** Saves the typed credential without starting anything. */
    private fun onSaveClicked() {
        val typed = bearerInput.text?.toString().orEmpty().trim()
        if (typed.isEmpty()) {
            setStatus("提示：请输入节点 Bearer 后再保存。")
            return
        }
        persistEnrollment(typed)
    }

    /** Stops the service and removes the local credential. */
    private fun onClearClicked() {
        haltService()
        store.clear()
        clearUiState()
    }

    /** The explicit stop action of the user, the credential stays untouched. */
    private fun onStopClicked() {
        haltService()
        setStatus("状态：已停止连接")
    }

    /** Drops the credential that was cleared from outside the screen. Main thread only. */
    internal fun applyExternalClear() {
        clearUiState()
    }

    /** Empties the form after the credential was removed. */
    private fun clearUiState() {
        endpointInput.setText("")
        nodeIdInput.setText("")
        bearerInput.setText("")
        fingerprintInput.setText("")
        refreshCredentialState()
        setStatus("状态：已清除本机凭据")
    }

    /** Validates and seals the typed credential, then wipes it from the field. */
    private fun persistEnrollment(credential: String): Boolean {
        val endpoint = validateEndpoint(endpointInput.text?.toString().orEmpty().trim())
        if (endpoint == null) {
            setStatus("提示：端点必须是 HTTPS 源，例如 https://node.example.ts.net")
            return false
        }
        val nodeId = nodeIdInput.text?.toString().orEmpty().trim()
        if (nodeId.isEmpty()) {
            setStatus("提示：请填写节点 ID。")
            return false
        }
        val fingerprint = validateFingerprint(fingerprintInput.text?.toString().orEmpty().trim())
        if (fingerprint == null) {
            setStatus("提示：证书指纹必须是 64 位十六进制的 SHA-256 值。")
            return false
        }
        val next = NodeEnrollment(endpoint, nodeId, credential, fingerprint)
        val prior = runCatching { store.read() }.getOrNull()
        try {
            store.write(next)
            // Save alone must never run a Worker on new credentials or keep an old connection alive.
            if (prior != next && (prior != null || NodeConnectionService.snapshot().running)) haltService()
        } catch (failure: Exception) {
            setStatus("提示：凭据保存失败（${failure.javaClass.simpleName}）。")
            return false
        }
        bearerInput.setText("")
        refreshCredentialState()
        setStatus("状态：凭据已加密保存在本机")
        return true
    }

    // ------------------------------------------------------------ lifecycle

    /**
     * Applies a control request that was made while the screen was hidden.
     *
     * A background start is restricted by the platform, so the request waits in the
     * preferences of the screen until the screen is visible again. The service reads
     * the credential from the encrypted store on its own, so no secret travels with
     * the intent. Main thread only.
     */
    internal fun applyPendingAction(): Boolean {
        val action = preferences.getString(KEY_PENDING_ACTION, null) ?: return false
        preferences.edit().remove(KEY_PENDING_ACTION).apply()
        when (action) {
            ACTION_CONNECT -> launchService()
            ACTION_PAUSE -> {
                haltService()
                setStatus("状态：已停止连接")
            }
            else -> return false
        }
        return true
    }

    /** Starts the service, the credential is read by the service itself. */
    private fun launchService() {
        val started = NodeConnectionHost.startService(this)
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
        NodeConnectionHost.stopService(this)
    }

    // --------------------------------------------------------------- state

    /** Shows the state the service publishes, the screen never invents one. */
    private fun renderServiceState(state: NodeServiceState) {
        if (isFinishing || isDestroyed) return
        if (!this::statusLabel.isInitialized) return
        if (state.running) NodeConnectionHost.publishPending(false)
        connectButton.text = if (state.running) "重新连接" else "连接"
        stopButton.isEnabled = state.running
        setStatus("状态：" + state.status)
    }

    /**
     * Shows the state of the queue of the memory candidates.
     *
     * The state is the one the service published: a candidate the control plane took is not a
     * candidate that was approved, so the screen counts it as submitted and never as approved.
     */
    private fun renderMemoryState(state: MemoryQueueState) {
        if (isFinishing || isDestroyed) return
        if (!this::memoryLabel.isInitialized) return
        memoryLabel.text = "记忆：待发送 ${state.pending} · 已提交 ${state.submitted} · 需重新确认 ${state.needsConfirmation}"
    }

    private fun refreshCredentialState() {
        when (store.inspect()) {
            NodeCredentialState.Absent -> {
                credentialLabel.text = "凭据：未保存"
            }
            NodeCredentialState.Available -> {
                credentialLabel.text = "凭据：已加密保存在本机"
                val meta = try {
                    store.readMeta()
                } catch (unreadable: NodeCredentialUnreadableException) {
                    null
                }
                if (meta != null) {
                    if (endpointInput.text.isNullOrEmpty()) endpointInput.setText(meta.endpoint)
                    if (nodeIdInput.text.isNullOrEmpty()) nodeIdInput.setText(meta.nodeId)
                    if (fingerprintInput.text.isNullOrEmpty()) {
                        meta.tlsFingerprint?.let { fingerprintInput.setText(it) }
                    }
                }
            }
            NodeCredentialState.Unreadable -> {
                credentialLabel.text = "凭据：无法解密，请重新录入"
            }
        }
    }

    private fun displayedTarget(): NodeEnrollmentMeta? {
        val endpoint = endpointInput.text?.toString().orEmpty().trim()
        val nodeId = nodeIdInput.text?.toString().orEmpty().trim()
        if (endpoint.isEmpty() && nodeId.isEmpty()) return null
        val fingerprint = validateFingerprint(fingerprintInput.text?.toString().orEmpty().trim())
        return NodeEnrollmentMeta(endpoint, nodeId, fingerprint)
    }

    private fun setStatus(text: String) {
        if (!this::statusLabel.isInitialized) return
        statusLabel.text = text
    }

    // ------------------------------------------------------------ validate

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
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

    private var activityRef: WeakReference<NodeConnectionActivity>? = null
    private var foreground = false

    /** True while a start was requested and the service did not report a run yet. */
    @Volatile
    private var pending = false

    /** The moment the pending start was requested. */
    @Volatile
    private var pendingSince = 0L

    /** Called by the screen when it comes to the foreground. */
    fun attach(activity: NodeConnectionActivity) {
        synchronized(lock) {
            activityRef = WeakReference(activity)
            foreground = true
        }
    }

    /** Called by the screen when it leaves the foreground. */
    fun detach(activity: NodeConnectionActivity) {
        synchronized(lock) {
            val current = activityRef?.get()
            if (current === null || current === activity) {
                activityRef = null
                foreground = false
            }
        }
    }

    /** Called by the screen when it is gone. */
    fun destroy(activity: NodeConnectionActivity) {
        synchronized(lock) {
            val current = activityRef?.get()
            if (current === null || current === activity) {
                activityRef = null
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
        if (foregroundActivity() == null) {
            pending = true
            preferences(context).edit()
                .putString(NodeConnectionActivity.KEY_PENDING_ACTION, NodeConnectionActivity.ACTION_CONNECT)
                .commit()
            return NodeHostAction(applied = false, deferred = true)
        }
        // The screen is visible, so the start is allowed. The service reads the
        // credential from the encrypted store on its own, so no secret travels with
        // the intent.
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
        val activity = foregroundActivity()
        if (activity == null) {
            return NodeHostAction(applied = false, deferred = false, cleared = true)
        }
        mainHandler.post { activity.applyExternalClear() }
        return NodeHostAction(applied = true, deferred = false, cleared = true)
    }

    /** The screen in the foreground, or null. Only a weak reference is kept. */
    private fun foregroundActivity(): NodeConnectionActivity? = synchronized(lock) {
        if (!foreground) return@synchronized null
        activityRef?.get()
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
