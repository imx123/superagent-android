package superagent.android.memory.downlink

import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import superagent.android.node.NodeConnectionConfig
import superagent.android.node.NodeCredentialStore
import superagent.android.node.NodeCredentialUnreadableException
import superagent.android.node.NodeEnrollment
import superagent.android.phone.Ledger
import superagent.android.phone.TrialActivity
import superagent.android.phone.TrialNote
import superagent.android.phone.TrialSection
import superagent.android.phone.TrialTheme
import superagent.android.phone.TrialTopBar
import superagent.android.phone.WorkState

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
class ApprovedMemoryActivity : TrialActivity() {

    /** The store of the credential of this device. */
    private lateinit var credentials: NodeCredentialStore

    /** The search of the cache of the account of this device. */
    private var search: ApprovedMemorySearch? = null
    private var cacheAccount: ApprovedMemoryAccount? = null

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
    private var accountText by mutableStateOf("")

    /** The state of the account, as the line and the word say it. */
    private var accountState by mutableStateOf(WorkState.Unconfirmed)

    /** The word of the state of the account. */
    private var accountWord by mutableStateOf("")

    /** The line that tells what the downlink is doing. */
    private var syncText by mutableStateOf("")

    /** The state of the downlink, as the line and the word say it. */
    private var syncState by mutableStateOf(WorkState.Unconfirmed)

    /** The word of the state of the downlink. */
    private var syncWord by mutableStateOf("")

    /** The line that tells what happened. */
    private var statusText by mutableStateOf("")

    /** The field that holds the words of the user. */
    private var query by mutableStateOf("")

    /** The part of the screen that holds the result of the search. */
    private var results by mutableStateOf(emptyList<ApprovedMemoryHit>())

    private var displayedSyncAt: Long = 0L
    private var requestedSync = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        credentials = NodeCredentialStore(this)
        setContent {
            TrialTheme {
                ApprovedMemoryPage()
            }
        }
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

    /**
     * The screen: the account, the state of the downlink, the words of the user and the result
     * of the search.
     *
     * The search and the refresh are two buttons, and the two of them are told apart: the search
     * reads the cache of this device and never leaves it, the refresh asks for a round of the
     * downlink.
     */
    @Composable
    private fun ApprovedMemoryPage() {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = { TrialTopBar("已审核记忆", ::finish) },
        ) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                TrialSection("账号", state = accountState, word = accountWord.ifEmpty { null }) {
                    TrialNote(accountText)
                }
                TrialSection("同步", state = syncState, word = syncWord.ifEmpty { null }) {
                    TrialNote(syncText)
                }
                if (statusText.isNotBlank()) {
                    Text(statusText, style = MaterialTheme.typography.bodyMedium)
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("在本机已同步的记忆中查找") },
                    singleLine = true,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { onSearchClicked() },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) {
                        Text("查询")
                    }
                    OutlinedButton(
                        onClick = { onRefreshClicked() },
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) {
                        Text("刷新")
                    }
                }
                if (results.isNotEmpty()) {
                    Ledger {
                        results.forEachIndexed { index, hit ->
                            if (index > 0) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            }
                            MemoryHit(scopeLabel(hit.scopeType), hit.memoryId, hit.excerpt)
                        }
                    }
                }
            }
        }
    }

    /** One hit of the search: what it is and the excerpt of it, never the whole text. */
    @Composable
    private fun MemoryHit(scope: String, id: String, excerpt: String) {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("$scope · $id", style = MaterialTheme.typography.bodyMedium)
            Text(
                excerpt,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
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
        val account = saved?.let {
            ApprovedMemoryAccount.current(this)?.takeIf { current ->
                current.matches(NodeConnectionConfig(it.endpoint, it.nodeId, it.credential, it.tlsFingerprint))
            }
        }
        enrollment = saved.takeIf { account != null }
        cacheAccount = account
        search = account?.let { ApprovedMemorySearch.open(this, it) }
        if (search?.partitionKey != oldPartition) {
            displayedSyncAt = 0L
            requestedSync = false
            results = emptyList()
            statusText = ""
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
        if (saved == null) {
            accountText = "账号：本机尚未接入节点凭据，没有可查的记忆。"
            accountState = WorkState.Flag
            accountWord = "尚未接入节点凭据"
        } else {
            accountText = "账号：${saved.endpoint} · 节点 ${saved.nodeId}"
            accountState = WorkState.Live
            accountWord = "已接入节点凭据"
        }
        renderState(ApprovedMemoryRuntime.snapshot())
    }

    /** Shows the state of the downlink and the number of the records of the cache. */
    private fun renderState(latest: ApprovedMemoryState) {
        val state = latest.takeIf { it.partitionKey == search?.partitionKey } ?: ApprovedMemoryState.empty()
        val held = runCatching { search?.size() ?: 0 }.getOrNull()
        if (state.phase == ApprovedMemoryPhase.BLOCKED) results = emptyList()
        if (state.lastSyncAt > displayedSyncAt) {
            displayedSyncAt = state.lastSyncAt
            if (results.isNotEmpty() || requestedSync) {
                results = emptyList()
                statusText = "同步完成，可以重新查询。"
            }
            requestedSync = false
        } else if (requestedSync && state.phase in setOf(ApprovedMemoryPhase.FAILED, ApprovedMemoryPhase.BLOCKED)) {
            requestedSync = false
            statusText = "同步失败（${state.code}），仍可查询上次同步的记忆。"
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
        syncText = "同步：$phase$reason · 上次同步 $last · $local"
        syncState = when (state.phase) {
            ApprovedMemoryPhase.IDLE -> WorkState.Stopped
            ApprovedMemoryPhase.SYNCING -> WorkState.Waiting
            ApprovedMemoryPhase.FAILED -> WorkState.Stopped
            ApprovedMemoryPhase.BLOCKED -> WorkState.Flag
        }
        syncWord = phase
    }

    // ------------------------------------------------------------- the actions

    /** Searches the local cache. The search never leaves the device. */
    private fun onSearchClicked() {
        val reader = search
        val account = cacheAccount
        if (reader == null || account == null || !account.mayReadNow(this)) {
            results = emptyList()
            statusText = "本机尚未接入账号，没有可查的记忆。"
            return
        }
        val term = query.trim()
        if (term.isEmpty()) {
            statusText = "请输入要查找的词。"
            return
        }
        statusText = "正在本机查找…"
        if (worker.isShutdown) return
        val weak = WeakReference(this)
        worker.execute {
            val hits = runCatching {
                reader.search(term, ApprovedMemoryAccess.account(), ApprovedMemorySearch.DEFAULT_LIMIT)
            }
            val target = weak.get() ?: return@execute
            target.main.post {
                if (target.search !== reader || target.isDestroyed) return@post
                if (!account.mayReadNow(target)) {
                    target.results = emptyList()
                    target.openCache()
                    target.refresh()
                    return@post
                }
                hits.fold(
                    onSuccess = { found -> target.renderHits(found) },
                    onFailure = {
                        target.results = emptyList()
                        target.statusText = "暂时无法读取本机记忆。"
                    },
                )
            }
        }
    }

    /**
     * Asks for a round of the downlink.
     *
     * The round runs on the instance the service of the device holds, so the partition of the
     * account has one writer and the state of the screen is the state of the service.
     * When no instance runs, the screen reads the manifest once by itself and closes the
     * client it opened.
     */
    private fun onRefreshClicked() {
        val saved = enrollment
        val partitionKey = search?.partitionKey
        if (saved == null || partitionKey == null) {
            statusText = "本机尚未接入账号，无法同步。"
            return
        }
        requestedSync = true
        if (ApprovedMemorySyncHost.requestSync(partitionKey)) {
            statusText = "已请求同步，等待控制面的清单…"
            return
        }
        requestedSync = false
        statusText = "正在读取控制面的清单…"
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
                target.statusText = when (outcome) {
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
    private fun renderHits(found: List<ApprovedMemoryHit>) {
        results = found
        if (found.isEmpty()) {
            statusText = "本机已同步的记忆里没有找到这个。"
            return
        }
        statusText = "本机找到 ${found.size} 条（最多显示 ${ApprovedMemorySearch.DEFAULT_LIMIT} 条）。"
    }

    /** The name of a scope, as the user reads it. */
    private fun scopeLabel(scopeType: ApprovedMemoryScopeType): String = when (scopeType) {
        ApprovedMemoryScopeType.USER_GLOBAL -> "个人"
        ApprovedMemoryScopeType.NODE_ENV -> "本机"
        ApprovedMemoryScopeType.PROJECT -> "项目"
    }
}

/** What one refresh of the screen found. */
private sealed interface RefreshOutcome {
    /** The round committed a whole view. */
    data class Completed(val result: ApprovedMemorySyncResult) : RefreshOutcome

    /** The round did not commit a view; the cache keeps its last whole view. */
    data class Failed(val code: String) : RefreshOutcome
}
