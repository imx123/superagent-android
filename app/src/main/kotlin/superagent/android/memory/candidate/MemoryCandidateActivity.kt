package superagent.android.memory.candidate

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import superagent.android.BuildConfig
import superagent.android.memory.downlink.ApprovedMemoryActivity
import superagent.android.memory.downlink.ApprovedMemoryPhase
import superagent.android.memory.downlink.ApprovedMemoryRuntime
import superagent.android.node.NodeConnectionHost
import superagent.android.node.NodeConnectionService
import superagent.android.node.NodeCredentialStore
import superagent.android.node.NodeEnrollmentMeta
import superagent.android.node.NodeProcess

/**
 * The private screen of the memory candidates of this device.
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
 * The release build protects the window from a screenshot and from the preview in the recents of
 * the system, the same way the private screen of the policy does. The debug build does not, so
 * the screen can be looked at and captured while it is developed.
 */
class MemoryCandidateActivity : superagent.android.phone.StepBackActivity() {

    /** The signer of the statements of this device. */
    private lateinit var signer: MemoryStatementSigner

    /** The installation of this app and the key that signs its statements. */
    private lateinit var installations: MemoryInstallationManager

    /** The place where the installation of this app is kept. */
    private lateinit var installationStore: MemoryInstallationStore

    /** The first page of the screen. */
    private var mainView: View? = null

    /** The column of the first page. */
    private lateinit var mainColumn: LinearLayout

    /** The state of the queue, as it is shown. */
    private lateinit var stateLabel: TextView

    /** The state of the review of the candidates the control plane took, as it is shown. */
    private lateinit var reviewLabel: TextView

    /** The state of the local cache of the approved memories, as it is shown. */
    private lateinit var cacheLabel: TextView

    /** The records of the candidates that are settled, as they are shown. */
    private lateinit var recordsColumn: LinearLayout

    /** The line that tells what happened. */
    private lateinit var statusLabel: TextView

    /** The node of this device, as it is shown. */
    private lateinit var nodeLabel: TextView

    /** The text of the statement of the person. */
    private lateinit var statementInput: EditText

    /** The scope of the statement of the person. */
    private lateinit var statementScope: RadioGroup

    /** The scope of the statement: the fact of the person. */
    private lateinit var statementPersonal: RadioButton

    /** The scope of the statement: the fact of the machine. */
    private lateinit var statementNode: RadioButton

    /** The scope of the statement: the fact of a Project. */
    private lateinit var statementProject: RadioButton

    /** The Project the statement is about. */
    private lateinit var statementProjectInput: EditText

    /** The disposition that recorded the observation. */
    private lateinit var observationInput: EditText

    /** The scope of the observation. */
    private lateinit var observationScope: RadioGroup

    /** The scope of the observation: the fact of the machine. */
    private lateinit var observationNode: RadioButton

    /** The scope of the observation: the fact of a Project. */
    private lateinit var observationProject: RadioButton

    /** The Project the observation is about. */
    private lateinit var observationProjectInput: EditText

    /** The registration material of this installation. */
    private lateinit var registrationLabel: TextView

    /** The subscription on the state of the queue. */
    private var stateObserver: AutoCloseable? = null

    /** True while the confirmation page is shown. */
    private var confirming = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        signer = MemoryStatementSigner()
        installationStore = MemoryInstallationStore.open(this)
        installations = MemoryInstallationManager(installationStore, signer)
        buildMainPage()
    }

    override fun onStart() {
        super.onStart()
        // The service publishes the state of the queue, so the screen shows the truth of a queue
        // that a background service is working on. The screen is only referenced weakly, so the
        // publisher can never keep it alive.
        val weak = WeakReference(this)
        stateObserver = MemoryCandidateStatus.observe { state ->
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

    override fun previousStep() {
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

    /** Builds the first page: the statement, the observation and the registration material. */
    private fun buildMainPage() {
        val padding = dp(20)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        mainColumn = column
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(column)
        }
        mainView = scroll
        setContentView(scroll)

        column.addView(TextView(this).apply {
            text = "记忆"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(0, 0, 0, dp(8))
        })
        column.addView(TextView(this).apply {
            text = "这里只能由你本人操作：写下自己的声明，选好范围，在确认页看过之后才会由本机密钥签名。" +
                "私钥留在系统密钥库里，不会离开本机，也不会进入任何工具。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(12))
        })

        nodeLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(8))
        }
        column.addView(nodeLabel)

        stateLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(8))
        }
        column.addView(stateLabel)

        reviewLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(4))
        }
        column.addView(reviewLabel)
        column.addView(Button(this).apply {
            text = "刷新审核状态"
            setOnClickListener { onRefreshReviewClicked() }
        })
        recordsColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(8))
        }
        column.addView(recordsColumn)

        cacheLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(8))
        }
        column.addView(cacheLabel)

        statusLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(12))
        }
        column.addView(statusLabel)

        // -------------------------------------------------- the statement
        column.addView(sectionTitle("声明"))
        statementInput = EditText(this).apply {
            hint = "写下你要记住的事"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 3
            setPadding(0, dp(6), 0, dp(6))
        }
        column.addView(statementInput)

        statementScope = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        statementPersonal = radio("个人（全局范围）", checked = true)
        statementNode = radio("本设备（这台机器的范围）")
        statementProject = radio("项目（由控制端核对这份权利）")
        statementScope.addView(statementPersonal)
        statementScope.addView(statementNode)
        statementScope.addView(statementProject)
        column.addView(statementScope)
        statementProjectInput = addField("项目 ID")
        column.addView(Button(this).apply {
            text = "预览并确认"
            setOnClickListener { onStatementClicked() }
        })

        // -------------------------------------------------- the observation
        column.addView(sectionTitle("外部观察"))
        column.addView(TextView(this).apply {
            text = "外部观察只登记控制端已经记录、并且已送达本机的处置记录 ID。这里不写正文，" +
                "也不会把它写成你的声明。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(8))
        })
        observationInput = addField("处置记录 ID")
        observationScope = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        observationNode = radio("本设备（这台机器的范围）", checked = true)
        observationProject = radio("项目（由控制端核对这份权利）")
        observationScope.addView(observationNode)
        observationScope.addView(observationProject)
        column.addView(observationScope)
        observationProjectInput = addField("项目 ID")
        column.addView(Button(this).apply {
            text = "登记外部观察"
            setOnClickListener { onObservationClicked() }
        })

        // -------------------------------------------------- the registration
        column.addView(sectionTitle("安装登记资料"))
        registrationLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextIsSelectable(true)
        }
        column.addView(registrationLabel)
        val registrationButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        registrationButtons.addView(Button(this).apply {
            text = "生成 / 复制"
            setOnClickListener { onGenerateClicked() }
        })
        registrationButtons.addView(Button(this).apply {
            text = "换密钥"
            setOnClickListener { onRotateKeyClicked() }
        })
        registrationButtons.addView(Button(this).apply {
            text = "新建安装"
            setOnClickListener { onNewInstallationClicked() }
        })
        column.addView(registrationButtons)

        column.addView(Button(this).apply {
            text = "已审核记忆"
            setOnClickListener { onDownlinkClicked() }
        })
        column.addView(Button(this).apply {
            text = "启动节点连接"
            setOnClickListener { onStartNodeClicked() }
        })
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
        val padding = dp(20)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(column)
        }
        column.addView(TextView(this).apply {
            text = title
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(0, 0, 0, dp(12))
        })
        column.addView(TextView(this).apply {
            text = body
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        })
        column.addView(Button(this).apply {
            text = "确定"
            setOnClickListener {
                confirming = false
                onConfirm()
                showMainPage()
            }
        })
        column.addView(Button(this).apply {
            text = "取消"
            setOnClickListener {
                confirming = false
                showMainPage()
            }
        })
        setContentView(scroll)
    }

    /** Returns to the first page. */
    private fun showMainPage() {
        val view = mainView ?: return
        setContentView(view)
        refresh()
    }

    // ---------------------------------------------------------------- actions

    /** Prepares the statement of the person and shows the confirmation page. */
    private fun onStatementClicked() {
        val meta = nodeMeta()
        if (meta == null) {
            setStatus("提示：本机还没有配置节点连接，请先在「节点连接」里配置。")
            return
        }
        val content = MemoryCandidateComposer.trimContent(statementInput.text?.toString().orEmpty())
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
        val disposition = observationInput.text?.toString().orEmpty().trim()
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
        startActivity(Intent(this, ApprovedMemoryActivity::class.java))
    }

    /** Starts the node connection, so the candidates of the queue are sent. */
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

    /** The queue of the candidates of this node. */
    private fun queueOf(meta: NodeEnrollmentMeta): MemoryCandidateQueue? = try {
        MemoryCandidateQueue.open(this, memoryControlOriginOf(meta.endpoint), meta.nodeId)
    } catch (failure: Exception) {
        null
    }

    /** The scope the person chose for the statement. */
    private fun statementScopeOf(meta: NodeEnrollmentMeta): Pair<String, String>? {
        val scope = when {
            statementPersonal.isChecked -> MemoryStatementScope.USER_GLOBAL
            statementNode.isChecked -> MemoryStatementScope.NODE_ENV
            statementProject.isChecked -> MemoryStatementScope.PROJECT
            else -> return null
        }
        return MemoryStatementScope.resolve(scope, meta.nodeId, statementProjectInput.text?.toString().orEmpty())
    }

    /**
     * The scope of the observation.
     *
     * An observation may not be a fact of the person: the control plane refuses a global scope
     * for an observation, so this screen does not offer one.
     */
    private fun observationScopeOf(meta: NodeEnrollmentMeta): Pair<String, String>? {
        val scope = when {
            observationNode.isChecked -> MemoryStatementScope.NODE_ENV
            observationProject.isChecked -> MemoryStatementScope.PROJECT
            else -> return null
        }
        return MemoryStatementScope.resolve(scope, meta.nodeId, observationProjectInput.text?.toString().orEmpty())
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
        if (!this::stateLabel.isInitialized) return
        val text = buildString {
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
        stateLabel.text = text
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
        if (!this::reviewLabel.isInitialized) return
        reviewLabel.text = if (state.submitted == 0) {
            "审核结果：还没有已提交的候选。"
        } else {
            buildString {
                append("审核结果（由控制端答复）：等待审核 ").append(state.reviewPending)
                append(" · 已通过 ").append(state.reviewApproved)
                append(" · 未通过 ").append(state.reviewRejected)
                append(" · 未知 ").append(state.reviewUnknown)
            }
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
        if (!this::cacheLabel.isInitialized) return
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
        cacheLabel.text = "已审核记忆的本机同步缓存（与上面的审核结果不是同一件事）：$phase$reason · " +
            "本机 ${state.records} 条 · 上次同步 $last"
    }

    /**
     * Shows the records of the candidates that are settled.
     *
     * A record carries no text of a candidate, so the list shows what happened to an intent and
     * what was decided about it, and nothing that was said. A record whose review this device never
     * learned says so.
     */
    private fun renderRecords() {
        if (!this::recordsColumn.isInitialized) return
        recordsColumn.removeAllViews()
        val meta = nodeMeta()
        val queue = if (meta == null) null else queueOf(meta)
        val records = if (queue == null) emptyList() else runCatching {
            queue.settled(RECORD_LIMIT)
        }.getOrDefault(emptyList())
        if (records.isEmpty()) {
            recordsColumn.addView(TextView(this).apply {
                text = "还没有已结算的候选记录。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            })
            return
        }
        for (record in records) {
            recordsColumn.addView(TextView(this).apply {
                val review = if (record.state == MemoryCandidateState.SUBMITTED) {
                    " · 审核：${MemoryIngressReason.describeReview(record.review)}"
                } else {
                    ""
                }
                val reason = if (record.reason.isEmpty()) "" else " · ${MemoryIngressReason.describe(record.reason)}"
                text = "· ${record.intentId} · ${describeRecordState(record.state)}$review$reason"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, dp(2), 0, dp(2))
            })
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
        if (!this::nodeLabel.isInitialized) return
        val meta = nodeMeta()
        val running = NodeConnectionService.snapshot().running
        nodeLabel.text = if (meta == null) {
            "节点：本机还没有配置节点连接。"
        } else {
            "节点：${meta.nodeId}（${if (running) "连接运行中" else "连接未运行"}）"
        }
    }

    /** Shows the registration material of this installation. */
    private fun renderRegistration() {
        if (!this::registrationLabel.isInitialized) return
        val installation = installationStore.read()
        val meta = nodeMeta()
        if (installation == null) {
            registrationLabel.text = "还没有登记资料。按「生成 / 复制」会生成这个安装的公钥资料，" +
                "交给操作员在控制端登记之后，本机才能提交声明。"
            return
        }
        registrationLabel.text = buildString {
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
        renderState(MemoryCandidateStatus.snapshot())
        renderRecords()
        renderRegistration()
    }

    /** Sets the line that tells what happened. */
    private fun setStatus(text: String) {
        if (!this::statusLabel.isInitialized) return
        statusLabel.text = text
    }

    // ---------------------------------------------------------------- helpers

    /** Adds a field to the first page. */
    private fun addField(hintText: String): EditText {
        val field = EditText(this).apply {
            hint = hintText
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(0, dp(6), 0, dp(6))
        }
        mainColumn.addView(field)
        return field
    }

    /** A radio button of the screen. */
    private fun radio(text: String, checked: Boolean = false): RadioButton = RadioButton(this).apply {
        this.text = text
        isChecked = checked
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
    }

    /** The title of a section of the first page. */
    private fun sectionTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
        setPadding(0, dp(16), 0, dp(4))
    }

    /** A dialog that asks the person to confirm something. */
    private fun showDialog(title: String, message: String, onConfirm: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("确定") { _, _ -> onConfirm() }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        /** The number of the records of settled candidates the screen shows. */
        const val RECORD_LIMIT = 20
    }
}
