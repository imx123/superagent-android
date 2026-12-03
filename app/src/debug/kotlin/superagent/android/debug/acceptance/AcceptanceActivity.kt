package superagent.android.debug.acceptance

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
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
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import superagent.android.node.NodeCredentialState
import superagent.android.node.NodeCredentialStore
import superagent.android.worker.AndroidWorkerModelState
import superagent.android.worker.AndroidWorkerModelStore

/**
 * The screen of the acceptance of a node without a USB cable.
 *
 * The user pastes the pairing code of the host and starts the acceptance. Nothing else happens
 * on its own: the screen never reads a code from an intent, never enrolls a node by itself and
 * never starts a run without the tap of the user.
 *
 * The password field masks the pairing code. The screen allows screenshots of the results.
 *
 * The screen shows what the host reports and nothing more. The id of a step and its detail are
 * rendered as text, they never turn into an action, an url or a file.
 */
class AcceptanceActivity : Activity() {

    private lateinit var codeInput: EditText
    private lateinit var startButton: Button
    private lateinit var stopButton: Button
    private lateinit var clearButton: Button
    private lateinit var fixtureCheck: CheckBox
    private lateinit var existingCheck: CheckBox
    private lateinit var localLabel: TextView
    private lateinit var statusLabel: TextView
    private lateinit var elapsedLabel: TextView
    private lateinit var stepsColumn: LinearLayout
    private lateinit var summaryLabel: TextView

    /** The subscription on the run, it lives while the screen is visible. */
    private var observer: AutoCloseable? = null
    private var pendingStart: (() -> Unit)? = null

    /** The last state of the run. */
    private var view: AcceptanceRunView = AcceptanceRunView()

    /** The last status the host reported, so a temporary failure does not empty the steps. */
    private var lastStatus: AcceptanceStatus? = null

    /** When the last state arrived, so the clock of the run keeps running between two states. */
    private var viewAt: Long = SystemClock.elapsedRealtime()

    private val mainHandler = Handler(Looper.getMainLooper())

    private val ticker = object : Runnable {
        override fun run() {
            updateElapsed()
            mainHandler.postDelayed(this, TICK_MS)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        buildUi()
        refreshLocalState()
    }

    override fun onStart() {
        super.onStart()
        observer = AcceptanceRunHolder.observe { state -> render(state) }
        mainHandler.post(ticker)
    }

    override fun onStop() {
        super.onStop()
        mainHandler.removeCallbacks(ticker)
        releaseObserver()
    }

    override fun onDestroy() {
        releaseObserver()
        super.onDestroy()
    }

    private fun releaseObserver() {
        val current = observer ?: return
        observer = null
        try {
            current.close()
        } catch (failure: Exception) {
            // The subscription is gone either way.
        }
    }

    // ----------------------------------------------------------------- ui

    private fun buildUi() {
        val padding = dp(20)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(column)
        }
        setContentView(scroll)

        column.addView(TextView(this).apply {
            text = "节点验收"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(0, 0, 0, dp(8))
        })

        column.addView(TextView(this).apply {
            text = "调试专用：把主机给出的验收码粘贴到下面，点“开始验收”。" +
                "配对码会遮掩，验收结果可以截图。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(10))
        })

        localLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(10))
        }
        column.addView(localLabel)

        codeInput = EditText(this).apply {
            hint = "验收码（base64url）"
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(0, dp(6), 0, dp(6))
        }
        configureSecretField(codeInput)
        column.addView(codeInput)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, 0)
        }
        startButton = Button(this).apply {
            text = "开始验收"
            setOnClickListener { onStartClicked() }
        }
        stopButton = Button(this).apply {
            text = "停止验收"
            isEnabled = false
            setOnClickListener { onStopClicked() }
        }
        actions.addView(startButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(stopButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        column.addView(actions)

        fixtureCheck = CheckBox(this).apply {
            text = "使用主机提供的模拟模型（provider=${AcceptancePairing.FIXTURE_PROVIDER}）"
            isChecked = true
            setOnCheckedChangeListener { _, checked ->
                if (checked && existingCheck.isChecked) existingCheck.isChecked = false
            }
        }
        column.addView(fixtureCheck)

        existingCheck = CheckBox(this).apply {
            text = "使用本机已有的模型配置（不覆盖它）"
            setOnCheckedChangeListener { _, checked ->
                if (checked && fixtureCheck.isChecked) fixtureCheck.isChecked = false
            }
        }
        column.addView(existingCheck)

        clearButton = Button(this).apply {
            text = "清除本次凭据"
            setOnClickListener { onClearClicked() }
        }
        column.addView(clearButton)

        statusLabel = TextView(this).apply {
            text = "状态：未开始"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setPadding(0, dp(12), 0, dp(4))
        }
        column.addView(statusLabel)

        elapsedLabel = TextView(this).apply {
            text = "用时：0 秒"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(8))
        }
        column.addView(elapsedLabel)

        stepsColumn = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        column.addView(stepsColumn)

        summaryLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(12))
        }
        column.addView(summaryLabel)
    }

    /** The code is never written to a saved bundle, to the autofill service or to the clipboard. */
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

    /** Blocks the selection action mode so the masked code cannot be copied out. */
    private object SelectionGuard : ActionMode.Callback {
        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean = false
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean = false
        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean = false
        override fun onDestroyActionMode(mode: ActionMode) = Unit
    }

    // ------------------------------------------------------------- actions

    /**
     * The explicit start of the user.
     *
     * The code is read and checked first, so a code that names another origin, another node or
     * another certificate never reaches the network. The field is emptied afterwards, so the
     * code does not stay on the screen while the run is going on.
     */
    private fun onStartClicked() {
        if (pendingStart != null || AcceptanceRunHolder.isRunning()) return
        val raw = codeInput.text?.toString().orEmpty()
        val pairing = try {
            AcceptancePairingCode.parse(raw)
        } catch (failure: AcceptanceError) {
            summaryLabel.text = "验收码有问题：${failure.message}（${failure.code}）"
            return
        }
        codeInput.setText("")
        summaryLabel.text = ""
        val useFixture = fixtureCheck.isChecked
        val useExisting = existingCheck.isChecked
        val start = { AcceptanceRunHolder.start(this, pairing, useFixture, useExisting) }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        ) {
            start()
            return
        }
        pendingStart = start
        startButton.isEnabled = false
        try {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
        } catch (_: RuntimeException) {
            pendingStart = null
            start()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_NOTIFICATIONS) return
        val start = pendingStart ?: return
        pendingStart = null
        start()
    }

    /** The explicit stop of the user. The summary of the run is shown anyway. */
    private fun onStopClicked() {
        AcceptanceRunHolder.stop()
        statusLabel.text = "状态：正在停止验收…"
    }

    /**
     * Removes what an acceptance run left on this device.
     *
     * Only the artifacts of an acceptance run are removed: the node credential of a run and the
     * simulated model of a run. The confirmation is asked first, because the removal destroys
     * the sealed credential and the key that seals it.
     */
    private fun onClearClicked() {
        val ledger = AcceptanceLedger(this).read()
        if (ledger == null) {
            summaryLabel.text = "本机没有验收运行留下的记录，没有需要清除的内容。"
            return
        }
        AlertDialog.Builder(this)
            .setTitle("清除本次验收的凭据")
            .setMessage(
                "这会删除本机保存的节点凭据和模拟模型配置，只影响验收留下的内容。" +
                    "之后可以用 Android 的“卸载应用”清掉全部数据。",
            )
            .setPositiveButton("清除") { _, _ -> clearArtifacts(ledger) }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun clearArtifacts(ledger: AcceptanceLedgerRecord) {
        if (AcceptanceRunHolder.isRunning()) return
        AcceptanceProvisioning(this).clearOwned(ledger)
        AcceptanceLedger(this).clear()
        refreshLocalState()
        summaryLabel.text = "已清除本次验收留下的凭据和模型配置。"
    }

    // --------------------------------------------------------------- state

    /** Shows the state of the run, the screen never invents one. */
    private fun render(state: AcceptanceRunView) {
        if (isFinishing || isDestroyed) return
        view = state
        viewAt = SystemClock.elapsedRealtime()
        if (state.status != null) lastStatus = state.status
        val status = state.status ?: lastStatus
        statusLabel.text = buildString {
            append("状态：")
            append(state.message)
            if (state.phase == AcceptanceRunPhase.RUNNING) {
                state.error?.let { append("\n").append(it.message) }
            }
        }
        updateElapsed()
        val busy = AcceptanceRunHolder.isRunning()
        startButton.isEnabled = pendingStart == null && !busy
        clearButton.isEnabled = pendingStart == null && !busy
        if (state.phase == AcceptanceRunPhase.FINISHED) refreshLocalState()
        stopButton.isEnabled = AcceptanceRunHolder.isRunning()
        renderSteps(status)
        if (state.phase == AcceptanceRunPhase.FINISHED) {
            summaryLabel.text = AcceptanceSummary.build(
                phase = state.phase,
                status = status,
                outcome = state.outcome,
                error = state.error,
                elapsedMs = state.elapsedMs,
                notes = state.notes,
            )
        }
    }

    /** The clock of the run keeps running between two states of the host. */
    private fun updateElapsed() {
        val elapsed = view.elapsedMs + (SystemClock.elapsedRealtime() - viewAt)
        elapsedLabel.text = "用时：" + AcceptanceSummary.formatDuration(elapsed)
    }

    /** Renders the steps of the host, as plain text. */
    private fun renderSteps(status: AcceptanceStatus?) {
        stepsColumn.removeAllViews()
        if (status == null) return
        for (step in status.steps) {
            stepsColumn.addView(TextView(this).apply {
                text = AcceptanceSummary.stepLabel(step)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(0, dp(4), 0, dp(4))
            })
        }
    }

    /** Shows what this device carries, so the user knows what an acceptance would change. */
    private fun refreshLocalState() {
        val credential = NodeCredentialStore(this).inspect()
        val model = AndroidWorkerModelStore(this).inspect()
        val ledger = AcceptanceLedger(this).read()
        val lines = mutableListOf<String>()
        lines += when (credential) {
            NodeCredentialState.Absent -> "本机凭据：未保存"
            NodeCredentialState.Available -> "本机凭据：已保存"
            NodeCredentialState.Unreadable -> "本机凭据：无法解密"
        }
        lines += when (model) {
            AndroidWorkerModelState.Absent -> "本机模型：未配置"
            AndroidWorkerModelState.Available -> "本机模型：已配置"
            AndroidWorkerModelState.Unreadable -> "本机模型：无法解密"
        }
        if (ledger != null) {
            val label = ledger.runId.take(AcceptancePairing.RUN_LABEL_LENGTH)
            lines += if (ledger.finished) {
                "上次验收运行：$label（已结束）"
            } else {
                "上次验收运行：$label（没有跑完，可能是系统回收了进程；那部分按未验证处理）"
            }
        }
        localLabel.text = lines.joinToString(separator = "\n")
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        /** The pace of the clock of the run. */
        const val TICK_MS = 1_000L
        const val REQUEST_NOTIFICATIONS = 902
    }
}
