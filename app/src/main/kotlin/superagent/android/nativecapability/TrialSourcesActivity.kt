package superagent.android.nativecapability

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import superagent.android.phone.PhoneSources
import superagent.android.phone.TrialActivity
import superagent.android.phone.TrialTheme

/** Settings only. This screen neither reads event contents nor sends data to the control plane. */
class TrialSourcesActivity : TrialActivity() {
    private val phone by lazy { PhoneSources(applicationContext) }
    private val calendar by lazy { DeviceCalendarStore(applicationContext) }
    private var notificationStatus by mutableStateOf("")
    private var notificationCount by mutableIntStateOf(0)
    private var hasCalendarRead by mutableStateOf(false)
    private var calendarChoices by mutableStateOf<List<CalendarSource>?>(null)
    private var calendarId by mutableLongStateOf(0L)
    private var calendarRefresh by mutableIntStateOf(0)
    private var error by mutableStateOf("")
    private var listener: AutoCloseable? = null
    private var resumed = false

    private val requestCalendar = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshCalendar()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            TrialTheme {
                LaunchedEffect(calendarRefresh) {
                    calendarChoices = if (hasCalendarRead) {
                        withContext(Dispatchers.IO) { calendar.calendars() }
                    } else null
                }
                SourcesPage(
                    notificationStatus = notificationStatus,
                    notificationCount = notificationCount,
                    hasCalendarRead = hasCalendarRead,
                    calendarChoices = calendarChoices,
                    calendarId = calendarId,
                    error = error,
                    onBack = ::finish,
                    onNotificationSettings = ::openNotificationSettings,
                    onPicker = { startActivity(Intent(this, NotificationAppPickerActivity::class.java)) },
                    onReadCalendar = { requestCalendar.launch(Manifest.permission.READ_CALENDAR) },
                    onCalendar = ::chooseCalendar,
                    onTools = { startActivity(Intent(this, NativeToolsActivity::class.java)) },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        listener = HostNotificationListenerState.addListener {
            runOnUiThread { if (resumed) refreshNotifications() }
        }
        refreshNotifications()
        refreshCalendar()
    }

    override fun onPause() {
        resumed = false
        listener?.close()
        listener = null
        super.onPause()
    }

    private fun openNotificationSettings() {
        error = ""
        runCatching { startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }
            .onFailure { error = "无法打开系统通知设置，请从手机系统设置手动进入。" }
    }

    private fun refreshNotifications() {
        notificationCount = phone.choices.notificationPackages().size
        notificationStatus = when {
            !phone.listenerAllowed() -> "未授予通知使用权"
            HostNotificationListenerState.status != NotificationListenerStatus.CONNECTED -> "有权限，监听尚未连接"
            else -> "系统监听已连接"
        }
    }

    private fun refreshCalendar() {
        hasCalendarRead = calendar.hasReadPermission()
        if (!hasCalendarRead) calendarChoices = null
        calendarId = phone.choices.selectedCalendarId
        calendarRefresh++
    }

    private fun chooseCalendar(id: Long) {
        error = ""
        if (id > 0 && (calendarChoices.orEmpty().none { it.id == id } || !calendar.readableCalendar(id))) {
            error = "此日历已无法读取，请检查系统权限并重新选择。"
            refreshCalendar()
            return
        }
        phone.choices.selectedCalendarId = id
        calendarId = id
    }
}

@Composable
internal fun SourcePageHeader(title: String, onBack: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextButton(onClick = onBack) { Text("返回") }
        Text(title, style = MaterialTheme.typography.titleLarge)
    }
}

@Composable
private fun SourcesPage(
    notificationStatus: String,
    notificationCount: Int,
    hasCalendarRead: Boolean,
    calendarChoices: List<CalendarSource>?,
    calendarId: Long,
    error: String,
    onBack: () -> Unit,
    onNotificationSettings: () -> Unit,
    onPicker: () -> Unit,
    onReadCalendar: () -> Unit,
    onCalendar: (Long) -> Unit,
    onTools: () -> Unit,
) {
    Surface(color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
                .verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            SourcePageHeader("手机资料来源", onBack)
            Text(
                "这里设置可用范围。每次任务还要单独勾选并确认发送预览。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SourceSection("通知", notificationStatus) {
                Text("已选 $notificationCount 个应用。通知默认只用应用和时间。")
                FilledTonalButton(onClick = onPicker, modifier = Modifier.fillMaxWidth()) { Text("选择通知应用") }
                OutlinedButton(onClick = onNotificationSettings, modifier = Modifier.fillMaxWidth()) {
                    Text("打开系统通知使用权设置")
                }
            }
            SourceSection("日历", if (hasCalendarRead) "系统已授予读取权限" else "未授予日历读取权限") {
                if (!hasCalendarRead) {
                    Text("只申请读取权限，不会写入或发送日历邀请。")
                    FilledTonalButton(onClick = onReadCalendar) { Text("允许读取日历") }
                } else if (calendarChoices == null) {
                    Text("正在读取日历列表")
                } else {
                    if (calendarChoices.isEmpty()) Text("系统没有提供可选的日历。")
                    if (calendarId > 0 && calendarChoices.none { it.id == calendarId }) {
                        Text("原选定日历不可用，请重新选择或清除原选择。",
                            color = MaterialTheme.colorScheme.error)
                    }
                    Column(Modifier.selectableGroup()) {
                        calendarChoices.forEach { source ->
                            val selected = calendarId == source.id
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 52.dp)
                                    .selectable(selected, role = Role.RadioButton) { onCalendar(source.id) }
                                    .padding(vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                RadioButton(selected = selected, onClick = null)
                                Text(source.displayName.ifBlank { "日历 #${source.id}" })
                            }
                        }
                    }
                }
                if (calendarId > 0) TextButton(onClick = { onCalendar(0) }) { Text("取消选定日历") }
            }
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onTools) { Text("其他本机工具") }
        }
    }
}

@Composable
private fun SourceSection(title: String, status: String, content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface, MaterialTheme.shapes.large)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleMedium)
        Text(
            status,
            Modifier.background(MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.shapes.extraLarge)
                .padding(horizontal = 10.dp, vertical = 5.dp),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSecondaryContainer,
        )
        content()
    }
}
