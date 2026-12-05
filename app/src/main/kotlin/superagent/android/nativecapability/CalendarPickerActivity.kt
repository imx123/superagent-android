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
import androidx.compose.runtime.mutableLongStateOf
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

/**
 * The calendars of this device, one of which the person selects.
 *
 * The page is opened by the sources page and by the calendar page of the native tools, and both
 * of them read the same choice of [NativeCapabilityStore]. The data path of this device sends
 * one calendar only, so the choice stays single: checking another calendar replaces the one that
 * was checked, and unchecking the checked calendar clears the choice.
 */
class CalendarPickerActivity : TrialActivity() {
    private val store by lazy { NativeCapabilityStore(this) }
    private val calendars by lazy { DeviceCalendarStore(this) }
    private var refresh by mutableIntStateOf(0)
    private var selectedId by mutableLongStateOf(0L)
    private var error by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            TrialTheme {
                var sources by remember { mutableStateOf<List<CalendarSource>?>(null) }
                var read by remember { mutableStateOf(false) }
                LaunchedEffect(refresh) {
                    read = calendars.hasReadPermission()
                    sources = if (read) withContext(Dispatchers.IO) { calendars.calendars() } else null
                }
                CalendarPicker(
                    read = read,
                    sources = sources,
                    selectedId = selectedId,
                    error = error,
                    onBack = ::finish,
                    onChange = ::change,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        selectedId = store.selectedCalendarId
        refresh++
    }

    /**
     * One tap is one choice. A calendar that is gone or that may not be read any more is never
     * stored silently: the page says so and reads the list again.
     */
    private fun change(id: Long, checked: Boolean) {
        error = ""
        if (!checked) {
            store.selectedCalendarId = 0L
            selectedId = 0L
            return
        }
        if (calendars.calendars().none { it.id == id } || !calendars.readableCalendar(id)) {
            error = "此日历已无法读取，请检查系统权限并重新选择。"
            refresh++
            return
        }
        store.selectedCalendarId = id
        selectedId = id
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CalendarPicker(
    read: Boolean,
    sources: List<CalendarSource>?,
    selectedId: Long,
    error: String,
    onBack: () -> Unit,
    onChange: (Long, Boolean) -> Unit,
) {
    var search by rememberSaveable { mutableStateOf("") }
    val rows = remember(sources, search) {
        sources.orEmpty().filter { source ->
            val word = search.trim()
            word.isEmpty() ||
                source.displayName.contains(word, ignoreCase = true) ||
                source.id.toString().contains(word)
        }
    }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { SourceTopBar("选择日历", onBack) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "一次只能选一个日历。勾选另一个会替换当前勾选，取消勾选即清除选择。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                modifier = Modifier.fillMaxWidth(),
                label = { Text("搜索日历名称或 ID") },
                singleLine = true,
                enabled = read && sources != null,
                shape = MaterialTheme.shapes.medium,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                trailingIcon = {
                    if (search.isNotEmpty()) TextButton(onClick = { search = "" }) { Text("清除") }
                },
            )
            StateMark(
                if (!read) WorkState.Flag else WorkState.Live,
                when {
                    !read -> "未授予读取权限"
                    sources == null -> "正在读取日历来源"
                    else -> "已选 " + (if (selectedId > 0L) 1 else 0) + " 个 · " + rows.size + " 个结果"
                },
            )
            if (error.isNotBlank()) {
                Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
            }
            when {
                !read -> Text("没有读取权限，无法列出日历来源。", Modifier.padding(vertical = 16.dp))
                sources == null -> CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally))
                sources.isEmpty() -> Text("本机没有可用的日历来源。", Modifier.padding(vertical = 16.dp))
                rows.isEmpty() -> Text("没有找到匹配的日历。", Modifier.padding(vertical = 16.dp))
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
                        items(rows, key = { it.id }) { source ->
                            val checked = source.id == selectedId
                            Row(
                                modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp)
                                    .toggleable(checked, role = Role.Checkbox) { onChange(source.id, it) }
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Checkbox(checked = checked, onCheckedChange = null)
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        source.displayName.ifBlank { "日历 #" + source.id },
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    Text(
                                        "ID " + source.id + if (source.visible) "" else " · 在系统日历中不可见",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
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
