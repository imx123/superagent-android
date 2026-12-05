package superagent.android.nativecapability

import android.content.Context
import android.content.Intent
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

/** One app of this device that may become an entry of the white list. */
internal data class LaunchableApp(val label: String, val packageName: String, val className: String)

/**
 * The apps of this device that may become an entry of the white list.
 *
 * A check adds the app to the white list at once and an uncheck takes it off again, so the page
 * needs no button of its own and no confirmation.
 */
class HostAppPickerActivity : TrialActivity() {
    private val store by lazy { NativeCapabilityStore(this) }
    private var refresh by mutableIntStateOf(0)
    private var checked by mutableStateOf(emptySet<String>())
    private var message by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            TrialTheme {
                var catalog by remember { mutableStateOf<List<LaunchableApp>?>(null) }
                LaunchedEffect(refresh) {
                    catalog = withContext(Dispatchers.IO) { launchableApps(applicationContext) }
                }
                val rows = remember(catalog, checked) {
                    val apps = catalog.orEmpty().map { app ->
                        HostPickerRow(
                            id = "app:" + app.packageName + "/" + app.className,
                            title = app.label,
                            note = app.packageName,
                            entry = HostEntry(
                                id = "app:" + app.packageName + "/" + app.className,
                                label = app.label,
                                kind = HostEntryKind.APP_COMPONENT,
                                packageName = app.packageName,
                                className = app.className,
                            ),
                            gone = false,
                        )
                    }
                    // An entry that is on the white list but no longer in the catalog stays
                    // visible, so the person can still take it off the list here.
                    val known = apps.map { it.id }.toSet()
                    val kept = store.hostEntries()
                        .filter { it.kind == HostEntryKind.APP_COMPONENT && it.id !in known }
                        .map { entry ->
                            HostPickerRow(
                                id = entry.id,
                                title = entry.label,
                                note = entry.packageName.orEmpty(),
                                entry = entry,
                                gone = true,
                            )
                        }
                    apps + kept
                }
                HostPickerPage(
                    title = "从本机应用中选择入口",
                    note = "选择一个应用作为入口。系统设置、选择器与本应用不会出现。",
                    searchLabel = "搜索应用名或包名",
                    loading = catalog == null,
                    rows = rows,
                    checked = checked,
                    message = message,
                    onBack = ::finish,
                    onChange = ::change,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        checked = store.hostEntries().map { it.id }.toSet()
        refresh++
    }

    private fun change(row: HostPickerRow, nowChecked: Boolean) {
        message = if (nowChecked) {
            val refusal = store.addHostEntry(row.entry, packageName)
            refusal?.let { "未添加（" + it + "）" } ?: "已加入白名单：" + row.entry.label
        } else {
            store.removeHostEntry(row.id)
            "已从白名单移除：" + row.entry.label
        }
        checked = store.hostEntries().map { it.id }.toSet()
    }
}

/** The official document links that may become an entry of the white list. */
class HostLinkPickerActivity : TrialActivity() {
    private val store by lazy { NativeCapabilityStore(this) }
    private var checked by mutableStateOf(emptySet<String>())
    private var message by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            TrialTheme {
                val rows = remember {
                    HostIntentPolicy.DEFAULT_HTTPS_LINKS.map { entry ->
                        HostPickerRow(
                            id = entry.id,
                            title = entry.label,
                            note = entry.httpsUrl.orEmpty(),
                            entry = entry,
                            gone = false,
                        )
                    }
                }
                HostPickerPage(
                    title = "显示可添加的官方文档链接",
                    note = "只有下列精确的 https 地址可以成为入口。",
                    searchLabel = "搜索链接名称或地址",
                    loading = false,
                    rows = rows,
                    checked = checked,
                    message = message,
                    onBack = ::finish,
                    onChange = ::change,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        checked = store.hostEntries().map { it.id }.toSet()
    }

    private fun change(row: HostPickerRow, nowChecked: Boolean) {
        message = if (nowChecked) {
            val refusal = store.addHostEntry(row.entry, packageName)
            refusal?.let { "未添加（" + it + "）" } ?: "已加入白名单：" + row.entry.label
        } else {
            store.removeHostEntry(row.id)
            "已从白名单移除：" + row.entry.label
        }
        checked = store.hostEntries().map { it.id }.toSet()
    }
}

/** One row of a picker of the white list: the entry it stands for and what it says about it. */
internal data class HostPickerRow(
    val id: String,
    val title: String,
    val note: String,
    val entry: HostEntry,
    val gone: Boolean,
)

/** The shape every picker of the white list has: a search box and rows that carry a checkbox. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun HostPickerPage(
    title: String,
    note: String,
    searchLabel: String,
    loading: Boolean,
    rows: List<HostPickerRow>,
    checked: Set<String>,
    message: String,
    onBack: () -> Unit,
    onChange: (HostPickerRow, Boolean) -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    val shown = remember(rows, search) {
        val word = search.trim()
        if (word.isEmpty()) rows
        else rows.filter { it.title.contains(word, ignoreCase = true) || it.note.contains(word, ignoreCase = true) }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { SourceTopBar(title, onBack) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(note, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text(searchLabel) },
                singleLine = true,
                shape = MaterialTheme.shapes.medium,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                trailingIcon = {
                    if (search.isNotEmpty()) TextButton(onClick = { search = "" }) { Text("清除") }
                },
            )
            StateMark(
                WorkState.Live,
                if (loading) "正在读取可选项" else "已选 " + checked.size + " 个 · " + shown.size + " 个结果",
            )
            if (message.isNotBlank()) {
                Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            when {
                loading -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                shown.isEmpty() -> Text("没有找到匹配的条目。", Modifier.padding(vertical = 16.dp))
                else -> Surface(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    LazyColumn(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(vertical = 4.dp),
                    ) {
                        items(shown, key = { it.id }) { row ->
                            val isChecked = row.id in checked
                            Row(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp)
                                    .toggleable(isChecked, role = Role.Checkbox) { onChange(row, it) }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Checkbox(checked = isChecked, onCheckedChange = null)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(row.title, style = MaterialTheme.typography.titleSmall)
                                    Text(
                                        if (row.gone) row.note + " · 已不在可选列表，可取消此选择" else row.note,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (row.gone) MaterialTheme.colorScheme.error
                                        else MaterialTheme.colorScheme.onSurfaceVariant,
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

/** The apps of this device that may become an entry of the white list. */
internal fun launchableApps(context: Context): List<LaunchableApp> {
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val resolved = runCatching { context.packageManager.queryIntentActivities(intent, 0) }.getOrNull().orEmpty()
    return resolved.asSequence()
        .mapNotNull { info ->
            val packageName = info.activityInfo?.packageName ?: return@mapNotNull null
            val className = info.activityInfo?.name ?: return@mapNotNull null
            if (packageName == context.packageName) return@mapNotNull null
            if (packageName in HostIntentPolicy.SYSTEM_PACKAGES) return@mapNotNull null
            if (HostIntentPolicy.looksLikeResolver(className)) return@mapNotNull null
            LaunchableApp(
                label = runCatching { info.loadLabel(context.packageManager).toString() }.getOrDefault(packageName),
                packageName = packageName,
                className = className,
            )
        }
        .distinctBy { it.packageName + it.className }
        .sortedBy { it.label }
        .take(MAX_APPS)
        .toList()
}

private const val MAX_APPS = 30
