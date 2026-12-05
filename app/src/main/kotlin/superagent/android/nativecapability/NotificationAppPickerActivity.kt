package superagent.android.nativecapability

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
                    live = live,
                    message = message,
                    onBack = ::finish,
                    onChange = ::change,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        recipient = if (live) grants.scope() else null
        selected = if (live) grants.selected(recipient) else store.notificationPackages()
        message = if (live && recipient == null) "请先配对 Windows，再选择主动通知来源。" else ""
        refresh++
    }

    private fun change(app: NotificationApp, checked: Boolean) {
        if (live) {
            if (checked && (!app.eligible || selected.size >= 8)) { message = "每次最多授权 8 个可用应用。"; return }
            val saved = grants.change(recipient, app.packageName, checked)
            selected = grants.selected(recipient)
            message = if (saved) "" else "未保存。请检查配对和系统通知授权，重新打开页面。"
            return
        }
        val current = store.notificationPackages()
        val next = updateNotificationSelection(current, app, checked)
        if (next != current) {
            store.setNotificationPackages(next)
            HostNotificationListenerState.clear()
        }
        selected = next
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NotificationAppPicker(
    catalog: List<NotificationApp>?,
    selected: Set<String>,
    live: Boolean,
    message: String,
    onBack: () -> Unit,
    onChange: (NotificationApp, Boolean) -> Unit,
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
                if (live) "勾选即允许把此应用今后的通知自动发到当前配对的 Windows，供控制面订阅。只发应用包名、时间和去重编号，不发标题或正文。请在 Windows 订阅里选择这部手机和对应包名。取消勾选就停止；已发出的事件不能收回。" else "完整应用列表保留在本机。确认发送前，你会看到本次所选应用。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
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
                                    .toggleable(checked, role = Role.Checkbox) { onChange(app, it) }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Checkbox(checked = checked, onCheckedChange = null)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(app.label, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        if (app.eligible) app.packageName else "当前不可用，可取消此选择",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (app.eligible) MaterialTheme.colorScheme.onSurfaceVariant
                                        else MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
