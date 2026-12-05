package superagent.android.local.interactive

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import androidx.activity.compose.setContent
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
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import java.lang.ref.WeakReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import superagent.android.BuildConfig
import superagent.android.nativecapability.AgentWriteConfirmationHost
import superagent.android.nativecapability.LocalDeviceToolLedgers
import superagent.android.nativecapability.LocalDeviceToolRecord
import superagent.android.nativecapability.LocalDeviceToolStatus
import superagent.android.nativecapability.LocalDeviceToolStatusText
import superagent.android.nativecapability.LocalDeviceToolSwitch
import superagent.android.nativecapability.LocalDeviceToolSwitch.Access
import superagent.android.nativecapability.NativeToolsActivity
import superagent.android.node.NodeConnectionService
import superagent.android.node.NodeServiceState
import superagent.android.node.NodeStatusText
import superagent.android.phone.Ledger
import superagent.android.phone.LedgerRow
import superagent.android.phone.TrialActivity
import superagent.android.phone.TrialAlarm
import superagent.android.phone.TrialNote
import superagent.android.phone.TrialSection
import superagent.android.phone.TrialSheet
import superagent.android.phone.TrialTheme
import superagent.android.phone.TrialTopBar
import superagent.android.phone.WorkState
import superagent.android.policy.PolicyManagement
import superagent.android.worker.AndroidWorkerModelRouteMeta
import superagent.android.worker.AndroidWorkerModelRouteValidator
import superagent.android.worker.AndroidWorkerModelState

/** The longest question the history shows in one line. */
private const val MAX_PROMPT_PREVIEW = 200

/** The number of the calls of the local device tool the screen shows. */
private const val MAX_TOOL_RECORDS = 20

/** The longest session the screen shows in one line. */
private const val MAX_SESSION_PREVIEW = 12

/** How the reading of the model settings went. */
private enum class ModelRead { LOADING, READY, FAILED }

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
 *
 * The screen is a Compose page of this project: every state is a line and a word together, and
 * the word never softens the state.
 */
class LocalTaskActivity : TrialActivity() {

    private val session by lazy { LocalTaskSessionHolder.session(applicationContext) }
    private val launcher by lazy { LocalTaskSessionHolder.launcher(applicationContext) }
    private val runner by lazy { DeviceLocalTaskRunner(applicationContext) }
    private val gateway by lazy { DeviceModelGateway(applicationContext) }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The question of the person, as it is typed. */
    private var inputText by mutableStateOf("")

    /** The state of the newest run, as the session reports it. */
    private var phaseText by mutableStateOf("状态：尚未运行")
    private var taskRunning by mutableStateOf(false)
    private var historyEntries by mutableStateOf<List<LocalTaskEntry>>(emptyList())

    /** The network of the phone, as the system reports it. */
    private var networkChecked by mutableStateOf(false)
    private var networkOnline by mutableStateOf(false)

    /** The connection to the control plane, as the node service publishes it. */
    private var controlState by mutableStateOf(NodeConnectionService.snapshot())

    /** The model that is configured on this device, as the gateway reports it. */
    private var modelRead by mutableStateOf(ModelRead.LOADING)
    private var modelState by mutableStateOf<AndroidWorkerModelState?>(null)
    private var modelMeta by mutableStateOf<AndroidWorkerModelRouteMeta?>(null)
    private var modelRouteText by mutableStateOf("当前：读取中…")

    /** The local device tool and the calls it made. */
    private var toolEnabled by mutableStateOf(false)
    private var toolStatusText by mutableStateOf("")
    private var toolRecords by mutableStateOf<List<LocalDeviceToolRecord>>(emptyList())
    private var toolToggleLabel by mutableStateOf("开启本机工具")
    private var toolToggleEnabled by mutableStateOf(true)
    private var toolRevokeEnabled by mutableStateOf(false)

    /** The note that asks the person for the consent of the next turn. */
    private var toolConsent by mutableStateOf<LocalDeviceToolSwitch.Binding?>(null)
    private var toolConsentText by mutableStateOf("")
    private var toolConsentSelection by mutableStateOf<Set<Access>>(emptySet())

    /** The settings of the model, and the secret they carry. */
    private var settingsVisible by mutableStateOf(false)
    private var providerText by mutableStateOf("")
    private var modelText by mutableStateOf("")
    private var baseUrlText by mutableStateOf("")
    private var fingerprintText by mutableStateOf("")
    private var apiKeyText by mutableStateOf("")
    private var saving by mutableStateOf(false)
    private var settingsStatus by mutableStateOf("")

    private var sessionListener: AutoCloseable? = null
    private var controlObserver: AutoCloseable? = null
    private var networkObserver: ConnectivityManager.NetworkCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        // The ledger of the local device tool is opened before anything may record into it, so a
        // call of a run that starts later is written to the history of this device.
        LocalDeviceToolLedgers.open(applicationContext)
        setContent {
            TrialTheme {
                LocalTaskPage(
                    inputText = inputText,
                    phaseText = phaseText,
                    taskRunning = taskRunning,
                    historyEntries = historyEntries,
                    networkChecked = networkChecked,
                    networkOnline = networkOnline,
                    controlState = controlState,
                    modelRead = modelRead,
                    modelState = modelState,
                    modelMeta = modelMeta,
                    modelRouteText = modelRouteText,
                    toolEnabled = toolEnabled,
                    toolStatusText = toolStatusText,
                    toolRecords = toolRecords,
                    toolToggleLabel = toolToggleLabel,
                    toolToggleEnabled = toolToggleEnabled,
                    toolRevokeEnabled = toolRevokeEnabled,
                    toolConsentOpen = toolConsent != null,
                    toolConsentText = toolConsentText,
                    toolConsentAvailable = toolConsent?.available().orEmpty(),
                    toolConsentSelection = toolConsentSelection,
                    onToggleToolConsent = { access ->
                        toolConsentSelection = if (access in toolConsentSelection) toolConsentSelection - access
                        else toolConsentSelection + access
                        // A bounded text replacement must be based on an approved read of that exact file.
                        if (access == Access.FILE_READ && access !in toolConsentSelection) {
                            toolConsentSelection = toolConsentSelection - Access.FILE_WRITE
                        }
                        if (access == Access.FILE_WRITE && access in toolConsentSelection) {
                            toolConsentSelection = toolConsentSelection + Access.FILE_READ
                        }
                    },
                    settingsVisible = settingsVisible,
                    providerText = providerText,
                    modelText = modelText,
                    baseUrlText = baseUrlText,
                    fingerprintText = fingerprintText,
                    apiKeyText = apiKeyText,
                    saving = saving,
                    settingsStatus = settingsStatus,
                    onBack = { finish() },
                    onInput = { inputText = it },
                    onRun = { onRunClicked() },
                    onCancel = { onCancelClicked() },
                    onToggleTool = { onToggleToolClicked() },
                    onRevokeTool = { onRevokeToolClicked() },
                    onNativeTools = { startActivity(Intent(this@LocalTaskActivity, NativeToolsActivity::class.java)) },
                    onToggleSettings = { onToggleSettings() },
                    onProvider = { providerText = it },
                    onModel = { modelText = it },
                    onBaseUrl = { baseUrlText = it },
                    onFingerprint = { fingerprintText = it },
                    onApiKey = { apiKeyText = it },
                    onSaveSettings = { onSaveSettingsClicked() },
                    onPolicy = { PolicyManagement.openScreen(this@LocalTaskActivity) },
                    onToolConsent = {
                        val consent = toolConsent
                        toolConsent = null
                        toolConsentText = ""
                        if (consent != null && toolConsentSelection.isNotEmpty()) {
                            LocalDeviceToolSwitch.allow(consent, toolConsentSelection)
                            renderTool()
                        }
                        toolConsentSelection = emptySet()
                    },
                    onToolConsentDismiss = {
                        toolConsent = null
                        toolConsentText = ""
                        toolConsentSelection = emptySet()
                    },
                )
                AgentWriteConfirmationHost()
            }
        }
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
            target.controlState = state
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
        LocalDeviceToolSwitch.revoke()
        toolConsent = null
        toolConsentSelection = emptySet()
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

    // ------------------------------------------------------------- actions

    /** The explicit run action of the user. Nothing runs without this tap. */
    private fun onRunClicked() {
        val typed = inputText
        val start = launcher.start(runner, typed)
        val refusal = LocalTaskStatusText.refusal(start)
        render()
        if (refusal != null) phaseText = refusal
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
        val current = runCatching { superagent.android.worker.AndroidWorkerModelStore(this).readMeta() }.getOrNull()
        if (current == null) {
            toolStatusText = "请先配置本机模型。"
            return
        }
        val binding = LocalDeviceToolSwitch.Binding.capture(this, current)
        if (binding.available().isEmpty()) {
            toolStatusText = "请先授权日历、选择文件，或完成配对并下载已审核记忆。"
            return
        }
        toolConsentSelection = emptySet()
        toolConsentText = "仅下一次任务可用。模型会收到所选工具读取的内容：${current.provider}/${current.model}，端点 ${current.baseUrl}。实际写入前会再请你确认。"
        toolConsent = binding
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
        val records = LocalDeviceToolLedgers.device.snapshot()
        val newest = records.lastOrNull()
        val record = if (newest == null) {
            "还没有调用过本机工具。"
        } else {
            "最近一次：${newest.toolName} · ${LocalDeviceToolStatusText.status(newest.status)}" +
                (if (newest.reason.isEmpty()) "" else " · ${newest.reason}")
        }
        toolEnabled = LocalDeviceToolSwitch.enabled
        // The section already says whether the tool is on, and the ledger below already says when
        // nothing was called, so this line only carries the newest call.
        toolStatusText = if (newest == null) "" else record
        toolToggleLabel = if (LocalDeviceToolSwitch.enabled) "关闭本机工具" else "开启本机工具"
        toolToggleEnabled = !session.isRunning()
        toolRevokeEnabled = LocalDeviceToolSwitch.enabled || LocalDeviceToolSwitch.attached
        toolRecords = records
    }

    private fun onToggleSettings() {
        settingsVisible = !settingsVisible
        // The settings carry a secret field, so the release build protects the window from a
        // screenshot while they are open. The debug build never sets the flag. Closing the panel
        // no longer takes the protection away: the page also carries the local task history and
        // the tool records, so the window stays protected for as long as the page is up.
        if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        // Compose has no switch for the autofill service that belongs to a single field, so the
        // window is excluded while the panel with the secret is open. The secret is only on the
        // screen while it is open.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            window.decorView.importantForAutofill = if (settingsVisible) {
                View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            } else {
                View.IMPORTANT_FOR_AUTOFILL_AUTO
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
            provider = providerText,
            model = modelText,
            baseUrl = baseUrlText,
            fingerprint = fingerprintText,
        )
        val typedKey = apiKeyText
        LocalDeviceToolSwitch.revoke()
        saving = true
        settingsStatus = "保存中…"
        ioScope.launch {
            val result = LocalTaskModelSettings.save(draft, typedKey, gateway) { baseUrl ->
                AndroidWorkerModelRouteValidator.isControlPlane(this@LocalTaskActivity, baseUrl)
            }
            mainHandler.post {
                if (isFinishing || isDestroyed) return@post
                saving = false
                if (result is LocalTaskModelSave.Saved) apiKeyText = ""
                settingsStatus = when (result) {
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
        val entries = session.snapshot()
        val running = session.isRunning()
        renderTool()
        taskRunning = running
        phaseText = LocalTaskStatusText.phase(session.phase())
        // The newest run is the first one the person reads.
        historyEntries = entries.asReversed()
    }

    /** Reads the network of the phone. It asks the system and sends nothing. */
    private fun refreshNetworkState() {
        networkOnline = deviceOnline()
        networkChecked = true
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
                    modelRead = ModelRead.FAILED
                    modelRouteText = "当前：无法读取本机设置"
                    return@post
                }
                modelRead = ModelRead.READY
                modelState = state
                modelMeta = meta
                modelRouteText = if (meta == null) {
                    "当前：本机没有可用的模型设置"
                } else {
                    val pin = meta.tlsFingerprint?.let { " · 指纹 $it" }.orEmpty()
                    "当前：${meta.provider} · ${meta.model} · ${meta.baseUrl}$pin"
                }
                if (meta != null && fillEditor) {
                    if (providerText.isEmpty()) providerText = meta.provider
                    if (modelText.isEmpty()) modelText = meta.model
                    if (baseUrlText.isEmpty()) baseUrlText = meta.baseUrl
                    if (fingerprintText.isEmpty()) {
                        meta.tlsFingerprint?.let { fingerprintText = it }
                    }
                }
            }
        }
    }
}

/**
 * The page of the local tasks.
 *
 * The network of the phone, the connection to the control plane and the reachability of the
 * model are three different things, so they are three rows, and each of them carries a line and
 * a word together.
 */
@Composable
private fun LocalTaskPage(
    inputText: String,
    phaseText: String,
    taskRunning: Boolean,
    historyEntries: List<LocalTaskEntry>,
    networkChecked: Boolean,
    networkOnline: Boolean,
    controlState: NodeServiceState,
    modelRead: ModelRead,
    modelState: AndroidWorkerModelState?,
    modelMeta: AndroidWorkerModelRouteMeta?,
    modelRouteText: String,
    toolEnabled: Boolean,
    toolStatusText: String,
    toolRecords: List<LocalDeviceToolRecord>,
    toolToggleLabel: String,
    toolToggleEnabled: Boolean,
    toolRevokeEnabled: Boolean,
    toolConsentOpen: Boolean,
    toolConsentText: String,
    toolConsentAvailable: Set<Access>,
    toolConsentSelection: Set<Access>,
    onToggleToolConsent: (Access) -> Unit,
    settingsVisible: Boolean,
    providerText: String,
    modelText: String,
    baseUrlText: String,
    fingerprintText: String,
    apiKeyText: String,
    saving: Boolean,
    settingsStatus: String,
    onBack: () -> Unit,
    onInput: (String) -> Unit,
    onRun: () -> Unit,
    onCancel: () -> Unit,
    onToggleTool: () -> Unit,
    onRevokeTool: () -> Unit,
    onNativeTools: () -> Unit,
    onToggleSettings: () -> Unit,
    onProvider: (String) -> Unit,
    onModel: (String) -> Unit,
    onBaseUrl: (String) -> Unit,
    onFingerprint: (String) -> Unit,
    onApiKey: (String) -> Unit,
    onSaveSettings: () -> Unit,
    onPolicy: () -> Unit,
    onToolConsent: () -> Unit,
    onToolConsentDismiss: () -> Unit,
) {
    val network = networkPresentation(networkChecked, networkOnline)
    val control = controlPresentation(controlState)
    val model = modelPresentation(modelRead, modelState, modelMeta)
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { TrialTopBar("本地任务", onBack) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            TrialNote(LocalTaskStatusText.RETENTION_NOTE)
            Ledger {
                LedgerRow(
                    title = "手机网络",
                    state = network.state,
                    word = network.word,
                    facts = network.facts,
                    rule = false,
                )
                LedgerRow(
                    title = "控制面",
                    state = control.state,
                    word = control.word,
                    facts = control.facts,
                )
                LedgerRow(
                    title = "模型",
                    state = model.state,
                    word = model.word,
                    facts = model.facts,
                )
            }
            TrialSection("任务", state = phaseStateOf(phaseText), word = phaseWordOf(phaseText)) {
                OutlinedTextField(
                    value = inputText,
                    onValueChange = onInput,
                    label = { Text("要问的内容") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = onRun,
                        enabled = !taskRunning,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) {
                        Text("运行")
                    }
                    OutlinedButton(
                        onClick = onCancel,
                        enabled = taskRunning,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) {
                        Text("取消")
                    }
                }
            }
            TrialSection(
                "本机工具",
                state = if (toolEnabled) WorkState.Live else WorkState.Stopped,
                word = if (toolEnabled) "已开启" else "已关闭",
            ) {
                TrialNote("默认关闭。运行前可选择允许的读取能力；实际写入前会另行确认。")
                if (toolStatusText.isNotBlank()) Text(toolStatusText, style = MaterialTheme.typography.bodyMedium)
                TrialNote("本机工具调用记录（只含工具名、状态、时间、简短原因和会话；不含日历内容、通知、文件或模型凭据）")
                if (toolRecords.isEmpty()) {
                    TrialNote("暂无记录")
                } else {
                    Ledger {
                        toolRecords.asReversed().take(MAX_TOOL_RECORDS).forEachIndexed { index, record ->
                            LedgerRow(
                                title = record.toolName,
                                state = toolRecordState(record.status),
                                word = LocalDeviceToolStatusText.status(record.status),
                                facts = listOfNotNull(
                                    LocalDeviceToolStatusText.time(record.atMillis),
                                    if (record.reason.isEmpty()) null else record.reason,
                                    "会话 ${shortSession(record.sessionId)}",
                                ),
                                rule = index > 0,
                            )
                        }
                    }
                }
                // A switch, not the page's main action: running the task stays the one filled button.
                OutlinedButton(
                    onClick = onToggleTool,
                    enabled = toolToggleEnabled,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text(toolToggleLabel)
                }
                OutlinedButton(
                    onClick = onRevokeTool,
                    enabled = toolRevokeEnabled,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("撤回本机工具")
                }
                OutlinedButton(
                    onClick = onNativeTools,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("本机工具设置（授权与选择）")
                }
            }
            FilledTonalButton(
                onClick = onToggleSettings,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text(if (settingsVisible) "收起模型设置" else "模型设置")
            }
            if (settingsVisible) {
                TrialSection("模型设置") {
                    Text(modelRouteText, style = MaterialTheme.typography.bodyMedium)
                    TrialNote("模型设置只保存在本机，不会自动发送。已保存的 API Key 不会回显，更新时必须重新输入。")
                    OutlinedTextField(
                        value = providerText,
                        onValueChange = onProvider,
                        label = { Text("提供方，例如 openai-compatible") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = modelText,
                        onValueChange = onModel,
                        label = { Text("模型名称") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = baseUrlText,
                        onValueChange = onBaseUrl,
                        label = { Text("模型端点，https://…") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = fingerprintText,
                        onValueChange = onFingerprint,
                        label = { Text("证书 SHA-256 指纹（可选）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = apiKeyText,
                        onValueChange = onApiKey,
                        label = { Text("模型 API Key") },
                        singleLine = true,
                        enabled = !saving,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Password,
                            autoCorrectEnabled = false,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Button(
                        onClick = onSaveSettings,
                        enabled = !saving,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text("保存模型设置")
                    }
                    Text(settingsStatus, style = MaterialTheme.typography.bodyMedium)
                }
            }
            FilledTonalButton(
                onClick = onPolicy,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text("会话权限")
            }
            TrialSection("本机任务历史（保存在本机，条数有限）") {
                if (historyEntries.isEmpty()) {
                    TrialNote("暂无记录")
                } else {
                    Ledger {
                        historyEntries.forEachIndexed { index, entry ->
                            LedgerRow(
                                title = promptOf(entry),
                                state = phaseStateOfEntry(entry.phase),
                                word = LocalTaskStatusText.entryPhase(entry.phase),
                                facts = listOfNotNull(entry.text),
                                rule = index > 0,
                            )
                            if (entry.needsModelConfiguration) {
                                TrialAlarm("提示：请先在“模型设置”中保存可用的模型。")
                            }
                        }
                    }
                }
            }
        }
    }
    if (toolConsentOpen) {
        TrialSheet(
            title = "选择下一次任务可用的本机工具",
            dismiss = onToolConsentDismiss,
            actionLabel = if (toolConsentSelection.isEmpty()) null else "允许本次",
            action = onToolConsent,
        ) {
            Text(toolConsentText)
            toolConsentAvailable.forEach { access ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = access in toolConsentSelection, onCheckedChange = { onToggleToolConsent(access) })
                    Text(access.label)
                }
            }
        }
    }
}

/** The prompt of one entry of the history, cut so a long question never fills the line. */
private fun promptOf(entry: LocalTaskEntry): String =
    if (entry.prompt.length > MAX_PROMPT_PREVIEW) {
        entry.prompt.take(MAX_PROMPT_PREVIEW) + "…"
    } else {
        entry.prompt
    }

/** The session of a record in a short form, so a long name never fills the line. */
private fun shortSession(sessionId: String): String {
    if (sessionId.isEmpty()) return "（未绑定）"
    return if (sessionId.length <= MAX_SESSION_PREVIEW) sessionId else sessionId.take(MAX_SESSION_PREVIEW) + "…"
}

/** The line and the word of the network of the phone. */
private fun networkPresentation(
    checked: Boolean,
    online: Boolean,
): PageState {
    if (!checked) return PageState(WorkState.Waiting, "检查中…", emptyList())
    if (online) return PageState(WorkState.Live, "已联网", emptyList())
    return PageState(WorkState.Flag, "未联网", listOf("模型端点可能不可达"))
}

/** The line and the word of the connection to the control plane. */
private fun controlPresentation(state: NodeServiceState): PageState = when {
    !state.running -> PageState(WorkState.Stopped, "未连接", listOf("不影响本地任务"))
    state.status == NodeStatusText.CONNECTED ->
        PageState(WorkState.Live, "已连接", listOf("本地任务仍独立运行"))
    state.status == NodeStatusText.RECONNECTING ->
        PageState(WorkState.Waiting, "暂时不可达，正在重连", emptyList())
    else -> PageState(WorkState.Unconfirmed, "连接尚未确认", emptyList())
}

/** The line and the word of the model that is configured on this device. */
private fun modelPresentation(
    read: ModelRead,
    state: AndroidWorkerModelState?,
    meta: AndroidWorkerModelRouteMeta?,
): PageState = when {
    read == ModelRead.LOADING -> PageState(WorkState.Waiting, "检查中…", emptyList())
    read == ModelRead.FAILED -> PageState(WorkState.Flag, "无法读取本机设置", emptyList())
    state == null -> PageState(WorkState.Unconfirmed, "待核对", emptyList())
    state is AndroidWorkerModelState.Absent ->
        PageState(WorkState.Flag, "尚未配置", listOf("请先在“模型设置”中保存"))
    state is AndroidWorkerModelState.Unreadable ->
        PageState(WorkState.Flag, "本机保存的设置无法解密", listOf("请重新填写并保存"))
    else -> if (meta == null) {
        PageState(WorkState.Live, "已配置", emptyList())
    } else {
        PageState(WorkState.Live, "已配置", listOf("是否可达以运行结果为准"))
    }
}

/** The line of the state of the newest run. */
private fun phaseStateOf(text: String): WorkState = when (text) {
    "状态：运行中…" -> WorkState.Live
    "状态：已完成" -> WorkState.Live
    "状态：失败" -> WorkState.Flag
    "状态：已取消" -> WorkState.Stopped
    "状态：上次运行被中断" -> WorkState.Unconfirmed
    "状态：尚未运行" -> WorkState.Stopped
    else -> WorkState.Flag
}

/** The word of the state of the newest run, without the prefix the block already carries. */
private fun phaseWordOf(text: String): String =
    if (text.startsWith("状态：")) text.removePrefix("状态：") else text

/** The line of one entry of the history of the runs. */
private fun phaseStateOfEntry(phase: LocalTaskPhase): WorkState = when (phase) {
    LocalTaskPhase.IDLE -> WorkState.Stopped
    LocalTaskPhase.RUNNING -> WorkState.Live
    LocalTaskPhase.SUCCEEDED -> WorkState.Live
    LocalTaskPhase.FAILED -> WorkState.Flag
    LocalTaskPhase.CANCELLED -> WorkState.Stopped
    LocalTaskPhase.INTERRUPTED -> WorkState.Unconfirmed
}

/** The line of one call of the local device tool. */
private fun toolRecordState(status: String): WorkState = when (status) {
    LocalDeviceToolStatus.OK -> WorkState.Live
    LocalDeviceToolStatus.REFUSED -> WorkState.Flag
    LocalDeviceToolStatus.FAILED -> WorkState.Flag
    else -> WorkState.Unconfirmed
}

/** A state of the page: the line, the word and the facts beside it. */
private data class PageState(
    val state: WorkState,
    val word: String,
    val facts: List<String>,
)
