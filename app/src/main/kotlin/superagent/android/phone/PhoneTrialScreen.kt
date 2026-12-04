package superagent.android.phone

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive

internal data class TrialRecent(val id: String, val label: String, val status: String)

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
    val setup: () -> Unit,
    val open: (String) -> Unit,
    val home: () -> Unit,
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

@Composable
internal fun PhoneTrialScreen(
    id: String?,
    title: String?,
    scope: String?,
    recent: List<TrialRecent>,
    route: String,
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
    followup: String,
    shareCounts: Boolean,
    replies: Map<String, String>,
    events: TrialActions,
) {
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val coroutine = rememberCoroutineScope()
    val keyboard = LocalSoftwareKeyboardController.current
    BackHandler(drawer.isOpen) { coroutine.launch { drawer.close() } }
    fun closeThen(action: () -> Unit) {
        keyboard?.hide()
        coroutine.launch { drawer.close(); action() }
    }

    ModalNavigationDrawer(
        drawerState = drawer,
        gesturesEnabled = !busy && modal == null,
        drawerContent = {
            ModalDrawerSheet(modifier = Modifier.widthIn(max = 340.dp)) {
                LazyColumn(Modifier.fillMaxHeight(), contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    item {
                        Text("Superagent", style = MaterialTheme.typography.headlineSmall)
                        Text("任务与设置", style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.height(8.dp))
                        Button(onClick = { closeThen(events.home) }, modifier = Modifier.fillMaxWidth()) { Text("新任务") }
                    }
                    item { HorizontalDivider(Modifier.padding(vertical = 8.dp)); Text("最近任务", style = MaterialTheme.typography.titleSmall) }
                    if (recent.isEmpty()) item { Text("还没有发送任务。可以先试一条纯文字指令。") }
                    items(recent, key = { it.id }) { row ->
                        NavigationDrawerItem(
                            label = {
                                Column {
                                    Text(row.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(row.status.ifBlank { "待核对 · " + row.id.take(8) },
                                        style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            },
                            selected = id == row.id, onClick = { closeThen { events.open(row.id) } },
                        )
                    }
                    item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
                    item { NavigationDrawerItem(label = { Text("通知与日历") }, selected = false, onClick = { closeThen(events.sources) }) }
                    item { NavigationDrawerItem(label = { Text("Windows 配对 / 网络") }, selected = false, onClick = { closeThen(events.setup) }) }
                }
            }
        },
    ) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).imePadding(), contentAlignment = Alignment.TopCenter) {
                Column(Modifier.widthIn(max = 760.dp).fillMaxSize().padding(horizontal = 14.dp)) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        FilledTonalButton(onClick = { keyboard?.hide(); coroutine.launch { drawer.open() } }) { Text("任务") }
                        Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
                            modifier = Modifier.weight(1f), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
                            Column(Modifier.padding(horizontal = 13.dp, vertical = 8.dp)) {
                                Text(if (id == null) "Superagent" else "任务详情", style = MaterialTheme.typography.titleMedium)
                                Text(route, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (id != null) TextButton(onClick = events.refresh, enabled = !busy) { Text("刷新") }
                    }
                    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (id == null) {
                        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(vertical = 10.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            item {
                                if (route == "Windows 未配对") {
                                    FilledTonalButton(onClick = events.setup) { Text("配对 Windows") }
                                }
                                Text("今天交办什么？", style = MaterialTheme.typography.headlineMedium)
                                Spacer(Modifier.height(4.dp))
                                Text("不选来源，任务直接交给 Windows；选择通知或日历，先预览确认再发送。",
                                    style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            item {
                                TrialPanel {
                                    Text("手机来源", style = MaterialTheme.typography.titleMedium)
                                    Text("通知 · $noticeStatus", style = MaterialTheme.typography.bodyMedium)
                                    Text("日历 · $calendarStatus", style = MaterialTheme.typography.bodyMedium)
                                    TextButton(onClick = events.sources, enabled = !busy) { Text("管理来源") }
                                }
                            }
                            if (status.isNotBlank()) item { TrialStatus(status) }
                            if (recent.isNotEmpty()) {
                                item { Text("最近任务", style = MaterialTheme.typography.titleMedium) }
                                items(recent.take(3), key = { it.id }) { row ->
                                    OutlinedCard(onClick = { events.open(row.id) }, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                                        Column(Modifier.padding(14.dp)) {
                                            Text(row.label, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            Text(row.status.ifBlank { "待核对 · " + row.id.take(8) },
                                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                    }
                                }
                            }
                        }
                        Composer(draft, notice, calendar, hours, selectedTitles, busy, events)
                    } else {
                        DetailBody(id, title.orEmpty(), scope.orEmpty(), status, live, busy, followup, shareCounts, replies, events,
                            Modifier.weight(1f))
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

@Composable
private fun TrialPanel(content: @Composable ColumnScope.() -> Unit) {
    Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface,
        modifier = Modifier.fillMaxWidth(), border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)) {
        Column(Modifier.padding(15.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun TrialStatus(message: String) {
    Surface(shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
        Text(message, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

@Composable
private fun Composer(
    draft: String, notice: Boolean, calendar: Boolean, hours: Int, selectedTitles: Int, busy: Boolean, actions: TrialActions,
) {
    val keyboard = LocalSoftwareKeyboardController.current
    TrialPanel {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
            FilterChip(notice, { actions.notification(!notice) }, { Text("通知") }, enabled = !busy, modifier = Modifier.testTag("source-notification"))
            FilterChip(calendar, { actions.calendar(!calendar) }, { Text("日历") }, enabled = !busy, modifier = Modifier.testTag("source-calendar"))
            if (notice || calendar) listOf(1, 6, 24).forEach { value ->
                FilterChip(hours == value, { actions.hours(value) }, { Text("${value}h") }, enabled = !busy)
            }
        }
        if (notice) TextButton(onClick = { keyboard?.hide(); actions.pickTitles() }, enabled = !busy) {
            Text(if (selectedTitles == 0) "可选公开通知标题" else "已选 $selectedTitles 条公开通知标题")
        }
        OutlinedTextField(value = draft, onValueChange = { actions.draft(it.take(2000)) }, enabled = !busy, minLines = 1, maxLines = 3,
            label = { Text("输入任务") }, shape = MaterialTheme.shapes.large,
            modifier = Modifier.fillMaxWidth().testTag("trial-task-input"))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = actions.saveDraft, enabled = !busy) { Text("存草稿") }
            Button(onClick = { keyboard?.hide(); actions.preview() }, enabled = !busy && draft.isNotBlank(),
                modifier = Modifier.weight(1f).testTag("preview-task")) {
                Text(if (notice || calendar) "预览本次数据" else "预览 Windows 交办")
            }
        }
    }
    Spacer(Modifier.height(7.dp))
}

@Composable
private fun DetailBody(
    id: String, title: String, scope: String, status: String, live: JsonObject?, busy: Boolean,
    followup: String, shareCounts: Boolean, replies: Map<String, String>, events: TrialActions, modifier: Modifier,
) {
    var expanded by remember(id) { mutableStateOf(false) }
    val keyboard = LocalSoftwareKeyboardController.current
    LazyColumn(modifier.fillMaxWidth(), contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item {
            Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
                Surface(shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.primaryContainer,
                    modifier = Modifier.fillMaxWidth(.88f)) {
                    Column(Modifier.padding(15.dp)) {
                        Text("我 · " + id.take(8), style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer)
                        Text(title, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onPrimaryContainer)
                    }
                }
            }
        }
        item {
            TrialPanel {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("任务进度", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "收起范围" else "查看范围") }
                }
                if (status.isNotBlank()) TrialStatus(status)
                if (expanded) SelectionContainer { Text("任务编号：$id\n$scope", style = MaterialTheme.typography.bodySmall) }
                if (live != null && live.string("routerState").isNotBlank()) {
                    Text("Windows · " + listOf("routerState", "project", "ticket").map(live::string).filter(String::isNotBlank).joinToString(" / "))
                }
            }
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
                    OutlinedTextField(followup, { events.followup(it.take(2000)) }, Modifier.fillMaxWidth(), enabled = !busy, maxLines = 4,
                        label = { Text("另行交办的指令") })
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(shareCounts, events.shareCounts, enabled = !busy)
                        Text("只附上两项记录数量：" + live.string("counts"))
                    }
                    Button(onClick = { keyboard?.hide(); events.forward() }, enabled = !busy && followup.isNotBlank()) { Text("预览后续指令") }
                }
            }
            if (live["workFinished"]?.jsonPrimitive?.booleanOrNull == true) item {
                TrialStatus("主控已记录工单结束；以报告和实际状态为准。")
            }
            for (work in (live["work"] as? JsonArray).orEmpty().filterIsInstance<JsonObject>().distinctBy(::trialWorkKey)) {
                val key = trialWorkKey(work)
                item("work:$key") {
                    TrialPanel {
                        Text(work.string("title"), style = MaterialTheme.typography.titleMedium)
                        Text(work.string("state") + "\n" + work.string("question"), style = MaterialTheme.typography.bodyMedium)
                        OutlinedTextField(replies[key].orEmpty(), { events.reply(key, it.take(2000)) }, Modifier.fillMaxWidth(),
                            enabled = !busy, maxLines = 3, label = { Text("回复或补充本工单") })
                        Button(onClick = { keyboard?.hide(); events.sendReply(work) }, enabled = !busy && !replies[key].isNullOrBlank()) { Text("回复本工单") }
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
                OutlinedButton(onClick = events.stop, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("停止本次读取／当前独占回合") }
            }
        }
    }
}
