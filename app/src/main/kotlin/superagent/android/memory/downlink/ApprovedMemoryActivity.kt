package superagent.android.memory.downlink

import android.app.Activity
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import superagent.android.BuildConfig
import superagent.android.node.NodeConnectionConfig
import superagent.android.node.NodeCredentialStore
import superagent.android.node.NodeCredentialUnreadableException
import superagent.android.node.NodeEnrollment

/**
 * The screen of the approved memories of this device.
 *
 * **The screen works without a network.** Everything it shows is read from the local cache
 * of the account, so the memories of the user may be looked up on a train. The screen never
 * asks the control plane for anything by itself: the refresh button asks the very instance
 * the service of the device runs, and that instance is the one that holds the partition of
 * the account.
 *
 * **The screen shows the approved memories and nothing else.** The proposals that wait for
 * their review are not on this device, they are not in the cache and they are not in the
 * index, so they cannot be found here and they cannot reach the context of a model.
 *
 * **The screen belongs to the user of the device:**
 *
 * - it is not exported, so no other app can open it;
 * - it takes no parameter from the intent that opens it, so no generic intent of the system
 *   can name an account of the control plane;
 * - it is not reachable from a model, from a plugin or from an MCP server, because none of
 *   them holds a writer of the cache;
 * - release builds protect the window from screenshots and from the preview in the recents
 *   of the system, while a debug build lets a tester take a picture of the screen.
 */
class ApprovedMemoryActivity : Activity() {

    /** The store of the credential of this device. */
    private lateinit var credentials: NodeCredentialStore

    /** The search of the cache of the account of this device. */
    private var search: ApprovedMemorySearch? = null

    /** The enrollment of this device, when there is one. */
    private var enrollment: NodeEnrollment? = null

    /** The subscription on the state of the downlink. */
    private var observer: AutoCloseable? = null

    /** The thread that reads the manifest when no instance of the service runs. */
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "approved-memory-screen").apply { isDaemon = true }
    }

    /** The thread of the screen. */
    private val main = Handler(Looper.getMainLooper())

    /** The line that names the account of this device. */
    private lateinit var accountLabel: TextView

    /** The line that tells what the downlink is doing. */
    private lateinit var stateLabel: TextView

    /** The line that tells what happened. */
    private lateinit var statusLabel: TextView

    /** The field that holds the words of the user. */
    private lateinit var queryInput: EditText

    /** The part of the screen that holds the result of the search. */
    private lateinit var results: LinearLayout
    private var displayedSyncAt: Long = 0L
    private var requestedSync = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        credentials = NodeCredentialStore(this)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        openCache()
        observeState()
        refresh()
    }

    override fun onPause() {
        super.onPause()
        releaseObserver()
    }

    override fun onDestroy() {
        super.onDestroy()
        releaseObserver()
        worker.shutdownNow()
    }

    // ------------------------------------------------------------------- ui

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
            text = "已审核记忆"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(0, 0, 0, dp(8))
        })
        accountLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(4))
        }
        column.addView(accountLabel)

        stateLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(4))
        }
        column.addView(stateLabel)

        statusLabel = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(12))
        }
        column.addView(statusLabel)

        queryInput = EditText(this).apply {
            hint = "在本机已同步的记忆中查找"
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(0, dp(6), 0, dp(6))
        }
        column.addView(queryInput)

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(8))
        }
        val searchButton = Button(this).apply {
            text = "查询"
            setOnClickListener { onSearchClicked() }
        }
        val refreshButton = Button(this).apply {
            text = "刷新"
            setOnClickListener { onRefreshClicked() }
        }
        actions.addView(searchButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        actions.addView(refreshButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        column.addView(actions)

        results = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, 0)
        }
        column.addView(results)
    }

    // -------------------------------------------------------------- the state

    /**
     * Opens the cache of the account of this device.
     *
     * The cache is named by the origin of the control plane and by the node, so the screen
     * of another account is never shown here and the memories of one account are never read
     * for another one.
     */
    private fun openCache() {
        val saved = try {
            credentials.read()
        } catch (unreadable: NodeCredentialUnreadableException) {
            null
        }
        val oldPartition = search?.partitionKey
        enrollment = saved
        search = if (saved == null) {
            null
        } else {
            ApprovedMemorySearch.open(this, saved.endpoint, saved.nodeId)
        }
        if (search?.partitionKey != oldPartition) {
            displayedSyncAt = 0L
            requestedSync = false
            results.removeAllViews()
            statusLabel.text = ""
        }
    }

    /** Watches the state of the downlink, so the screen shows the truth of the service. */
    private fun observeState() {
        releaseObserver()
        val weak = WeakReference(this)
        observer = ApprovedMemoryRuntime.observe { state ->
            val target = weak.get() ?: return@observe
            target.main.post { target.renderState(state) }
        }
    }

    /** Drops the subscription on the state of the downlink. */
    private fun releaseObserver() {
        val current = observer ?: return
        observer = null
        try {
            current.close()
        } catch (failure: Exception) {
            // The subscription is gone either way.
        }
    }

    /** Shows the account of this device and the state of its downlink. */
    private fun refresh() {
        val saved = enrollment
        accountLabel.text = if (saved == null) {
            "账号：本机尚未接入节点凭据，没有可查的记忆。"
        } else {
            "账号：${saved.endpoint} · 节点 ${saved.nodeId}"
        }
        renderState(ApprovedMemoryRuntime.snapshot())
    }

    /** Shows the state of the downlink and the number of the records of the cache. */
    private fun renderState(latest: ApprovedMemoryState) {
        val state = latest.takeIf { it.partitionKey == search?.partitionKey } ?: ApprovedMemoryState.empty()
        val held = runCatching { search?.size() ?: 0 }.getOrNull()
        if (state.lastSyncAt > displayedSyncAt) {
            displayedSyncAt = state.lastSyncAt
            if (results.childCount > 0 || requestedSync) {
                results.removeAllViews()
                statusLabel.text = "同步完成，可以重新查询。"
            }
            requestedSync = false
        } else if (requestedSync && state.phase in setOf(ApprovedMemoryPhase.FAILED, ApprovedMemoryPhase.BLOCKED)) {
            requestedSync = false
            statusLabel.text = "同步失败（${state.code}），仍可查询上次同步的记忆。"
        }
        val phase = when (state.phase) {
            ApprovedMemoryPhase.IDLE -> "空闲"
            ApprovedMemoryPhase.SYNCING -> "同步中"
            ApprovedMemoryPhase.FAILED -> "失败"
            ApprovedMemoryPhase.BLOCKED -> "被控制面拒绝"
        }
        val last = if (state.lastSyncAt > 0L) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(state.lastSyncAt))
        } else {
            "尚未同步"
        }
        val reason = if (state.code.isEmpty()) "" else "（${state.code}）"
        val local = if (held == null) "本机缓存暂时无法读取" else "本机 $held 条"
        stateLabel.text = "同步：$phase$reason · 上次同步 $last · $local"
    }

    // ------------------------------------------------------------- the actions

    /** Searches the local cache. The search never leaves the device. */
    private fun onSearchClicked() {
        val reader = search
        if (reader == null) {
            statusLabel.text = "本机尚未接入账号，没有可查的记忆。"
            return
        }
        val query = queryInput.text?.toString().orEmpty().trim()
        if (query.isEmpty()) {
            statusLabel.text = "请输入要查找的词。"
            return
        }
        statusLabel.text = "正在本机查找…"
        if (worker.isShutdown) return
        val weak = WeakReference(this)
        worker.execute {
            val hits = runCatching {
                reader.search(query, ApprovedMemoryAccess.account(), ApprovedMemorySearch.DEFAULT_LIMIT)
            }
            val target = weak.get() ?: return@execute
            target.main.post {
                if (target.search !== reader || target.isDestroyed) return@post
                hits.fold(target::renderHits) {
                    target.results.removeAllViews()
                    target.statusLabel.text = "暂时无法读取本机记忆。"
                }
            }
        }
    }

    /**
     * Asks for a round of the downlink.
     *
     * The round runs on the instance the service of the device holds, so the partition of
     * the account has one writer and the state of the screen is the state of the service.
     * When no instance runs, the screen reads the manifest once by itself and closes the
     * client it opened.
     */
    private fun onRefreshClicked() {
        val saved = enrollment
        val partitionKey = search?.partitionKey
        if (saved == null || partitionKey == null) {
            statusLabel.text = "本机尚未接入账号，无法同步。"
            return
        }
        requestedSync = true
        if (ApprovedMemorySyncHost.requestSync(partitionKey)) {
            statusLabel.text = "已请求同步，等待控制面的清单…"
            return
        }
        requestedSync = false
        statusLabel.text = "正在读取控制面的清单…"
        if (worker.isShutdown) return
        val weak = WeakReference(this)
        worker.execute {
            val config = NodeConnectionConfig(
                endpoint = saved.endpoint,
                nodeId = saved.nodeId,
                credential = saved.credential,
                tlsFingerprint = saved.tlsFingerprint,
            )
            val outcome = readManifestOnce(config)
            val target = weak.get() ?: return@execute
            target.main.post {
                target.openCache()
                target.statusLabel.text = when (outcome) {
                    is RefreshOutcome.Completed ->
                        "同步完成：本机 ${outcome.result.records} 条，本次下载 ${outcome.result.downloaded} 条，" +
                            "删除 ${outcome.result.removed} 条。"
                    is RefreshOutcome.Failed ->
                        "同步失败（${outcome.code}）。本机仍是上一次完整同步的记忆。"
                }
                target.refresh()
            }
        }
    }

    /**
     * Reads the manifest of the control plane once, with a client of its own.
     *
     * The client is opened for this round only and it is closed right after it, so the
     * partition of the account is given back and the instance of the service keeps it.
     */
    private fun readManifestOnce(config: NodeConnectionConfig): RefreshOutcome {
        val sync = try {
            ApprovedMemorySync.open(this, config)
        } catch (failure: RuntimeException) {
            return RefreshOutcome.Failed("cannot-open")
        }
        return try {
            val result = sync.syncNow()
            if (result.ok) RefreshOutcome.Completed(result) else RefreshOutcome.Failed(result.code)
        } catch (failure: RuntimeException) {
            RefreshOutcome.Failed("failed")
        } finally {
            sync.close()
        }
    }

    /** Shows the result of the search. Every hit carries an excerpt and never the whole text. */
    private fun renderHits(hits: List<ApprovedMemoryHit>) {
        results.removeAllViews()
        if (hits.isEmpty()) {
            statusLabel.text = "本机已同步的记忆里没有找到这个。"
            return
        }
        statusLabel.text = "本机找到 ${hits.size} 条（最多显示 ${ApprovedMemorySearch.DEFAULT_LIMIT} 条）。"
        for (hit in hits) {
            results.addView(TextView(this).apply {
                text = "· ${scopeLabel(hit.scopeType)} · ${hit.memoryId}\n  ${hit.excerpt}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(0, dp(4), 0, dp(8))
            })
        }
    }

    /** The name of a scope, as the user reads it. */
    private fun scopeLabel(scopeType: ApprovedMemoryScopeType): String = when (scopeType) {
        ApprovedMemoryScopeType.USER_GLOBAL -> "个人"
        ApprovedMemoryScopeType.NODE_ENV -> "本机"
        ApprovedMemoryScopeType.PROJECT -> "项目"
    }

    /** The size of a value in the density of the screen. */
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}

/** What one refresh of the screen found. */
private sealed interface RefreshOutcome {
    /** The round committed a whole view. */
    data class Completed(val result: ApprovedMemorySyncResult) : RefreshOutcome

    /** The round did not commit a view; the cache keeps its last whole view. */
    data class Failed(val code: String) : RefreshOutcome
}
