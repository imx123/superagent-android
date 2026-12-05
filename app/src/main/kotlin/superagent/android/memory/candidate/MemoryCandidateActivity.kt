package superagent.android.memory.candidate

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import superagent.android.memory.downlink.ApprovedMemoryActivity
import superagent.android.memory.downlink.ApprovedMemoryPhase
import superagent.android.memory.downlink.ApprovedMemoryRuntime
import superagent.android.node.NodeConnectionHost
import superagent.android.node.NodeConnectionService
import superagent.android.node.NodeCredentialStore
import superagent.android.node.NodeEnrollmentMeta
import superagent.android.node.NodeProcess
import superagent.android.phone.Ledger
import superagent.android.phone.LedgerRow
import superagent.android.phone.TrialActivity
import superagent.android.phone.TrialNote
import superagent.android.phone.TrialSection
import superagent.android.phone.TrialSheet
import superagent.android.phone.TrialTheme
import superagent.android.phone.TrialTopBar
import superagent.android.phone.WorkState

/**
 * The page of the memory candidates of this device.
 *
 * The page is a host: it holds its own state and its own life, so the same page can live inside
 * another page as well as on its own. It asks nothing about where it is - the context comes from
 * the composition and the life comes from the flag of the page - and it reports one thing only,
 * which is how to leave.
 *
 * The screen belongs to the person of the device and to nobody else:
 *
 * - it is not exported and it declares no intent filter, so no other app can open it;
 * - **it reads nothing from the intent that opens it**, so no generic intent of the system can
 *   approve a statement: a statement is signed only after the person has seen its text and its
 *   scope on the confirmation page and has pressed the button that confirms it;
 * - the key that signs the statements lives in the key store of the platform and never leaves
 *   it: the private key is not written down, it is not in an intent, it is not in a log line and
 *   it is not reachable from the runtime of the worker, from a tool or from a shell;
 * - the screen holds no credential of the node: it reads the name of the node and the origin of
 *   the deployment, and the door of the candidates is opened by the node service with the
 *   credential of the node.
 *
 * The screen has two pages: the first one, which holds the statement, the observation and the
 * registration material, and the confirmation page, which is a step of this screen. The back
 * gesture and the back button of the bar run the same step: the confirmation page returns to the
 * first page, and the first page leaves the screen.
 *
 * The release build protects the window from a screenshot and from the preview in the recents of
 * the system, the same way the private screen of the policy does. The debug build does not, so
 * the screen can be looked at and captured while it is developed.
 *
 * @param onBack how the page is left. The confirmation page does not use it: it returns to the
 *   first page on its own.
 * @param active true while this page is the one in front of the others.
 */
@Composable
internal fun MemoryCandidateHost(onBack: () -> Unit, active: Boolean = true) {
    val context = LocalContext.current
    // The way out is read at the moment it is used, so the page keeps its state while the page
    // around it is replaced.
    val leave by rememberUpdatedState(onBack)
    val controller = remember(context) { MemoryCandidateController(context) { leave() } }

    // The life of the page follows the life of the window and the flag of the page: the observer
    // of the state of the queue is bound while the page is in front and it is dropped while the
    // page is away. An observer that is added is brought to the state of the window at once, so a
    // page that is put in front of an open window binds itself and refreshes by itself.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, active) {
        val watcher = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> if (active) controller.subscribe()
                Lifecycle.Event.ON_RESUME -> if (active) controller.refresh()
                Lifecycle.Event.ON_STOP -> controller.releaseObserver()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(watcher)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(watcher)
            controller.releaseObserver()
        }
    }

    // The back gesture and the back button of the bar run the same step: the confirmation page
    // returns to the first page, and the first page leaves the page.
    val activity = LocalActivity.current
    DisposableEffect(activity, active) {
        val callback = object : OnBackPressedCallback(active) {
            override fun handleOnBackPressed() {
                controller.previousStep()
            }
        }
        val dispatcher = (activity as? ComponentActivity)?.onBackPressedDispatcher
        dispatcher?.addCallback(callback)
        onDispose { callback.remove() }
    }

    if (controller.confirming) {
        controller.ConfirmationPage()
    } else {
        controller.MemoryPage()
    }
    controller.Sheet()
}

/**
 * The state and the work of the page of the memory candidates.
 *
 * It holds no window of its own: it takes the context of the page and the way out of the page,
 * so the same page can live inside another page and on its own.
 */
private class MemoryCandidateController(
    private val context: Context,
    private val leave: () -> Unit,
) {

    /** The signer of the statements of this device. */
    private val signer = MemoryStatementSigner()

    /** The place where the installation of this app is kept. */
    private val installationStore = MemoryInstallationStore.open(context)

    /** The installation of this app and the key that signs its statements. */
    private val installations = MemoryInstallationManager(installationStore, signer)

    /** True while the confirmation page is shown. */
    var confirming by mutableStateOf(false)

    /** The confirmation that waits on the confirmation page, when there is one. */
    private var confirmation by mutableStateOf<Confirmation?>(null)

    /** The confirmation that waits on a sheet of its own, when there is one. */
    private var sheet by mutableStateOf<SheetRequest?>(null)

    /** The node of this device, as it is shown. */
    private var nodeText by mutableStateOf("")

    /** The state of the node, as the line and the word say it. */
    private var nodeState by mutableStateOf(WorkState.Unconfirmed)

    /** The word of the state of the node. */
    private var nodeWord by mutableStateOf("")

    /** The state of the queue, as it is shown. */
    private var queueText by mutableStateOf("")

    /** The state of the queue, as the line and the word say it. */
    private var queueState by mutableStateOf(WorkState.Unconfirmed)

    /** The word of the state of the queue. */
    private var queueWord by mutableStateOf("")

    /** The state of the review of the candidates the control plane took, as it is shown. */
    private var reviewText by mutableStateOf("")

    /** The state of the review, as the line and the word say it. */
    private var reviewState by mutableStateOf(WorkState.Unconfirmed)

    /** The word of the state of the review. */
    private var reviewWord by mutableStateOf("")

    /** The state of the local cache of the approved memories, as it is shown. */
    private var cacheText by mutableStateOf("")

    /** The state of the local cache, as the line and the word say it. */
    private var cacheState by mutableStateOf(WorkState.Unconfirmed)

    /** The word of the state of the local cache. */
    private var cacheWord by mutableStateOf("")

    /** The records of the candidates that are settled, as they are shown. */
    private var records by mutableStateOf(emptyList<MemoryCandidateRecord>())

    /** The registration material of this installation, as it is shown. */
    private var registrationText by mutableStateOf("")

    /** The state of the registration material, as the line and the word say it. */
    private var registrationState by mutableStateOf(WorkState.Unconfirmed)

    /** The word of the state of the registration material. */
    private var registrationWord by mutableStateOf("")

    /** The line that tells what happened. */
    private var statusText by mutableStateOf("")

    /** The text of the statement of the person. */
    private var statementText by mutableStateOf("")

    /** The scope of the statement of the person. */
    private var statementChoice by mutableStateOf(StatementChoice.Personal)

    /** The Project the statement is about. */
    private var statementProjectId by mutableStateOf("")

    /** The disposition that recorded the observation. */
    private var observationDisposition by mutableStateOf("")

    /** The scope of the observation. */
    private var observationChoice by mutableStateOf(ObservationChoice.Node)

    /** The Project the observation is about. */
    private var observationProjectId by mutableStateOf("")

    /** The subscription on the state of the queue. */
    private var stateObserver: AutoCloseable? = null

    /**
     * Binds the page to the state of the queue.
     *
     * The service publishes the state of the queue, so the screen shows the truth of a queue
     * that a background service is working on. The screen is only referenced weakly, so the
     * publisher can never keep it alive.
     */
    fun subscribe() {
        if (stateObserver != null) return
        val weak = WeakReference(this)
        stateObserver = MemoryCandidateStatus.observe { state ->
            val target = weak.get() ?: return@observe
            target.renderState(state)
        }
    }

    /** Drops the subscription on the state of the queue. */
    fun releaseObserver() {
        val observer = stateObserver ?: return
        stateObserver = null
        try {
            observer.close()
        } catch (failure: Exception) {
            // The subscription is gone either way.
        }
    }

    /**
     * The step of the screen.
     *
     * The confirmation page is a step of this screen, so the back button returns to the first
     * page instead of leaving the screen.
     */
    fun previousStep() {
        if (confirming) {
            confirming = false
            confirmation = null
            showMainPage()
            return
        }
        leave()
    }

    // ------------------------------------------------------------------ pages

    /**
     * The first page: the statement, the observation and the registration material.
     *
     * The page shows the state of the queue, the state of the review of the candidates this
     * device sent and the state of the local cache of the approved memories. The three are
     * different things and the page keeps them apart.
     */
    @Composable
    fun MemoryPage() {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = { TrialTopBar("记忆", ::previousStep) },
        ) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(
                    "这里只能由你本人操作：写下自己的声明，选好范围，在确认页看过之后才会由本机密钥签名。" +
                        "私钥留在系统密钥库里，不会离开本机，也不会进入任何工具。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                TrialSection("节点", state = nodeState, word = nodeWord.ifEmpty { null }) {
                    TrialNote(nodeText)
                }
                TrialSection("队列", state = queueState, word = queueWord.ifEmpty { null }) {
                    TrialNote(queueText)
                    OutlinedButton(
                        onClick = { onRefreshReviewClicked() },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text("刷新审核状态")
                    }
                }
                TrialSection("审核结果", state = reviewState, word = reviewWord.ifEmpty { null }) {
                    TrialNote(reviewText)
                }
                TrialSection("已结算的候选记录") {
                    if (records.isEmpty()) {
                        Text("还没有已结算的候选记录。", style = MaterialTheme.typography.bodyMedium)
                    } else {
                        Ledger {
                            records.forEach { record ->
                                LedgerRow(
                                    title = record.intentId,
                                    state = recordState(record),
                                    word = describeRecordState(record.state),
                                    facts = recordFacts(record),
                                )
                            }
                        }
                    }
                }
                TrialSection("本机同步缓存", state = cacheState, word = cacheWord.ifEmpty { null }) {
                    TrialNote(cacheText)
                }
                if (statusText.isNotBlank()) {
                    Text(statusText, style = MaterialTheme.typography.bodyMedium)
                }

                // -------------------------------------------------- the statement
                TrialSection("声明") {
                    OutlinedTextField(
                        value = statementText,
                        onValueChange = { statementText = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("写下你要记住的事") },
                        minLines = 3,
                    )
                    ScopeChoice(
                        options = listOf(StatementChoice.Personal, StatementChoice.Node, StatementChoice.Project),
                        selected = statementChoice,
                        label = { choice -> statementLabel(choice) },
                        onSelect = { choice -> statementChoice = choice },
                    )
                    OutlinedTextField(
                        value = statementProjectId,
                        onValueChange = { statementProjectId = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("项目 ID") },
                        singleLine = true,
                    )
                    Button(
                        onClick = { onStatementClicked() },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text("预览并确认")
                    }
                }

                // -------------------------------------------------- the observation
                TrialSection("外部观察") {
                    Text(
                        "外部观察只登记控制端已经记录、并且已送达本机的处置记录 ID。这里不写正文，" +
                            "也不会把它写成你的声明。",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedTextField(
                        value = observationDisposition,
                        onValueChange = { observationDisposition = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("处置记录 ID") },
                        singleLine = true,
                    )
                    ScopeChoice(
                        options = listOf(ObservationChoice.Node, ObservationChoice.Project),
                        selected = observationChoice,
                        label = { choice -> observationLabel(choice) },
                        onSelect = { choice -> observationChoice = choice },
                    )
                    OutlinedTextField(
                        value = observationProjectId,
                        onValueChange = { observationProjectId = it },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("项目 ID") },
                        singleLine = true,
                    )
                    Button(
                        onClick = { onObservationClicked() },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text("登记外部观察")
                    }
                }

                // -------------------------------------------------- the registration
                TrialSection("安装登记资料", state = registrationState, word = registrationWord.ifEmpty { null }) {
                    SelectionContainer {
                        Text(registrationText, style = MaterialTheme.typography.bodySmall)
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { onGenerateClicked() },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) {
                            Text("生成 / 复制", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { onRotateKeyClicked() },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) {
                            Text("换密钥", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                        }
                        OutlinedButton(
                            onClick = { onNewInstallationClicked() },
                            modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp),
                        ) {
                            Text("新建安装", style = MaterialTheme.typography.labelMedium, maxLines = 1)
                        }
                    }
                }

                OutlinedButton(
                    onClick = { onDownlinkClicked() },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("已审核记忆")
                }
                OutlinedButton(
                    onClick = { onStartNodeClicked() },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("启动节点连接")
                }
            }
        }
    }

    /**
     * The confirmation page.
     *
     * The page shows the trimmed text and the scope of the candidate, and it is the only place
     * where a statement is signed: the button that confirms it is pressed by the person, and no
     * intent of the system can press it for them.
     */
    @Composable
    fun ConfirmationPage() {
        val pending = confirmation
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = { TrialTopBar(pending?.title ?: "确认", ::previousStep) },
        ) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text(pending?.body.orEmpty(), style = MaterialTheme.typography.bodyMedium)
                Button(
                    onClick = { confirmPending() },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("确定")
                }
                OutlinedButton(
                    onClick = { showMainPage() },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("取消")
                }
            }
        }
    }

    /**
     * The sheet of a confirmation that waits on a sheet of its own.
     *
     * The sheet is drawn after the page it belongs to, so it lies on top of it.
     */
    @Composable
    fun Sheet() {
        sheet?.let { request ->
            TrialSheet(
                title = request.title,
                dismiss = { sheet = null },
                actionLabel = "确定",
                action = {
                    sheet = null
                    request.onConfirm()
                },
            ) {
                Text(request.body, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }

    /** The scopes of the screen, as one list of choices. */
    @Composable
    private fun <T> ScopeChoice(
        options: List<T>,
        selected: T,
        label: (T) -> String,
        onSelect: (T) -> Unit,
    ) {
        Column(Modifier.selectableGroup()) {
            options.forEach { option ->
                val isSelected = option == selected
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .selectable(selected = isSelected, role = Role.RadioButton) { onSelect(option) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    RadioButton(selected = isSelected, onClick = null)
                    Text(label(option), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
    }

    /** Returns to the first page. */
    private fun showMainPage() {
        confirming = false
        confirmation = null
        refresh()
    }

    /** Signs what the page shows, and returns to the first page. */
    private fun confirmPending() {
        val pending = confirmation ?: return
        confirming = false
        confirmation = null
        pending.onConfirm()
        showMainPage()
    }

    /**
     * Shows the confirmation page.
     *
     * The page shows the trimmed text and the scope of the candidate, and it is the only place
     * where a statement is signed: the button that confirms it is pressed by the person, and no
     * intent of the system can press it for them.
     */
    private fun showConfirmation(title: String, body: String, onConfirm: () -> Unit) {
        confirming = true
        confirmation = Confirmation(title, body, onConfirm)
    }

    // ---------------------------------------------------------------- actions

    /** Prepares the statement of the person and shows the confirmation page. */
    private fun onStatementClicked() {
        val meta = nodeMeta()
        if (meta == null) {
            setStatus("提示：本机还没有配置节点连接，请先在「节点连接」里配置。")
            return
        }
        val content = MemoryCandidateComposer.trimContent(statementText)
        if (!MemoryCandidateComposer.isAcceptableContent(content)) {
            setStatus("提示：请写一条不超过 ${MemoryCandidateComposer.MAX_CONTENT} 字的声明。")
            return
        }
        val scope = statementScopeOf(meta)
        if (scope == null) {
            setStatus("提示：请选择范围；选择「项目」时必须填写项目 ID。")
            return
        }
        val draft = MemoryStatementDraft(
            intentId = MemoryCandidateComposer.newIntentId(),
            scopeType = scope.first,
            scopeId = scope.second,
            content = content,
        )
        val body = buildString {
            append("将要提交的声明：\n\n")
            append(draft.content)
            append("\n\n范围：")
            append(describeScope(draft.scopeType, draft.scopeId))
            append("\n\n意图 ID：")
            append(draft.intentId)
            append("\n\n按下「确定」之后，本机密钥会为这段文字和这个范围签名，" +
                "候选会先保存在本机，再由节点连接发给控制端。控制端收到之后还要经过它自己的审核，" +
                "提交不等于通过。")
        }
        showConfirmation("确认这条声明", body) { confirmStatement(meta, draft) }
    }

    /** Prepares the observation of the control plane and shows the confirmation page. */
    private fun onObservationClicked() {
        val meta = nodeMeta()
        if (meta == null) {
            setStatus("提示：本机还没有配置节点连接，请先在「节点连接」里配置。")
            return
        }
        val disposition = observationDisposition.trim()
        if (!isMemoryToken(disposition)) {
            setStatus("提示：处置记录 ID 只能包含字母、数字和 . : @ - _，长度不超过 128。")
            return
        }
        val scope = observationScopeOf(meta)
        if (scope == null) {
            setStatus("提示：请选择范围；选择「项目」时必须填写项目 ID。")
            return
        }
        val intentId = MemoryCandidateComposer.newIntentId()
        val body = buildString {
            append("将要登记的外部观察：\n\n")
            append("处置记录 ID：")
            append(disposition)
            append("\n范围：")
            append(describeScope(scope.first, scope.second))
            append("\n意图 ID：")
            append(intentId)
            append("\n\n外部观察没有正文，也不会由你签名：正文由控制端从这条处置记录里推导。" +
                "控制端会核对这条记录是不是真的属于这台设备。")
        }
        showConfirmation("确认这条外部观察", body) { confirmObservation(meta, intentId, scope, disposition) }
    }

    /** Signs the statement of the person and puts the candidate in the queue. */
    private fun confirmStatement(meta: NodeEnrollmentMeta, draft: MemoryStatementDraft) {
        try {
            val installation = installations.current()
            if (signer.keyId() != installation.keyId) {
                setStatus("提示：本机密钥与登记资料不一致，请先「换密钥」并把新的资料交给操作员登记。")
                return
            }
            val entry = MemoryCandidateComposer.statement(
                nodeId = meta.nodeId,
                installation = installation,
                draft = draft,
                key = signer,
                createdAt = NodeProcess.now(),
            )
            val queue = queueOf(meta)
            if (queue == null) {
                setStatus("提示：本机队列打不开，这条声明没有保存。")
                return
            }
            queue.enqueue(entry)
            // The candidate is on the disk before the person is told that it is saved.
            MemoryCandidatePump.wake()
            refresh()
            setStatus("已保存这条声明（意图 ${entry.intentId}），节点连接会把它发给控制端。")
        } catch (failure: MemoryStatementKeyException) {
            setStatus("提示：本机密钥不可用（${failure.message}）。")
        } catch (failure: MemoryInstallationException) {
            setStatus("提示：安装资料不可用（${failure.message}）。")
        } catch (failure: MemoryCandidateStoreException) {
            setStatus("提示：本机队列写入失败（${failure.message}）。")
        }
    }

    /** Puts the observation of the control plane in the queue. */
    private fun confirmObservation(
        meta: NodeEnrollmentMeta,
        intentId: String,
        scope: Pair<String, String>,
        dispositionId: String,
    ) {
        try {
            val installation = installations.current()
            val entry = MemoryCandidateComposer.observation(
                installation = installation,
                intentId = intentId,
                scopeType = scope.first,
                scopeId = scope.second,
                dispositionId = dispositionId,
                createdAt = NodeProcess.now(),
            )
            val queue = queueOf(meta)
            if (queue == null) {
                setStatus("提示：本机队列打不开，这条观察没有保存。")
                return
            }
            queue.enqueue(entry)
            MemoryCandidatePump.wake()
            refresh()
            setStatus("已保存这条外部观察（意图 ${entry.intentId}），节点连接会把它发给控制端。")
        } catch (failure: MemoryInstallationException) {
            setStatus("提示：安装资料不可用（${failure.message}）。")
        } catch (failure: MemoryCandidateStoreException) {
            setStatus("提示：本机队列写入失败（${failure.message}）。")
        }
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

    /** Replaces the key of this installation. */
    private fun onRotateKeyClicked() {
        showDialog(
            "换一把密钥",
            "换密钥之后，控制端要用新的公钥重新登记。已经在队列里的声明保留原来的签名，" +
                "不会被重新签名；控制端会拒绝它们，需要你重新确认。",
        ) {
            try {
                installations.rotateKey()
                renderRegistration()
                setStatus("已生成新的密钥，请把新的登记资料交给操作员登记。")
            } catch (failure: Exception) {
                setStatus("提示：换密钥失败（${failure.javaClass.simpleName}）。")
            }
        }
    }

    /** Starts a new installation of this app. */
    private fun onNewInstallationClicked() {
        showDialog(
            "新建安装",
            "新建安装之后，这个安装有了新的名字，控制端会把它当作新的安装，旧的安装会被作废。" +
                "已经在队列里的声明保留原来的签名，不会被重新签名，需要你重新确认。",
        ) {
            try {
                installations.newInstallation()
                renderRegistration()
                setStatus("已建立新的安装，请把新的登记资料交给操作员登记。")
            } catch (failure: Exception) {
                setStatus("提示：新建安装失败（${failure.javaClass.simpleName}）。")
            }
        }
    }

    private fun onDownlinkClicked() {
        context.startActivity(Intent(context, ApprovedMemoryActivity::class.java))
    }

    /** Starts the node connection, so the candidates of the queue are sent. */
    private fun onStartNodeClicked() {
        val started = NodeConnectionHost.startService(context)
        setStatus(if (started) "已请求启动节点连接。" else "系统没有允许启动节点连接，请稍后再试。")
        refresh()
    }

    // ------------------------------------------------------------------ state

    /** The node of this device, or null when there is none. */
    private fun nodeMeta(): NodeEnrollmentMeta? = try {
        NodeCredentialStore(context).readMeta()
    } catch (failure: Exception) {
        null
    }

    /** The queue of the candidates of this node. */
    private fun queueOf(meta: NodeEnrollmentMeta): MemoryCandidateQueue? = try {
        MemoryCandidateQueue.open(context, memoryControlOriginOf(meta.endpoint), meta.nodeId)
    } catch (failure: Exception) {
        null
    }

    /** The scope the person chose for the statement. */
    private fun statementScopeOf(meta: NodeEnrollmentMeta): Pair<String, String>? {
        val scope = when (statementChoice) {
            StatementChoice.Personal -> MemoryStatementScope.USER_GLOBAL
            StatementChoice.Node -> MemoryStatementScope.NODE_ENV
            StatementChoice.Project -> MemoryStatementScope.PROJECT
        }
        return MemoryStatementScope.resolve(scope, meta.nodeId, statementProjectId)
    }

    /**
     * The scope of the observation.
     *
     * An observation may not be a fact of the person: the control plane refuses a global scope
     * for an observation, so this screen does not offer one.
     */
    private fun observationScopeOf(meta: NodeEnrollmentMeta): Pair<String, String>? {
        val scope = when (observationChoice) {
            ObservationChoice.Node -> MemoryStatementScope.NODE_ENV
            ObservationChoice.Project -> MemoryStatementScope.PROJECT
        }
        return MemoryStatementScope.resolve(scope, meta.nodeId, observationProjectId)
    }

    /** The text of a scope, as the person reads it. */
    private fun describeScope(scopeType: String, scopeId: String): String = when (scopeType) {
        MemoryStatementScope.USER_GLOBAL.wire -> "个人（全局范围）"
        MemoryStatementScope.NODE_ENV.wire -> "本设备（$scopeId）"
        MemoryStatementScope.PROJECT.wire -> "项目（$scopeId）"
        else -> "$scopeType $scopeId"
    }

    /**
     * Asks the uploader of the running node for a round.
     *
     * The screen holds no credential, so it never asks the control plane itself: it only wakes the
     * uploader of the node, which is the one that may ask. The button never takes the focus away
     * from a field, so a statement that is being typed is not interrupted.
     */
    private fun onRefreshReviewClicked() {
        MemoryCandidatePump.wake()
        setStatus("已请求刷新：节点连接运行时会向控制端询问审核结果。")
        refresh()
    }

    /** Shows the state of the queue. */
    private fun renderState(state: MemoryQueueState) {
        queueText = buildString {
            append("队列：待发送 ").append(state.pending)
            append(" · 已提交/待审核 ").append(state.submitted)
            append(" · 需重新确认 ").append(state.needsConfirmation)
            if (state.lastStatus.isNotEmpty()) {
                append("\n最近一次提交：").append(MemoryIngressReason.describeStatus(state.lastStatus))
            }
            if (state.lastCode.isNotEmpty()) {
                append("\n最近一次拒绝：").append(MemoryIngressReason.describe(state.lastCode))
            }
        }
        queueState = when {
            state.needsConfirmation > 0 -> WorkState.Flag
            state.pending > 0 -> WorkState.Waiting
            else -> WorkState.Unconfirmed
        }
        queueWord = when {
            state.needsConfirmation > 0 -> "需重新确认 ${state.needsConfirmation}"
            state.pending > 0 -> "待发送 ${state.pending}"
            state.submitted > 0 -> "已提交 ${state.submitted}"
            else -> "队列为空"
        }
        renderReview(state)
        renderCache()
    }

    /**
     * Shows what the control plane decided about the candidates it took.
     *
     * The line is about the review of the candidates of this device and about nothing else: a
     * candidate that was taken is not a candidate that was approved, and a candidate whose review
     * this device never learned is shown as unknown.
     */
    private fun renderReview(state: MemoryQueueState) {
        reviewText = if (state.submitted == 0) {
            "审核结果：还没有已提交的候选。"
        } else {
            buildString {
                append("审核结果（由控制端答复）：等待审核 ").append(state.reviewPending)
                append(" · 已通过 ").append(state.reviewApproved)
                append(" · 未通过 ").append(state.reviewRejected)
                append(" · 未知 ").append(state.reviewUnknown)
            }
        }
        reviewState = when {
            state.reviewRejected > 0 -> WorkState.Flag
            state.reviewPending > 0 -> WorkState.Waiting
            state.reviewUnknown > 0 -> WorkState.Unconfirmed
            state.reviewApproved > 0 -> WorkState.Live
            else -> WorkState.Unconfirmed
        }
        reviewWord = when {
            state.submitted == 0 -> "还没有已提交的候选"
            state.reviewRejected > 0 -> "未通过 ${state.reviewRejected}"
            state.reviewPending > 0 -> "等待审核 ${state.reviewPending}"
            state.reviewUnknown > 0 -> "未知 ${state.reviewUnknown}"
            state.reviewApproved > 0 -> "已通过 ${state.reviewApproved}"
            else -> "审核结果未证实"
        }
    }

    /**
     * Shows the state of the local cache of the approved memories.
     *
     * This is the published side — what was synced down to this device — and it is a different
     * thing from the review of the candidates this device sent. The line says so, so a number of
     * the cache is never read as a review result.
     */
    private fun renderCache() {
        val state = ApprovedMemoryRuntime.snapshot()
        val phase = when (state.phase) {
            ApprovedMemoryPhase.IDLE -> "空闲"
            ApprovedMemoryPhase.SYNCING -> "同步中"
            ApprovedMemoryPhase.FAILED -> "上次同步失败"
            ApprovedMemoryPhase.BLOCKED -> "被控制面拒绝"
        }
        val last = if (state.lastSyncAt > 0L) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(state.lastSyncAt))
        } else {
            "尚未同步"
        }
        val reason = if (state.code.isEmpty()) "" else "（${state.code}）"
        cacheText = "已审核记忆的本机同步缓存（与上面的审核结果不是同一件事）：$phase$reason · " +
            "本机 ${state.records} 条 · 上次同步 $last"
        cacheState = when (state.phase) {
            ApprovedMemoryPhase.IDLE -> WorkState.Stopped
            ApprovedMemoryPhase.SYNCING -> WorkState.Waiting
            ApprovedMemoryPhase.FAILED -> WorkState.Stopped
            ApprovedMemoryPhase.BLOCKED -> WorkState.Flag
        }
        cacheWord = phase
    }

    /**
     * Shows the records of the candidates that are settled.
     *
     * A record carries no text of a candidate, so the list shows what happened to an intent and
     * what was decided about it, and nothing that was said. A record whose review this device never
     * learned says so.
     */
    private fun renderRecords() {
        val meta = nodeMeta()
        val queue = if (meta == null) null else queueOf(meta)
        records = if (queue == null) emptyList() else runCatching {
            queue.settled(RECORD_LIMIT)
        }.getOrDefault(emptyList())
    }

    /** The state of a settled record, as the line says it. */
    private fun recordState(record: MemoryCandidateRecord): WorkState = when (record.state) {
        MemoryCandidateState.SUBMITTED -> WorkState.Unconfirmed
        MemoryCandidateState.NEEDS_CONFIRMATION -> WorkState.Flag
        MemoryCandidateState.PENDING -> WorkState.Waiting
    }

    /** The facts of a settled record: what was decided about it, as the control plane said it. */
    private fun recordFacts(record: MemoryCandidateRecord): List<String> = buildList {
        if (record.state == MemoryCandidateState.SUBMITTED) {
            add("审核：${MemoryIngressReason.describeReview(record.review)}")
        }
        if (record.reason.isNotEmpty()) {
            add(MemoryIngressReason.describe(record.reason))
        }
    }

    /** The state of a settled record, as the person reads it. */
    private fun describeRecordState(state: MemoryCandidateState): String = when (state) {
        MemoryCandidateState.SUBMITTED -> "已提交"
        MemoryCandidateState.NEEDS_CONFIRMATION -> "需重新确认"
        MemoryCandidateState.PENDING -> "待发送"
    }

    /** Shows the node of this device and whether it is running. */
    private fun renderNode() {
        val meta = nodeMeta()
        val running = NodeConnectionService.snapshot().running
        if (meta == null) {
            nodeText = "节点：本机还没有配置节点连接。"
            nodeState = WorkState.Flag
            nodeWord = "没有节点连接"
            return
        }
        nodeText = "节点：${meta.nodeId}（${if (running) "连接运行中" else "连接未运行"}）"
        nodeState = if (running) WorkState.Live else WorkState.Waiting
        nodeWord = if (running) "连接运行中" else "连接未运行"
    }

    /** Shows the registration material of this installation. */
    private fun renderRegistration() {
        val installation = installationStore.read()
        val meta = nodeMeta()
        if (installation == null) {
            registrationText = "还没有登记资料。按「生成 / 复制」会生成这个安装的公钥资料，" +
                "交给操作员在控制端登记之后，本机才能提交声明。"
            registrationState = WorkState.Flag
            registrationWord = "还没有登记资料"
            return
        }
        registrationState = WorkState.Live
        registrationWord = "登记资料已在本机生成"
        registrationText = buildString {
            append("安装 ID：").append(installation.installationId).append("\n")
            append("密钥 ID：").append(installation.keyId).append("\n")
            append("公钥（SPKI DER，Base64URL 无填充）：\n").append(installation.publicKey).append("\n\n")
            if (meta != null) {
                append("登记路由（已认证的控制台，nodeId 单独给出）：\n")
                append("POST ").append(meta.endpoint).append("/v1/console/nodes/").append(meta.nodeId)
                append("/memory/keys\n")
                append("请求体：\n").append(installation.registrationBody()).append("\n\n")
            }
            append("这里只有公开资料：没有节点 Bearer，也没有私钥。")
        }
    }

    /** Copies the registration material to the clipboard. */
    private fun copyRegistration(installation: MemoryInstallation) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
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
    fun refresh() {
        renderNode()
        renderState(MemoryCandidateStatus.snapshot())
        renderRecords()
        renderRegistration()
    }

    /** Sets the line that tells what happened. */
    private fun setStatus(text: String) {
        statusText = text
    }

    // ---------------------------------------------------------------- helpers

    /** The label of a scope of the statement, as the person reads it. */
    private fun statementLabel(choice: StatementChoice): String = when (choice) {
        StatementChoice.Personal -> "个人（全局范围）"
        StatementChoice.Node -> "本设备（这台机器的范围）"
        StatementChoice.Project -> "项目（由控制端核对这份权利）"
    }

    /** The label of a scope of the observation, as the person reads it. */
    private fun observationLabel(choice: ObservationChoice): String = when (choice) {
        ObservationChoice.Node -> "本设备（这台机器的范围）"
        ObservationChoice.Project -> "项目（由控制端核对这份权利）"
    }

    /** A dialog that asks the person to confirm something. */
    private fun showDialog(title: String, message: String, onConfirm: () -> Unit) {
        sheet = SheetRequest(title, message, onConfirm)
    }

    private companion object {
        /** The number of the records of settled candidates the screen shows. */
        const val RECORD_LIMIT = 20
    }
}

/**
 * The entry of the page of the memory candidates as a screen of its own.
 *
 * The page itself lives in [MemoryCandidateHost], so the same page can be opened inside another
 * page as well. This shell carries the window only: the protection of the release build, the
 * soft input of the window and the way out.
 */
class MemoryCandidateActivity : TrialActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        setContent {
            TrialTheme {
                MemoryCandidateHost(onBack = { finish() })
            }
        }
    }
}

/** The confirmation of the person: what is about to be signed and what it does when it is confirmed. */
private class Confirmation(val title: String, val body: String, val onConfirm: () -> Unit)

/** A confirmation that waits on a sheet of its own. */
private class SheetRequest(val title: String, val body: String, val onConfirm: () -> Unit)

/** The scope the person chose for the statement. */
private enum class StatementChoice { Personal, Node, Project }

/** The scope the person chose for the observation. */
private enum class ObservationChoice { Node, Project }
