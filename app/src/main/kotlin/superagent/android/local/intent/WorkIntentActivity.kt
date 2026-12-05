package superagent.android.local.intent

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.lang.ref.WeakReference
import superagent.android.memory.candidate.MemoryInstallation
import superagent.android.memory.candidate.MemoryInstallationException
import superagent.android.memory.candidate.MemoryInstallationManager
import superagent.android.memory.candidate.MemoryInstallationStore
import superagent.android.memory.candidate.MemoryStatementKeyException
import superagent.android.memory.candidate.MemoryStatementSigner
import superagent.android.node.NodeConnectionHost
import superagent.android.node.NodeConnectionService
import superagent.android.node.NodeCredentialStore
import superagent.android.node.NodeEnrollmentMeta
import superagent.android.node.NodeProcess
import superagent.android.phone.Ledger
import superagent.android.phone.LedgerRow
import superagent.android.phone.TrialActivity
import superagent.android.phone.TrialAlarm
import superagent.android.phone.TrialNote
import superagent.android.phone.TrialSection
import superagent.android.phone.TrialTheme
import superagent.android.phone.TrialTopBar
import superagent.android.phone.WorkState

/**
 * The private screen of the intents this device hands to the control plane.
 *
 * The screen belongs to the person of the device and to nobody else:
 *
 * - it is not exported and it declares no intent filter, so no other app can open it;
 * - **it reads nothing from the intent that opens it**, so no generic intent of the system, no
 *   model, no node dispatch and no ADB command can create an intent of the person: the words are
 *   signed only after the person has typed them, has chosen to hand them to the control plane and
 *   has pressed the button of the confirmation page;
 * - the key that signs the intents lives in the key store of the platform and never leaves it: the
 *   private key is not written down, it is not in an intent, it is not in a log line and it is
 *   not reachable from the runtime of the worker, from a tool or from a shell;
 * - the screen holds no credential of the node: it reads the name of the node and the origin of
 *   the deployment, and the door of the intents is opened by the node service with the credential
 *   of the node.
 *
 * **This screen is not the way a daily task is run.** A task of this device still goes through the
 * local task screen and the local worker, exactly as before; this screen only hands the person's
 * own words to the control plane, and the control plane decides what becomes of them. Nothing here
 * makes a Ticket, an Assignment or a dispatch of its own.
 *
 * The release build protects the window from a screenshot and from the preview in the recents of
 * the system, the same way the other private screens do. The base class of the trial pages takes
 * that flag on itself, so the debug build does not and the screen can be looked at and captured
 * while it is developed.
 *
 * **Integration:** the screen is a standalone activity of its own. It is not declared in the
 * manifest and nothing opens it yet: the manifest entry (`android:exported="false"`, no intent
 * filter) and the navigation to it are added by the integration step, so this file never touches
 * the manifest, the node connection screen or the local task screen.
 */
class WorkIntentActivity : TrialActivity() {

    /** The signer of the intents of this device. */
    private lateinit var signer: MemoryStatementSigner

    /** The installation of this app and the key that signs its intents. */
    private lateinit var installations: MemoryInstallationManager

    /** The place where the installation of this app is kept. */
    private lateinit var installationStore: MemoryInstallationStore

    /** The node of this device, as it is shown. */
    private var nodeText by mutableStateOf("")
    private var nodeState by mutableStateOf(WorkState.Unconfirmed)
    private var nodeWord by mutableStateOf("")

    /** The state of the queue, as it is shown. */
    private var queueText by mutableStateOf("")
    private var queueState by mutableStateOf(WorkState.Unconfirmed)
    private var queueWord by mutableStateOf("")

    /** The line that tells what happened. */
    private var statusText by mutableStateOf("")

    /** The words of the person. */
    private var words by mutableStateOf("")

    /** The choice to hand the words to the control plane; it is never chosen in advance. */
    private var submitChoice by mutableStateOf(false)

    /** The intents that wait on this device. */
    private var pendingEntries by mutableStateOf(emptyList<WorkIntentEntry>())
    private var pendingReadable by mutableStateOf(false)

    /** What the control plane said about the intents it holds. */
    private var settledRecords by mutableStateOf(emptyList<WorkIntentRecord>())
    private var settledReadable by mutableStateOf(false)

    /** The registration material of this installation. */
    private var registrationText by mutableStateOf("")
    private var registrationState by mutableStateOf(WorkState.Unconfirmed)
    private var registrationWord by mutableStateOf("")

    /** True while the confirmation page is shown. */
    private var confirming by mutableStateOf(false)

    /** The title and the body of the confirmation page. */
    private var confirmTitle by mutableStateOf("")
    private var confirmBody by mutableStateOf("")

    /** What the button of the confirmation page does. */
    private var confirmAction: (() -> Unit)? = null

    /** The subscription on the state of the queue. */
    private var stateObserver: AutoCloseable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        signer = MemoryStatementSigner()
        installationStore = MemoryInstallationStore.open(this)
        installations = MemoryInstallationManager(installationStore, signer)
        // The back gesture and the back button of the bar walk the very same steps the old
        // screen walked: the confirmation page returns to the first page and the first page
        // leaves the screen.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                previousStep()
            }
        })
        setContent {
            TrialTheme {
                if (confirming) {
                    ConfirmationPage(
                        title = confirmTitle,
                        body = confirmBody,
                        onBack = ::previousStep,
                        onConfirm = {
                            val action = confirmAction
                            confirming = false
                            action?.invoke()
                            showMainPage()
                        },
                    )
                } else {
                    WorkIntentPage(
                        node = NodeView(nodeText, nodeState, nodeWord),
                        queue = QueueView(queueText, queueState, queueWord),
                        status = statusText,
                        words = words,
                        submitChoice = submitChoice,
                        pending = pendingEntries,
                        pendingReadable = pendingReadable,
                        settled = settledRecords,
                        settledReadable = settledReadable,
                        registration = RegistrationView(registrationText, registrationState, registrationWord),
                        onBack = ::previousStep,
                        actions = WorkIntentActions(
                            setWords = { words = it },
                            setSubmitChoice = { submitChoice = it },
                            preview = ::onPreviewClicked,
                            refresh = ::onRefreshClicked,
                            generate = ::onGenerateClicked,
                            startNode = ::onStartNodeClicked,
                        ),
                    )
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        // The service publishes the state of the queue, so the screen shows the truth of a queue
        // that a background service is working on. The screen is only referenced weakly, so the
        // publisher can never keep it alive.
        val weak = WeakReference(this)
        stateObserver = WorkIntentStatus.observe { state ->
            val target = weak.get() ?: return@observe
            target.renderState(state)
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onStop() {
        super.onStop()
        releaseObserver()
    }

    /** Drops the subscription on the state of the queue. */
    private fun releaseObserver() {
        val observer = stateObserver ?: return
        stateObserver = null
        try {
            observer.close()
        } catch (failure: Exception) {
            // The subscription is gone either way.
        }
    }

    /**
     * The step back of this screen.
     *
     * The confirmation page is a step of this screen, so the back button returns to the first
     * page instead of leaving the screen; the first page leaves the screen.
     */
    private fun previousStep() {
        if (confirming) {
            // The confirmation page is a step of this screen, so the back button returns to the
            // first page instead of leaving the screen.
            confirming = false
            showMainPage()
            return
        }
        finish()
    }

    // ------------------------------------------------------------------ pages

    /**
     * Shows the confirmation page.
     *
     * The page shows the trimmed words and the UUID of the intent, and it is the only place where
     * an intent is signed: the button that confirms it is pressed by the person, and nothing else
     * can press it for them.
     */
    private fun showConfirmation(title: String, body: String, onConfirm: () -> Unit) {
        confirming = true
        confirmTitle = title
        confirmBody = body
        confirmAction = onConfirm
    }

    /** Returns to the first page. */
    private fun showMainPage() {
        confirming = false
        refresh()
    }

    // ---------------------------------------------------------------- actions

    /** Prepares the intent of the person and shows the confirmation page. */
    private fun onPreviewClicked() {
        val meta = nodeMeta()
        if (meta == null) {
            setStatus("提示：本机还没有配置节点连接，请先在「节点连接」里配置。")
            return
        }
        if (!submitChoice) {
            setStatus("提示：请先明确勾选「我确认把这段话提交到控制面」。")
            return
        }
        val text = WorkIntentComposer.trimText(words)
        if (!WorkIntentComposer.isAcceptableText(text)) {
            setStatus("提示：请写一段不超过 ${WorkIntentComposer.MAX_TEXT} 字的话。")
            return
        }
        val draft = WorkIntentDraft(intentId = WorkIntentComposer.newIntentId(), text = text)
        val body = buildString {
            append("将要提交到控制面的话：\n\n")
            append(draft.text)
            append("\n\n节点：").append(meta.nodeId)
            append("\n意图 UUID：").append(draft.intentId)
            append("\n\n按下「确定」之后，本机密钥会为这段话、这个 UUID 和确认时刻签名，意图会先保存在本机，" +
                "再由节点连接发给控制面。控制面收到之后由它自己的 Router 决定怎么处理；" +
                "提交不等于已经建了作业，也不等于已经完成。")
        }
        showConfirmation("确认提交到控制面", body) { confirmIntent(meta, draft) }
    }

    /** Signs the intent of the person and puts it in the queue. */
    private fun confirmIntent(meta: NodeEnrollmentMeta, draft: WorkIntentDraft) {
        try {
            val installation = installations.current()
            if (signer.keyId() != installation.keyId) {
                setStatus("提示：本机密钥与登记资料不一致，请先在「记忆」页面换密钥并把新的资料交给操作员登记。")
                return
            }
            val entry = WorkIntentComposer.intent(
                nodeId = meta.nodeId,
                installation = installation,
                draft = draft,
                key = signer,
                createdAt = NodeProcess.now(),
            )
            val queue = queueOf(meta)
            if (queue == null) {
                setStatus("提示：本机队列打不开，这条意图没有保存。")
                return
            }
            queue.enqueue(entry)
            // The intent is on the disk before the person is told that it is saved.
            WorkIntentPump.wake()
            words = ""
            submitChoice = false
            refresh()
            setStatus("已保存这条意图（UUID ${entry.intentId}），节点连接会把它发给控制面。")
        } catch (failure: MemoryStatementKeyException) {
            setStatus("提示：本机密钥不可用（${failure.message}）。")
        } catch (failure: MemoryInstallationException) {
            setStatus("提示：安装资料不可用（${failure.message}）。")
        } catch (failure: WorkIntentStoreException) {
            setStatus("提示：本机队列写入失败（${failure.message}）。")
        }
    }

    /** Asks the running node to read the state of the control plane again. */
    private fun onRefreshClicked() {
        if (!WorkIntentPump.hasUploader()) {
            setStatus("提示：节点连接没有在运行，现在读不到控制面的状态；本机记录保持上一次控制面说的状态。")
            return
        }
        WorkIntentPump.refresh()
        setStatus("已请求重新读取控制面状态（只读，不会再提交任何意图）。")
    }

    /** Generates the registration material of this installation and copies it. */
    private fun onGenerateClicked() {
        val installation = try {
            installations.current()
        } catch (failure: Exception) {
            setStatus("提示：登记资料生成失败（${failure.javaClass.simpleName}）。")
            return
        }
        renderRegistration()
        copyRegistration(installation)
    }

    /** Starts the node connection, so the intents of the queue are sent. */
    private fun onStartNodeClicked() {
        val started = NodeConnectionHost.startService(this)
        setStatus(if (started) "已请求启动节点连接。" else "系统没有允许启动节点连接，请稍后再试。")
        refresh()
    }

    // ------------------------------------------------------------------ state

    /** The node of this device, or null when there is none. */
    private fun nodeMeta(): NodeEnrollmentMeta? = try {
        NodeCredentialStore(this).readMeta()
    } catch (failure: Exception) {
        null
    }

    /** The queue of the intents of this node. */
    private fun queueOf(meta: NodeEnrollmentMeta): WorkIntentQueue? = try {
        WorkIntentQueue.open(this, workIntentControlOriginOf(meta.endpoint), meta.nodeId)
    } catch (failure: Exception) {
        null
    }

    /** Shows the state of the queue. */
    private fun renderState(state: WorkIntentQueueState) {
        queueText = buildString {
            append("队列：本机待发 ").append(state.pending)
            append(" · 控制面已接单 ").append(state.accepted)
            append(" · 需重新确认 ").append(state.needsConfirmation)
            if (state.lastDispatch.isNotEmpty()) {
                append("\n最近一条已接单：").append(WorkIntentReason.describeDispatch(state.lastDispatch))
                if (state.lastQueue.isNotEmpty()) append("（控制面记录：").append(state.lastQueue).append("）")
                if (state.lastTicketId.isNotEmpty()) append("\n控制面自己的规则为它建的 Ticket：").append(state.lastTicketId)
            }
            if (state.lastCode.isNotEmpty()) {
                append("\n最近一次拒绝：").append(WorkIntentReason.describe(state.lastCode))
            }
        }
        queueState = when {
            state.needsConfirmation > 0 -> WorkState.Flag
            state.pending > 0 -> WorkState.Waiting
            state.accepted > 0 -> WorkState.Live
            else -> WorkState.Unconfirmed
        }
        queueWord = when {
            state.needsConfirmation > 0 -> "需重新确认 ${state.needsConfirmation}"
            state.pending > 0 -> "本机待发 ${state.pending}"
            state.accepted > 0 -> "控制面已接单 ${state.accepted}"
            else -> "队列为空"
        }
    }

    /** Shows the node of this device and whether it is running. */
    private fun renderNode() {
        val meta = nodeMeta()
        val running = NodeConnectionService.snapshot().running
        nodeText = if (meta == null) {
            "节点：本机还没有配置节点连接。"
        } else {
            "节点：${meta.nodeId}（${if (running) "连接运行中" else "连接未运行"}）"
        }
        nodeState = when {
            meta == null -> WorkState.Flag
            running -> WorkState.Live
            else -> WorkState.Waiting
        }
        nodeWord = when {
            meta == null -> "没有节点连接"
            running -> "连接运行中"
            else -> "连接未运行"
        }
    }

    /** Shows the intents that wait on this device and what the control plane said. */
    private fun renderQueues() {
        val meta = nodeMeta()
        val queue = if (meta == null) null else queueOf(meta)
        if (queue == null) {
            pendingReadable = false
            settledReadable = false
            pendingEntries = emptyList()
            settledRecords = emptyList()
            return
        }
        pendingReadable = true
        settledReadable = true
        val waiting = try {
            queue.pending()
        } catch (failure: Exception) {
            emptyList()
        }
        pendingEntries = waiting
        val records = try {
            queue.settled()
        } catch (failure: Exception) {
            emptyList()
        }
        settledRecords = records
    }

    /**
     * Shows the registration material of this installation and what is really known about it.
     *
     * The screen never claims that the control plane registered the key: whether it did is the
     * control plane's own fact, and the only thing this device may say about it is what the
     * control plane last answered.
     */
    private fun renderRegistration() {
        val installation = installationStore.read()
        val meta = nodeMeta()
        if (installation == null) {
            registrationText = "本机还没有确认密钥。按「生成 / 复制登记资料」会生成这个安装的公钥资料，" +
                "交给操作员在控制端登记之后，本机才能提交。登记之前提交的意图会留在本机等待，" +
                "控制端登记之后会自动重试。"
            registrationState = WorkState.Flag
            registrationWord = "本机还没有确认密钥"
            return
        }
        val matches = try {
            signer.keyId() == installation.keyId
        } catch (failure: Exception) {
            false
        }
        registrationText = buildString {
            append("安装 ID：").append(installation.installationId).append("\n")
            append("密钥 ID：").append(installation.keyId).append("\n")
            append("公钥（SPKI DER，Base64URL 无填充）：\n").append(installation.publicKey).append("\n\n")
            append(if (matches) "本机密钥与这份登记资料一致。" else "提示：本机密钥与这份登记资料不一致，请重新生成。")
            append("\n控制端是否已经登记这把密钥，本机无法自己确认：只有控制端回答了才知道。")
            val lastCode = WorkIntentStatus.snapshot().lastCode
            if (lastCode == "key_unknown") {
                append("\n控制端上次回答：").append(WorkIntentReason.describe(lastCode))
            }
            if (meta != null) {
                append("\n\n登记路由（已认证的控制台，nodeId 单独给出）：\n")
                append("POST ").append(meta.endpoint).append("/v1/console/nodes/").append(meta.nodeId)
                append("/memory/keys\n")
                append("请求体：\n").append(installation.registrationBody()).append("\n")
            }
            append("\n这里只有公开资料：没有节点 Bearer，也没有私钥。")
        }
        registrationState = if (matches) WorkState.Live else WorkState.Flag
        registrationWord = if (matches) "本机密钥与登记资料一致" else "本机密钥与登记资料不一致"
    }

    /** Copies the registration material to the clipboard. */
    private fun copyRegistration(installation: MemoryInstallation) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        if (clipboard == null) {
            setStatus("提示：这个设备没有剪贴板，请手动选中上面的请求体。")
            return
        }
        clipboard.setPrimaryClip(
            ClipData.newPlainText("superagent.memory.registration", installation.registrationBody()),
        )
        setStatus("登记请求体已复制，交给操作员在控制端登记。")
    }

    /** Refreshes everything the screen shows. */
    private fun refresh() {
        renderNode()
        renderState(WorkIntentStatus.snapshot())
        renderQueues()
        renderRegistration()
    }

    /** Sets the line that tells what happened. */
    private fun setStatus(text: String) {
        statusText = text
    }
}

/** The node of this device, as it is shown. */
private data class NodeView(val text: String, val state: WorkState, val word: String)

/** The state of the queue, as it is shown. */
private data class QueueView(val text: String, val state: WorkState, val word: String)

/** The registration material of this installation, as it is shown. */
private data class RegistrationView(val text: String, val state: WorkState, val word: String)

/** What a tap on this page does. */
private class WorkIntentActions(
    val setWords: (String) -> Unit,
    val setSubmitChoice: (Boolean) -> Unit,
    val preview: () -> Unit,
    val refresh: () -> Unit,
    val generate: () -> Unit,
    val startNode: () -> Unit,
)

/** The first page of the screen: the words, the choice, the state and the registration material. */
@Composable
private fun WorkIntentPage(
    node: NodeView,
    queue: QueueView,
    status: String,
    words: String,
    submitChoice: Boolean,
    pending: List<WorkIntentEntry>,
    pendingReadable: Boolean,
    settled: List<WorkIntentRecord>,
    settledReadable: Boolean,
    registration: RegistrationView,
    onBack: () -> Unit,
    actions: WorkIntentActions,
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { TrialTopBar("提交到控制面", onBack) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            TrialNote(
                "这里只能由你本人操作：写下你自己的话，明确选择提交到控制面，在确认页看过之后才会由本机密钥签名。" +
                    "这段话会原样交给控制面的 Router，由控制面决定怎么处理；这里不会预先建 Ticket 或 Assignment，" +
                    "也不会把模型的话拼进来。日常任务仍然走本机原来的方式。",
            )
            TrialSection(title = "节点", state = node.state, word = node.word) {
                TrialNote(node.text)
            }
            TrialSection(title = "队列", state = queue.state, word = queue.word) {
                TrialNote(queue.text)
            }
            if (status.isNotBlank()) {
                Text(status, style = MaterialTheme.typography.bodyMedium)
            }
            TrialSection(title = "你的话") {
                OutlinedTextField(
                    value = words,
                    onValueChange = actions.setWords,
                    label = { Text("写下你要交给控制面的话") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(checked = submitChoice, onCheckedChange = actions.setSubmitChoice)
                    Text("我确认把这段话提交到控制面")
                }
                Button(onClick = actions.preview, modifier = Modifier.fillMaxWidth()) {
                    Text("预览并确认")
                }
            }
            TrialSection(title = "本机待发") {
                if (!pendingReadable) {
                    TrialAlarm("本机队列现在打不开。")
                } else if (pending.isEmpty()) {
                    TrialNote("没有待发的意图。")
                } else {
                    Ledger {
                        pending.forEach { entry ->
                            SelectionContainer {
                                LedgerRow(
                                    title = "${entry.createdAt} · UUID ${entry.intentId}",
                                    state = WorkState.Waiting,
                                    word = "本机待发",
                                    facts = listOfNotNull(
                                        if (entry.attempted) {
                                            "已发过至少一次：下次会先向控制面查回执，再决定是否补发"
                                        } else {
                                            "还没有发过"
                                        },
                                        if (entry.lastCode.isNotEmpty()) {
                                            "上次没发成：${WorkIntentReason.describe(entry.lastCode)}"
                                        } else {
                                            null
                                        },
                                        entry.text,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
            TrialSection(title = "控制面状态") {
                if (!settledReadable) {
                    TrialAlarm("本机队列现在打不开。")
                } else if (settled.isEmpty()) {
                    TrialNote("控制面还没有接单任何意图。")
                } else {
                    TrialNote("下面是最近一次读到（或收到）的控制面状态；它不是实时状态，按「重新读取」才会更新。")
                    Ledger {
                        settled.forEach { record ->
                            SelectionContainer {
                                val state = when (record.state) {
                                    WorkIntentState.ACCEPTED -> WorkState.Live
                                    WorkIntentState.NEEDS_CONFIRMATION -> WorkState.Flag
                                    WorkIntentState.PENDING -> WorkState.Waiting
                                }
                                val word = when (record.state) {
                                    WorkIntentState.ACCEPTED -> "控制面已接单"
                                    WorkIntentState.NEEDS_CONFIRMATION -> "需要重新确认"
                                    WorkIntentState.PENDING -> "本机待发"
                                }
                                val facts = when (record.state) {
                                    WorkIntentState.ACCEPTED -> listOf(
                                        WorkIntentReason.describeDispatch(record.dispatch),
                                        "控制面记录：${record.queue.ifEmpty { "unknown" }} · 路径：${record.path.ifEmpty { "unknown" }}",
                                        if (record.ticketId.isNotEmpty()) {
                                            "控制面自己的规则为它建的 Ticket：${record.ticketId}"
                                        } else {
                                            "控制面没有说它建了 Ticket；本机也不会替它说。"
                                        },
                                    )
                                    WorkIntentState.NEEDS_CONFIRMATION -> listOf(
                                        "控制面已拒绝，需要你重新确认：${WorkIntentReason.describe(record.reason)}",
                                    )
                                    WorkIntentState.PENDING -> listOf("本机待发")
                                }
                                LedgerRow(
                                    title = "${record.createdAt} · UUID ${record.intentId}",
                                    state = state,
                                    word = word,
                                    facts = facts,
                                )
                            }
                        }
                    }
                }
                OutlinedButton(onClick = actions.refresh, modifier = Modifier.fillMaxWidth()) {
                    Text("重新读取控制面状态（只读，不会再提交）")
                }
            }
            TrialSection(
                title = "确认密钥登记资料",
                state = registration.state,
                word = registration.word,
            ) {
                SelectionContainer {
                    Text(registration.text, style = MaterialTheme.typography.bodySmall)
                }
                Button(onClick = actions.generate, modifier = Modifier.fillMaxWidth()) {
                    Text("生成 / 复制登记资料")
                }
            }
            TextButton(onClick = actions.startNode, modifier = Modifier.fillMaxWidth()) {
                Text("启动节点连接")
            }
        }
    }
}

/**
 * The confirmation page.
 *
 * The page shows the trimmed words and the UUID of the intent, and it is the only place where an
 * intent is signed: the button that confirms it is pressed by the person, and nothing else can
 * press it for them.
 */
@Composable
private fun ConfirmationPage(
    title: String,
    body: String,
    onBack: () -> Unit,
    onConfirm: () -> Unit,
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { TrialTopBar(title, onBack) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(body, style = MaterialTheme.typography.bodyLarge)
            Button(onClick = onConfirm, modifier = Modifier.fillMaxWidth()) {
                Text("确定提交到控制面")
            }
            OutlinedButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
                Text("取消")
            }
        }
    }
}
