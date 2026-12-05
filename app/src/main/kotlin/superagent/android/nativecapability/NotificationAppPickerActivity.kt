package superagent.android.nativecapability

import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import superagent.android.phone.StateMark
import superagent.android.phone.TrialActivity
import superagent.android.phone.TrialSheet
import superagent.android.phone.TrialTheme
import superagent.android.phone.WorkState

/** The full launcher-visible catalog stays on the device and cannot grant itself permission. */
class NotificationAppPickerActivity : TrialActivity() {
    private val store by lazy { NativeCapabilityStore(this) }
    private val grants by lazy { NoticeGrants(this) }
    private val live get() = intent.getBooleanExtra("externalSource", false)
    private var recipient: String? = null
    private var message by mutableStateOf("")
    private var refresh by mutableIntStateOf(0)
    private var selected by mutableStateOf(emptySet<String>())
    private var sourceModes by mutableStateOf(emptyMap<String, NoticeMode>())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            TrialTheme {
                var catalog by remember { mutableStateOf<List<NotificationApp>?>(null) }
                LaunchedEffect(refresh) {
                    catalog = withContext(Dispatchers.IO) { applicationContext.notificationAppCatalog() }
                }
                NotificationAppPicker(
                    catalog = catalog,
                    selected = selected,
                    sourceModes = sourceModes,
                    live = live,
                    message = message,
                    onBack = ::finish,
                    onChange = ::change,
                    onMode = ::changeMode,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        recipient = if (live) grants.scope() else null
        sourceModes = if (live) grants.modes(recipient) else emptyMap()
        selected = if (live) sourceModes.keys else store.notificationPackages()
        message = if (live && recipient == null) "请先配对 Windows，再选择主动通知来源。" else ""
        refresh++
    }

    private fun changeMode(app: NotificationApp, mode: NoticeMode) {
        if (mode != NoticeMode.Off && (!app.eligible || app.packageName !in selected && selected.size >= 8)) {
            message = "最多授权 8 个可用应用。"
            return
        }
        if ((sourceModes[app.packageName] ?: NoticeMode.Off) == mode) return
        val saved = grants.change(recipient, app.packageName, mode)
        sourceModes = grants.modes(recipient)
        selected = sourceModes.keys
        message = if (saved) "" else "未保存。请检查配对和系统通知授权，重新打开页面。"
    }

    private fun change(app: NotificationApp, checked: Boolean) {
        val current = store.notificationPackages()
        val next = updateNotificationSelection(current, app, checked)
        if (next != current) {
            store.setNotificationPackages(next)
            HostNotificationListenerState.clear()
        }
        selected = next
    }
}

@Composable
private fun SourceModeMenu(app: NotificationApp, selected: NoticeMode, change: (NotificationApp, NoticeMode) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var confirmation by remember { mutableStateOf<NoticeMode?>(null) }
    val supported = noticeModeForSdk(Build.VERSION.SDK_INT, NoticeMode.Full)
    Box {
        TextButton(onClick = { open = true }) { Text(selected.intersect(supported).caption) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            NoticeMode.entries.filter { it <= supported && (app.eligible || it == NoticeMode.Off) }.forEach { mode ->
                DropdownMenuItem(text = { Text(mode.caption) }, onClick = {
                    open = false
                    if (mode > selected && mode >= NoticeMode.Title) confirmation = mode else change(app, mode)
                })
            }
        }
    }
    confirmation?.let { mode ->
        TrialSheet(
            title = "允许自动发送${mode.caption}？",
            dismiss = { confirmation = null },
            actionLabel = "允许",
            action = { confirmation = null; change(app, mode) },
        ) {
            Text("${app.label}（${app.packageName}）发布的新通知，符合公开和敏感过滤条件时，可能把${mode.caption}发送到当前配对的 Windows，并进入订阅指定的会话。通知已发送后不能撤回。")
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NotificationAppPicker(
    catalog: List<NotificationApp>?,
    selected: Set<String>,
    sourceModes: Map<String, NoticeMode>,
    live: Boolean,
    message: String,
    onBack: () -> Unit,
    onChange: (NotificationApp, Boolean) -> Unit,
    onMode: (NotificationApp, NoticeMode) -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    val rows = remember(catalog, selected, search) {
        notificationAppRows(catalog.orEmpty(), selected, search)
    }
    val overLimit = selected.size > 8
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { SourceTopBar(if (live) "主动通知来源" else "通知应用", onBack) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                if (live) "默认关闭。在 Windows 订阅选择这部手机和对应包名。开启公开标题或正文后，系统允许公开的内容可能自动发送到 Windows 并进入订阅会话，已发出的内容不能收回。实际发送范围取两端较严格的一项。" else "完整应用列表保留在本机。确认发送前，你会看到本次所选应用。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (live && noticeModeForSdk(Build.VERSION.SDK_INT, NoticeMode.Full) == NoticeMode.Metadata) {
                Text("Android 11 及更早版本只发应用和时间，不读取通知标题或正文。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (message.isNotEmpty()) Text(message, color = MaterialTheme.colorScheme.error)
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("搜索应用名或包名") },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                trailingIcon = {
                    if (search.isNotEmpty()) TextButton(onClick = { search = "" }) { Text("清除") }
                },
            )
            StateMark(
                if (overLimit) WorkState.Flag else WorkState.Live,
                if (catalog == null) "正在读取可选应用"
                else if (overLimit) "已选 ${selected.size} 个，超过每次 8 个的上限"
                else "已选 ${selected.size} 个 · ${rows.size} 个结果",
            )
            if (overLimit) {
                Text(
                    "每次发送最多 8 个 App，请先取消多余的选择。",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodyMedium,
                )
            }
            if (catalog == null) {
                CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
            } else if (rows.isEmpty()) {
                Text("没有找到匹配的应用。", Modifier.padding(vertical = 16.dp))
            } else {
                Surface(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 4.dp),
                    ) {
                        items(rows, key = { it.packageName }) { app ->
                            val checked = app.packageName in selected
                            Row(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp)
                                    .then(if (live) Modifier else Modifier.toggleable(checked, role = Role.Checkbox) { onChange(app, it) })
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                if (!live) Checkbox(checked = checked, onCheckedChange = null)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(app.label, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        if (app.eligible) app.packageName else "当前不可用，可取消此选择",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (app.eligible) MaterialTheme.colorScheme.onSurfaceVariant
                                        else MaterialTheme.colorScheme.error,
                                    )
                                }
                                if (live) SourceModeMenu(app, sourceModes[app.packageName] ?: NoticeMode.Off, onMode)
                            }
                        }
                    }
                }
            }
        }
    }
}
