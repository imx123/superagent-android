package superagent.android.local.interactive

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import superagent.android.BuildConfig
import superagent.android.node.NodeConnectionService
import superagent.android.nativecapability.LocalDeviceToolLedgers
import superagent.android.nativecapability.LocalDeviceToolRecord
import superagent.android.nativecapability.LocalDeviceToolStatusText
import superagent.android.nativecapability.LocalDeviceToolSwitch
import superagent.android.nativecapability.NativeToolsActivity
import superagent.android.policy.PolicyManagement
import superagent.android.worker.AndroidWorkerModelRouteValidator

/**
 * The screen of the local tasks of this device.
 *
 * The screen asks the model that is configured on this device directly. It needs no
 * enrollment and no control plane: a control plane that is not connected never disables a
 * run. The screen takes nothing from the intent that opens it, it is not exported and it
 * declares no deep link, so a run and a setting can only come from the taps of the person
 * who holds the phone.
 *
 * The history of the runs and the history of the calls of the local device tool are kept on this
 * device, in the private directory of the app and outside of the backup. A run that was in flight
 * when the process went away is shown as interrupted: it is never shown as completed and it is
 * never resumed, so the next run is the next tap of the person.
 */
class LocalTaskActivity : Activity() {

    private val session by lazy { LocalTaskSessionHolder.session(applicationContext) }
    private val launcher by lazy { LocalTaskSessionHolder.launcher(applicationContext) }
    private val runner by lazy { DeviceLocalTaskRunner(applicationContext) }
    private val gateway by lazy { DeviceModelGateway(applicationContext) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var column: LinearLayout
    private lateinit var networkLabel: TextView
    private lateinit var controlLabel: TextView
    private lateinit var modelLabel: TextView
    private lateinit var phaseLabel: TextView
    private lateinit var historyColumn: LinearLayout
    private lateinit var inputField: EditText
    private lateinit var runButton: Button
    private lateinit var cancelButton: Button

    private lateinit var settingsColumn: LinearLayout
    private lateinit var toolStatus: TextView
    private lateinit var toolHistoryColumn: LinearLayout
    private lateinit var toolToggle: Button
    private lateinit var toolRevoke: Button
    private lateinit var settingsToggle: Button
    private lateinit var providerField: EditText
    private lateinit var modelField: EditText
    private lateinit var baseUrlField: EditText
    private lateinit var fingerprintField: EditText
    private lateinit var apiKeyField: EditText
    private lateinit var saveButton: Button
    private lateinit var settingsStatus: TextView
    private lateinit var currentRouteLabel: TextView

    private var sessionListener: AutoCloseable? = null
    private var controlObserver: AutoCloseable? = null
    private var settingsVisible = false
    private var saving = false
    private var networkObserver: ConnectivityManager.NetworkCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        // The ledger of the local device tool is opened before anything may record into it, so a
        // call of a run that starts later is written to the history of this device.
        LocalDeviceToolLedgers.open(applicationContext)
        buildUi()
        render()
        refreshModelState(fillEditor = true)
    }

    override fun onStart() {
        super.onStart()
        // A reopen observes the run that is already in flight, it never starts a second one.
        val weak = WeakReference(this)
        sessionListener = session.addListener {
            mainHandler.post { weak.get()?.render() }
        }
        controlObserver = NodeConnectionService.observe { state ->
            val target = weak.get() ?: return@observe
            if (target.isFinishing || target.isDestroyed) return@observe
            if (!target::controlLabel.isInitialized) return@observe
            target.controlLabel.text = LocalTaskStatusText.controlPlane(state)
        }
        val network = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = refresh()
            override fun onLost(network: Network) = refresh()
            private fun refresh() {
                mainHandler.post { if (networkObserver === this) refreshNetworkState() }
            }
        }
        runCatching { getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(network) }
            .onSuccess { networkObserver = network }
        render()
        refreshNetworkState()
    }

    override fun onStop() {
        super.onStop()
        releaseSessionListener()
        releaseControlObserver()
        networkObserver?.let { observer ->
            networkObserver = null
            runCatching { getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(observer) }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseSessionListener()
        releaseControlObserver()
        ioScope.cancel()
    }

    private fun releaseSessionListener() {
        val listener = sessionListener ?: return
        sessionListener = null
        runCatching { listener.close() }
    }

    private fun releaseControlObserver() {
        val observer = controlObserver ?: return
        controlObserver = null
        runCatching { observer.close() }
    }

    // ----------------------------------------------------------------- ui

    private fun buildUi() {
        val padding = dp(20)
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(column)
        })

        column.addView(TextView(this).apply {
            text = "本地任务"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(0, 0, 0, dp(8))
        })
        column.addView(TextView(this).apply {
            text = LocalTaskStatusText.RETENTION_NOTE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(12))
        })

        networkLabel = addLabel("手机网络：检查中…")
        controlLabel = addLabel(LocalTaskStatusText.controlPlane(NodeConnectionService.snapshot()))
        modelLabel = addLabel("模型：检查中…")

        inputField = EditText(this).apply {
            hint = "要问的内容"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            isSaveEnabled = false
            minLines = 3
            setPadding(0, dp(6), 0, dp(6))
        }
        column.addView(inputField)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        runButton = Button(this).apply {
            text = "运行"
            setOnClickListener { onRunClicked() }
        }
        cancelButton = Button(this).apply {
            text = "取消"
            setOnClickListener { onCancelClicked() }
        }
        actions.addView(runButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(cancelButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        column.addView(actions)

        phaseLabel = addLabel(LocalTaskStatusText.phase(session.phase()))

        addLabel("本机工具（默认关闭）：只有开启后，本次回合才会带一个只读的本机工具。")
        toolStatus = addLabel("")
        column.addView(TextView(this).apply {
            text = "本机工具调用记录（只含工具名、状态、时间、简短原因和会话；不含日历内容、通知、文件或模型凭据）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, dp(2))
        })
        toolHistoryColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        column.addView(toolHistoryColumn)
        toolToggle = Button(this).apply {
            text = "开启本机工具"
            setOnClickListener { onToggleToolClicked() }
        }
        column.addView(toolToggle)
        toolRevoke = Button(this).apply {
            text = "撤回本机工具"
            setOnClickListener { onRevokeToolClicked() }
        }
        column.addView(toolRevoke)
        column.addView(Button(this).apply {
            text = "本机工具设置（授权与选择）"
            setOnClickListener { startActivity(Intent(this@LocalTaskActivity, NativeToolsActivity::class.java)) }
        })
        renderTool()

        settingsToggle = Button(this).apply {
            text = "模型设置"
            setOnClickListener { onToggleSettings() }
        }
        column.addView(settingsToggle)

        settingsColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        column.addView(settingsColumn)

        currentRouteLabel = TextView(this).apply {
            text = "当前：读取中…"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(8), 0, dp(4))
        }
        settingsColumn.addView(currentRouteLabel)
        settingsColumn.addView(TextView(this).apply {
            text = "模型设置只保存在本机，不会自动发送。已保存的 API Key 不会回显，更新时必须重新输入。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(8), 0, dp(8))
        })
        providerField = addSettingsField("提供方，例如 openai-compatible")
        modelField = addSettingsField("模型名称")
        baseUrlField = addSettingsField("模型端点，https://…")
        fingerprintField = addSettingsField("证书 SHA-256 指纹（可选）")
        apiKeyField = addSettingsField("模型 API Key")
        configureSecretField(apiKeyField)

        saveButton = Button(this).apply {
            text = "保存模型设置"
            setOnClickListener { onSaveSettingsClicked() }
        }
        settingsColumn.addView(saveButton)
        settingsStatus = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, dp(8), 0, 0)
        }
        settingsColumn.addView(settingsStatus)

        column.addView(Button(this).apply {
            text = "会话权限"
            setOnClickListener { PolicyManagement.openScreen(this@LocalTaskActivity) }
        })
        column.addView(TextView(this).apply {
            text = "本机任务历史（保存在本机，条数有限）"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(12), 0, dp(4))
        })
        historyColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(historyColumn)
    }

    private fun addLabel(text: String): TextView {
        val label = TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(6))
        }
        column.addView(label)
        return label
    }

    private fun addSettingsField(hintText: String): EditText {
        val field = EditText(this).apply {
            hint = hintText
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(0, dp(6), 0, dp(6))
        }
        settingsColumn.addView(field)
        return field
    }

    /** Uses the normal password field without storing its contents in a saved bundle. */
    private fun configureSecretField(field: EditText) {
        field.inputType = InputType.TYPE_CLASS_TEXT or
            InputType.TYPE_TEXT_VARIATION_PASSWORD or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        field.transformationMethod = PasswordTransformationMethod.getInstance()
        field.isSaveEnabled = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            field.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        }
    }

    // ------------------------------------------------------------- actions

    /** The explicit run action of the user. Nothing runs without this tap. */
    private fun onRunClicked() {
        val typed = inputField.text?.toString().orEmpty()
        val start = launcher.start(runner, typed)
        val refusal = LocalTaskStatusText.refusal(start)
        render()
        if (refusal != null) phaseLabel.text = refusal
    }

    /** The explicit cancel action of the user. */
    private fun onCancelClicked() {
        launcher.cancel()
        render()
    }

    /** The explicit choice of the user for the tool of the next turn. */
    private fun onToggleToolClicked() {
        if (LocalDeviceToolSwitch.enabled) {
            LocalDeviceToolSwitch.setEnabled(false)
            renderTool()
            return
        }
        val current=runCatching{superagent.android.worker.AndroidWorkerModelStore(this).readMeta()}.getOrNull()
        val calendar=superagent.android.nativecapability.NativeCapabilityStore(this).selectedCalendarId
        if(current==null||calendar<=0||!superagent.android.nativecapability.DeviceCalendarStore(this).hasReadPermission()){
            toolStatus.text="请选择已授权的日历并配置模型，再允许本次读取。";return
        }
        val binding=LocalDeviceToolSwitch.Binding(calendar,current)
        val dialog = AlertDialog.Builder(this)
            .setTitle("允许下一次任务读取日历")
            .setMessage("下一次任务可以读取日历 #$calendar。事件标题和时间将提供给 ${current.provider}/${current.model}，端点 ${current.baseUrl}。")
            .setNegativeButton("取消", null)
            .setPositiveButton("允许本次") { _, _ ->
                LocalDeviceToolSwitch.allow(binding)
                renderTool()
            }
            .create()
        if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }

    /**
     * The explicit revoke of the user.
     *
     * The grant of the session that runs right now is revoked in the policy store of this
     * device and the switch is turned off, so a call that is in flight and every later call is
     * refused.
     */
    private fun onRevokeToolClicked() {
        LocalDeviceToolSwitch.revoke()
        renderTool()
    }

    /**
     * Shows the state of the local device tool and the history of its calls.
     *
     * The history is what the gate really recorded: the name of the tool, the state of the call,
     * the moment, a short reason and the session. It never carries a title of a calendar, a text
     * of a notification, a name of a file, the arguments of the model or a credential, so the
     * screen shows it as it is. Refreshing the state never touches the field the person is typing
     * in and never takes the focus.
     */
    private fun renderTool() {
        if (!this::toolStatus.isInitialized) return
        val records = LocalDeviceToolLedgers.device.snapshot()
        val newest = records.lastOrNull()
        val record = if (newest == null) {
            "还没有调用过本机工具。"
        } else {
            "最近一次：${newest.toolName} · ${LocalDeviceToolStatusText.status(newest.status)}" +
                (if (newest.reason.isEmpty()) "" else " · ${newest.reason}")
        }
        toolStatus.text = "本机工具：${if (LocalDeviceToolSwitch.enabled) "已开启" else "已关闭"} · $record"
        toolToggle.text = if (LocalDeviceToolSwitch.enabled) "关闭本机工具" else "开启本机工具"
        toolToggle.isEnabled = !session.isRunning()
        toolRevoke.isEnabled = LocalDeviceToolSwitch.enabled || LocalDeviceToolSwitch.attached
        renderToolHistory(records)
    }

    /** Shows the calls of the local device tool, the newest first, or says that there are none. */
    private fun renderToolHistory(records: List<LocalDeviceToolRecord>) {
        if (!this::toolHistoryColumn.isInitialized) return
        toolHistoryColumn.removeAllViews()
        if (records.isEmpty()) {
            toolHistoryColumn.addView(TextView(this).apply {
                text = "暂无记录"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            })
            return
        }
        // The newest call is the first one the person reads.
        records.asReversed().take(MAX_TOOL_RECORDS).forEach { record ->
            toolHistoryColumn.addView(TextView(this).apply {
                val reason = if (record.reason.isEmpty()) "" else " · ${record.reason}"
                text = "· ${LocalDeviceToolStatusText.time(record.atMillis)} · ${record.toolName} · " +
                    "${LocalDeviceToolStatusText.status(record.status)}$reason · 会话 ${shortSession(record.sessionId)}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, dp(2), 0, dp(2))
            })
        }
    }

    /** The session of a record in a short form, so a long name never fills the line. */
    private fun shortSession(sessionId: String): String {
        if (sessionId.isEmpty()) return "（未绑定）"
        return if (sessionId.length <= MAX_SESSION_PREVIEW) sessionId else sessionId.take(MAX_SESSION_PREVIEW) + "…"
    }

    private fun onToggleSettings() {
        settingsVisible = !settingsVisible
        settingsColumn.visibility = if (settingsVisible) View.VISIBLE else View.GONE
        settingsToggle.text = if (settingsVisible) "收起模型设置" else "模型设置"
        // The settings carry a secret field, so the release build protects the window from a
        // screenshot while they are open. The debug build never sets the flag.
        if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) {
            if (settingsVisible) {
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
        }
    }

    /**
     * The explicit save action of the user.
     *
     * Saving runs off the main thread and performs no network call. On a validation failure,
     * the password field retains the input so the user can correct the other fields.
     */
    private fun onSaveSettingsClicked() {
        if (saving) return
        val draft = LocalTaskModelDraft(
            provider = providerField.text?.toString().orEmpty(),
            model = modelField.text?.toString().orEmpty(),
            baseUrl = baseUrlField.text?.toString().orEmpty(),
            fingerprint = fingerprintField.text?.toString().orEmpty(),
        )
        val typedKey = apiKeyField.text?.toString().orEmpty()
        saving = true
        saveButton.isEnabled = false
        apiKeyField.isEnabled = false
        settingsStatus.text = "保存中…"
        ioScope.launch {
            val result = LocalTaskModelSettings.save(draft, typedKey, gateway) { baseUrl ->
                AndroidWorkerModelRouteValidator.isControlPlane(this@LocalTaskActivity, baseUrl)
            }
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                saving = false
                saveButton.isEnabled = true
                apiKeyField.isEnabled = true
                if (result is LocalTaskModelSave.Saved) apiKeyField.setText("")
                settingsStatus.text = when (result) {
                    is LocalTaskModelSave.Saved -> result.message
                    is LocalTaskModelSave.Refused -> result.message
                }
                refreshModelState()
            }
        }
    }

    // --------------------------------------------------------------- state

    private fun render() {
        if (isFinishing || isDestroyed) return
        if (!this::phaseLabel.isInitialized) return
        val entries = session.snapshot()
        val running = session.isRunning()
        renderTool()
        runButton.isEnabled = !running
        cancelButton.isEnabled = running
        phaseLabel.text = LocalTaskStatusText.phase(session.phase())
        historyColumn.removeAllViews()
        if (entries.isEmpty()) {
            historyColumn.addView(TextView(this).apply {
                text = "暂无记录"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            })
            return
        }
        // The newest run is the first one the person reads.
        entries.asReversed().forEach { entry -> historyColumn.addView(entryView(entry)) }
    }

    private fun entryView(entry: LocalTaskEntry): TextView = TextView(this).apply {
        val prompt = if (entry.prompt.length > MAX_PROMPT_PREVIEW) {
            entry.prompt.take(MAX_PROMPT_PREVIEW) + "…"
        } else {
            entry.prompt
        }
        val hint = if (entry.needsModelConfiguration) "\n提示：请先在“模型设置”中保存可用的模型。" else ""
        text = "【${LocalTaskStatusText.entryPhase(entry.phase)}】$prompt\n${entry.text}$hint"
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setPadding(0, dp(6), 0, dp(6))
    }

    /** Reads the network of the phone. It asks the system and sends nothing. */
    private fun refreshNetworkState() {
        networkLabel.text = LocalTaskStatusText.deviceNetwork(deviceOnline())
    }

    private fun deviceOnline(): Boolean {
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        return try {
            val network = manager.activeNetwork ?: return false
            val capabilities = manager.getNetworkCapabilities(network) ?: return false
            capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        } catch (failure: Exception) {
            false
        }
    }

    /** Reads the state and the metadata of the model of this device, off the main thread. */
    private fun refreshModelState(fillEditor: Boolean = false) {
        ioScope.launch {
            val state = runCatching { gateway.state() }.getOrNull()
            val meta = runCatching { gateway.meta() }.getOrNull()
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                if (state == null) {
                    modelLabel.text = "模型：无法读取本机设置"
                    currentRouteLabel.text = "当前：无法读取本机设置"
                    return@post
                }
                modelLabel.text = LocalTaskStatusText.model(state, meta)
                currentRouteLabel.text = if (meta == null) {
                    "当前：本机没有可用的模型设置"
                } else {
                    val pin = meta.tlsFingerprint?.let { " · 指纹 $it" }.orEmpty()
                    "当前：${meta.provider} · ${meta.model} · ${meta.baseUrl}$pin"
                }
                if (meta != null && fillEditor) {
                    if (providerField.text.isNullOrEmpty()) providerField.setText(meta.provider)
                    if (modelField.text.isNullOrEmpty()) modelField.setText(meta.model)
                    if (baseUrlField.text.isNullOrEmpty()) baseUrlField.setText(meta.baseUrl)
                    if (fingerprintField.text.isNullOrEmpty()) {
                        meta.tlsFingerprint?.let { fingerprintField.setText(it) }
                    }
                }
            }
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val MAX_PROMPT_PREVIEW = 200

        /** The number of the calls of the local device tool the screen shows. */
        const val MAX_TOOL_RECORDS = 20

        /** The longest session the screen shows in one line. */
        const val MAX_SESSION_PREVIEW = 12
    }
}
