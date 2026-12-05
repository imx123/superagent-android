package superagent.android.phone

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import superagent.android.memory.candidate.MemoryCandidateHost

/**
 * Which page is on screen. Back always walks back to Tasks: from NewTask, Detail, Settings, and from the three
 * destinations the navigation bar carries.
 */
internal enum class TrialPage { Tasks, NewTask, Detail, Settings, Memory }

internal data class TrialRecent(
    val id: String,
    val label: String,
    val status: String,
    val state: WorkState,
    val word: String,
    val checked: String,
)

internal sealed interface TrialModal {
    data class Confirm(val title: String, val message: String, val label: String, val confirm: () -> Unit) : TrialModal
    data class Choices(val title: String, val rows: List<String>, val choose: (Int) -> Unit) : TrialModal
}

internal data class TrialActions(
    val draft: (String) -> Unit,
    val notification: (Boolean) -> Unit,
    val calendar: (Boolean) -> Unit,
    val hours: (Int) -> Unit,
    val pickTitles: () -> Unit,
    val saveDraft: () -> Unit,
    val preview: () -> Unit,
    val sources: () -> Unit,
    val installation: () -> Unit,
    val policy: () -> Unit,
    val reminder: () -> Unit,
    val phoneUse: () -> Unit,
    val setup: () -> Unit,
    val tools: () -> Unit,
    val memory: () -> Unit,
    val open: (String) -> Unit,
    val home: () -> Unit,
    val newTask: () -> Unit,
    val settings: () -> Unit,
    val refresh: () -> Unit,
    val dismiss: () -> Unit,
    val followup: (String) -> Unit,
    val shareCounts: (Boolean) -> Unit,
    val forward: () -> Unit,
    val reply: (String, String) -> Unit,
    val sendReply: (JsonObject) -> Unit,
    val stopWork: (JsonObject) -> Unit,
    val proposal: (JsonObject, Boolean) -> Unit,
    val stop: () -> Unit,
)

internal fun trialWorkKey(work: JsonObject): String =
    listOf("ticket", "assignment", "generation").joinToString("/") { work.string(it) }

internal fun trialPhaseLabel(phase: String) = when (phase) {
    "reading" -> "主控已接收，M4 正在读取"
    "ready" -> "数据任务已完成，可另行交办"
    "router" -> "Router 已接收，见实际进度"
    "done" -> "Router 已完成本回合"
    "stopped" -> "已停止本地后续或已获节点停止回执"
    "unknown" -> "结果未确认，不会自动重跑"
    "forwarding" -> "DSH 投递待确认"
    "failed" -> "失败"
    else -> phase.ifBlank { "主控状态待核对" }
}

/**
 * The line and the short word for a phase. The word never softens the phase: an unconfirmed result stays unconfirmed,
 * and a state is never told apart by colour alone because the line and the word always travel together.
 */
internal fun trialPhaseState(phase: String): Pair<WorkState, String> = when (phase) {
    "reading" -> WorkState.Live to "读取中"
    "router" -> WorkState.Live to "Router 处理中"
    "ready", "done" -> WorkState.Live to "已完成"
    "forwarding" -> WorkState.Waiting to "投递待确认"
    "stopped" -> WorkState.Stopped to "已停止"
    "unknown" -> WorkState.Unconfirmed to "未证实"
    "failed" -> WorkState.Flag to "失败"
    else -> WorkState.Unconfirmed to "待核对"
}

private enum class TrialTab(val label: String, val icon: ImageVector) {
    Tasks("任务", Icons.Filled.Home),
    Memory("记忆", Icons.Filled.Star),
    Settings("设置", Icons.Filled.Settings),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PhoneTrialScreen(
    page: TrialPage,
    id: String?,
    title: String?,
    scope: String?,
    recent: List<TrialRecent>,
    route: String,
    routeState: WorkState,
    noticeStatus: String,
    calendarStatus: String,
    status: String,
    busy: Boolean,
    draft: String,
    notice: Boolean,
    calendar: Boolean,
    hours: Int,
    selectedTitles: Int,
    modal: TrialModal?,
    live: JsonObject?,
    fields: List<SlipField>,
    scans: List<SlipScan>,
    phase: WorkState,
    phaseWord: String,
    followup: String,
    shareCounts: Boolean,
    replies: Map<String, String>,
    events: TrialActions,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    // The three destinations bring their own bar and their own state, so they are hosted under the navigation bar
    // instead of inside this scaffold: what was typed in a destination survives while another one is in front.
    val hosted = page == TrialPage.Memory
    val barTitle = when (page) {
        TrialPage.Tasks -> "Superagent"
        TrialPage.NewTask -> "新任务"
        TrialPage.Detail -> "任务详情"
        TrialPage.Settings -> "设置"
        TrialPage.Memory -> "记忆"
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        if (hosted) {
            Column(Modifier.fillMaxSize()) {
                // The navigation bar below already keeps the system bar clear, so a destination is not asked to
                // keep it clear a second time.
                Box(Modifier.weight(1f).fillMaxWidth().consumeWindowInsets(NavigationBarDefaults.windowInsets)) {
                    Destination(TrialPage.Memory, page) {
                        MemoryCandidateHost(onBack = events.home, active = page == TrialPage.Memory)
                    }
                }
                TrialNavigationBar(page, keyboard, events)
            }
        } else {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    TopAppBar(
                        title = {
                            Column {
                                Text(barTitle, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                StateMark(routeState, route)
                            }
                        },
                        navigationIcon = {
                            if (page != TrialPage.Tasks) {
                                IconButton(onClick = { keyboard?.hide(); events.home() }) {
                                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回任务列表")
                                }
                            }
                        },
                        actions = {
                            if (page == TrialPage.Detail) TextButton(onClick = events.refresh, enabled = !busy) { Text("刷新") }
                        },
                        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
                    )
                },
                bottomBar = {
                    if (page == TrialPage.Tasks || page == TrialPage.Settings) TrialNavigationBar(page, keyboard, events)
                },
                floatingActionButton = {
                    if (page == TrialPage.Tasks) {
                        ExtendedFloatingActionButton(
                            onClick = { keyboard?.hide(); events.newTask() },
                            icon = { Icon(Icons.Filled.Add, contentDescription = null) },
                            text = { Text("新任务") },
                            containerColor = MaterialTheme.colorScheme.primary,
                            contentColor = MaterialTheme.colorScheme.onPrimary,
                        )
                    }
                },
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding)) {
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().align(Alignment.TopCenter))
                    when (page) {
                        TrialPage.Tasks -> TasksPage(recent, status, events.open, Modifier.fillMaxSize())
                        TrialPage.NewTask -> NewTaskPage(
                            draft, notice, calendar, hours, selectedTitles, noticeStatus, calendarStatus, status, busy, events,
                            Modifier.fillMaxSize(),
                        )
                        TrialPage.Detail -> DetailPage(
                            id.orEmpty(), title.orEmpty(), scope.orEmpty(), status, live, fields, scans, phase, phaseWord,
                            busy, followup, shareCounts, replies, events, Modifier.fillMaxSize(),
                        )
                        TrialPage.Settings -> SettingsPage(events, Modifier.fillMaxSize())
                        TrialPage.Memory -> Unit
                    }
                }
            }
        }
    }
    when (modal) {
        is TrialModal.Confirm -> TrialSheet(modal.title, events.dismiss, modal.label, {
            events.dismiss()
            modal.confirm()
        }) { SelectionContainer { Text(modal.message, style = MaterialTheme.typography.bodyMedium) } }
        is TrialModal.Choices -> TrialSheet(modal.title, events.dismiss) {
            modal.rows.forEachIndexed { i, label ->
                OutlinedButton(onClick = { events.dismiss(); modal.choose(i) }, modifier = Modifier.fillMaxWidth()) { Text(label) }
            }
        }
        null -> Unit
    }
}

/**
 * One hosted destination. It stays in composition while another destination is in front, so what the person typed in
 * it is still there when they come back; only the one in front is drawn, takes touch and is read out.
 */
@Composable
private fun Destination(which: TrialPage, page: TrialPage, host: @Composable () -> Unit) {
    val front = which == page
    Box(
        Modifier.fillMaxSize()
            .zIndex(if (front) 1f else 0f)
            .alpha(if (front) 1f else 0f)
            .then(if (front) Modifier else Modifier.clearAndSetSemantics {}),
    ) { host() }
}

/** The navigation bar: the five destinations, with the one in front marked. */
@Composable
private fun TrialNavigationBar(page: TrialPage, keyboard: SoftwareKeyboardController?, events: TrialActions) {
    NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
        TrialTab.entries.forEach { tab ->
            val target = when (tab) {
                TrialTab.Tasks -> TrialPage.Tasks
                TrialTab.Memory -> TrialPage.Memory
                TrialTab.Settings -> TrialPage.Settings
            }
            NavigationBarItem(
                selected = page == target,
                onClick = {
                    keyboard?.hide()
                    when (tab) {
                        TrialTab.Tasks -> events.home()
                        TrialTab.Memory -> events.memory()
                        TrialTab.Settings -> events.settings()
                    }
                },
                icon = { Icon(tab.icon, contentDescription = null) },
                label = { Text(tab.label) },
            )
        }
    }
}

/** The task list: one record per task the phone handed off, with the state the phone last confirmed. */
@Composable
private fun TasksPage(recent: List<TrialRecent>, status: String, onOpen: (String) -> Unit, modifier: Modifier) {
    LazyColumn(
        modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (status.isNotBlank()) item { TrialStatus(status) }
        if (recent.isEmpty()) {
            item { Text("还没有交办过任务。", style = MaterialTheme.typography.titleMedium) }
            item {
                Text(
                    "点右下角「新任务」写一条指令。不选手机来源时，任务直接交给 Windows；选择通知或日历，先预览确认再发送。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            item {
                Ledger {
                    recent.forEachIndexed { index, row ->
                        LedgerRow(
                            title = row.label,
                            state = row.state,
                            word = row.word,
                            facts = listOfNotNull(
                                "单号 " + row.id.take(8),
                                row.status.ifBlank { null },
                                row.checked.ifBlank { null }?.let { "上次核对 $it" },
                            ),
                            rule = index > 0,
                            modifier = Modifier.clickable { onOpen(row.id) },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun NewTaskPage(
    draft: String,
    notice: Boolean,
    calendar: Boolean,
    hours: Int,
    selectedTitles: Int,
    noticeStatus: String,
    calendarStatus: String,
    status: String,
    busy: Boolean,
    actions: TrialActions,
    modifier: Modifier,
) {
    Column(
        modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (status.isNotBlank()) TrialStatus(status)
        Text(
            "不选来源，任务直接交给 Windows；选择通知或日历，先预览确认再发送。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        TrialPanel {
            Text("手机来源", style = MaterialTheme.typography.titleMedium)
            Text("通知 · $noticeStatus", style = MaterialTheme.typography.bodyMedium)
            Text("日历 · $calendarStatus", style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = actions.sources, enabled = !busy) { Text("管理来源") }
        }
        Composer(draft, notice, calendar, hours, selectedTitles, busy, actions)
    }
}

@Composable
private fun SettingsPage(events: TrialActions, modifier: Modifier) {
    LazyColumn(
        modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Ledger {
                val rows = listOf(
                    Triple("手机资料来源", "决定哪些通知和日程可以交给电脑", events.sources),
                    Triple("Windows 配对", "把这部手机连到你的电脑", events.setup),
                    Triple("本机工具", "让电脑能用你手机上的日历、通知和文件", events.tools),
                    Triple("安装公钥登记", "生成这部手机专属的钥匙，交给电脑登记", events.installation),
                    Triple("权限管理", "看电脑能在手机上做什么，随时收回", events.policy),
                    Triple("本机提醒", "在这部手机上定提醒，到点会弹出来", events.reminder),
                    Triple("受控手机使用", "你点确认后，让电脑帮你点一下别的应用", events.phoneUse),
                )
                rows.forEachIndexed { index, (name, fact, open) ->
                    LinkRow(name, fact, index > 0, open)
                }
            }
        }
    }
}

/** A settings entry: what it is, what it holds, and that it opens. It carries no state line, because nothing here is a state. */
@Composable
private fun LinkRow(title: String, fact: String, rule: Boolean, open: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable { open() }) {
        if (rule) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, style = MaterialTheme.typography.bodyMedium)
                Text("打开", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
            Text(fact, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun TrialPanel(content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth(),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun TrialStatus(message: String) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.secondaryContainer,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(
            message,
            Modifier.padding(12.dp),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
    }
}

@Composable
private fun Composer(
    draft: String,
    notice: Boolean,
    calendar: Boolean,
    hours: Int,
    selectedTitles: Int,
    busy: Boolean,
    actions: TrialActions,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    TrialPanel {
        Text("交办内容", style = MaterialTheme.typography.titleMedium)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FilterChip(notice, { actions.notification(!notice) }, { Text("通知") }, enabled = !busy, modifier = Modifier.testTag("source-notification"))
            FilterChip(calendar, { actions.calendar(!calendar) }, { Text("日历") }, enabled = !busy, modifier = Modifier.testTag("source-calendar"))
            if (notice || calendar) listOf(1, 6, 24).forEach { value ->
                FilterChip(hours == value, { actions.hours(value) }, { Text("${value}h") }, enabled = !busy)
            }
        }
        if (notice) TextButton(onClick = { keyboard?.hide(); actions.pickTitles() }, enabled = !busy) {
            Text(if (selectedTitles == 0) "可选公开通知标题" else "已选 $selectedTitles 条公开通知标题")
        }
        OutlinedTextField(
            value = draft,
            onValueChange = { actions.draft(it.take(2000)) },
            enabled = !busy,
            minLines = 3,
            maxLines = 6,
            label = { Text("输入任务") },
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth().testTag("trial-task-input"),
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = actions.saveDraft, enabled = !busy) { Text("存草稿") }
            Button(
                onClick = { keyboard?.hide(); actions.preview() },
                enabled = !busy && draft.isNotBlank(),
                modifier = Modifier.weight(1f).testTag("preview-task"),
            ) {
                Text(if (notice || calendar) "预览本次数据" else "预览 Windows 交办")
            }
        }
    }
}

@Composable
private fun DetailPage(
    id: String,
    title: String,
    scope: String,
    status: String,
    live: JsonObject?,
    fields: List<SlipField>,
    scans: List<SlipScan>,
    phase: WorkState,
    phaseWord: String,
    busy: Boolean,
    followup: String,
    shareCounts: Boolean,
    replies: Map<String, String>,
    events: TrialActions,
    modifier: Modifier,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    LazyColumn(
        modifier,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (status.isNotBlank()) item { TrialStatus(status) }
        item {
            Slip(
                no = id.take(8),
                title = title.ifBlank { "任务" },
                fields = fields,
                log = scans,
                note = scope.ifBlank { null },
                state = phase,
                word = phaseWord,
            )
        }
        if (live != null) {
            for ((key, name) in listOf("result" to "手机数据答案", "routerResult" to "Router 答复", "report" to "工作报告")) {
                val value = live.string(key)
                if (value.isNotBlank()) item(key) {
                    TrialPanel {
                        Text(name, style = MaterialTheme.typography.titleMedium)
                        SelectionContainer { Text(value, style = MaterialTheme.typography.bodyLarge) }
                    }
                }
            }
            if (live.string("phase") == "ready") item {
                TrialPanel {
                    Text("继续交办给 Windows", style = MaterialTheme.typography.titleMedium)
                    Text("新指令单独授权。原始数据和本页答案不会随行。", style = MaterialTheme.typography.bodyMedium)
                    OutlinedTextField(
                        followup,
                        { events.followup(it.take(2000)) },
                        Modifier.fillMaxWidth(),
                        enabled = !busy,
                        maxLines = 4,
                        label = { Text("另行交办的指令") },
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(shareCounts, events.shareCounts, enabled = !busy)
                        Text("只附上两项记录数量：" + live.string("counts"))
                    }
                    Button(onClick = { keyboard?.hide(); events.forward() }, enabled = !busy && followup.isNotBlank()) { Text("预览后续指令") }
                }
            }
            for (work in (live["work"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().distinctBy(::trialWorkKey)) {
                val key = trialWorkKey(work)
                item("work:$key") {
                    TrialPanel {
                        Text(work.string("title"), style = MaterialTheme.typography.titleMedium)
                        Text(work.string("state") + "\n" + work.string("question"), style = MaterialTheme.typography.bodyMedium)
                        OutlinedTextField(
                            replies[key].orEmpty(),
                            { events.reply(key, it.take(2000)) },
                            Modifier.fillMaxWidth(),
                            enabled = !busy,
                            maxLines = 3,
                            label = { Text("回复或补充本工单") },
                        )
                        Button(
                            onClick = { keyboard?.hide(); events.sendReply(work) },
                            enabled = !busy && !replies[key].isNullOrBlank(),
                        ) { Text("回复本工单") }
                        OutlinedButton(onClick = { keyboard?.hide(); events.stopWork(work) }, enabled = !busy) { Text("停止这个 Worker") }
                    }
                }
            }
            (live["proposal"] as? JsonObject)?.let { proposal ->
                item {
                    TrialPanel {
                        Text("待确认的提议", style = MaterialTheme.typography.titleMedium)
                        Text(proposal.string("text"))
                        Button(onClick = { events.proposal(proposal, true) }, enabled = !busy) { Text("确认转交") }
                        OutlinedButton(onClick = { events.proposal(proposal, false) }, enabled = !busy) { Text("拒绝提议") }
                    }
                }
            }
            if (live.string("phase") == "reading" || live["turn"] != null) item {
                OutlinedButton(onClick = events.stop, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                    Text("停止本次读取／当前独占回合")
                }
            }
        }
    }
}
