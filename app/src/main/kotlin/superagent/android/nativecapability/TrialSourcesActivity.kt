package superagent.android.nativecapability

import android.Manifest
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import superagent.android.phone.PhoneSources
import superagent.android.phone.StateMark
import superagent.android.phone.TrialActivity
import superagent.android.phone.TrialTheme
import superagent.android.phone.WorkState

/** Settings only. This screen neither reads event contents nor sends data to the control plane. */
class TrialSourcesActivity : TrialActivity() {
    private val phone by lazy { PhoneSources(applicationContext) }
    private val calendar by lazy { DeviceCalendarStore(applicationContext) }
    private var notificationStatus by mutableStateOf("")
    private var notificationState by mutableStateOf(WorkState.Unconfirmed)
    private var notificationAllowed by mutableStateOf(false)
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
                    notificationState = notificationState,
                    notificationAllowed = notificationAllowed,
                    notificationCount = notificationCount,
                    hasCalendarRead = hasCalendarRead,
                    calendarChoices = calendarChoices,
                    calendarId = calendarId,
                    error = error,
                    onBack = ::finish,
                    onNotificationSettings = ::openNotificationSettings,
                    onPicker = { startActivity(Intent(this, NotificationAppPickerActivity::class.java)) },
                    onLivePicker = { startActivity(Intent(this, NotificationAppPickerActivity::class.java).putExtra("externalSource", true)) },
                    onReadCalendar = { requestCalendar.launch(Manifest.permission.READ_CALENDAR) },
                    onCalendar = ::chooseCalendar,
                    onCalendarPicker = {
                        startActivity(Intent(this, CalendarPickerActivity::class.java))
                    },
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
        val allowed = phone.listenerAllowed()
        notificationAllowed = allowed
        val connected = HostNotificationListenerState.status == NotificationListenerStatus.CONNECTED
        notificationStatus = when {
            !allowed -> "未授予通知使用权"
            !connected -> "有权限，监听尚未连接"
            else -> "系统监听已连接"
        }
        notificationState = when {
            !allowed -> WorkState.Flag
            !connected -> WorkState.Waiting
            else -> WorkState.Live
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SourceTopBar(title: String, onBack: () -> Unit) {
    TopAppBar(
        title = { Text(title, style = MaterialTheme.typography.titleLarge) },
        navigationIcon = {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
            }
        },
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SourcesPage(
    notificationStatus: String,
    notificationState: WorkState,
    notificationAllowed: Boolean,
    notificationCount: Int,
    hasCalendarRead: Boolean,
    calendarChoices: List<CalendarSource>?,
    calendarId: Long,
    error: String,
    onBack: () -> Unit,
    onNotificationSettings: () -> Unit,
    onPicker: () -> Unit,
    onLivePicker: () -> Unit,
    onReadCalendar: () -> Unit,
    onCalendar: (Long) -> Unit,
    onCalendarPicker: () -> Unit,
    onTools: () -> Unit,
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { SourceTopBar("手机资料来源", onBack) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(
                "手工附加的资料每次单独确认。主动通知来源需另外授权，默认关闭。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            SourceSection("通知", notificationState, notificationStatus) {
                Text("已选 $notificationCount 个应用。通知默认只用应用和时间。", style = MaterialTheme.typography.bodyMedium)
                FilledTonalButton(onClick = onPicker, modifier = Modifier.fillMaxWidth()) { Text("选择通知应用") }
                OutlinedButton(onClick = onLivePicker, modifier = Modifier.fillMaxWidth()) { Text("管理主动通知来源") }
                if (!notificationAllowed) {
                    OutlinedButton(onClick = onNotificationSettings, modifier = Modifier.fillMaxWidth()) {
                        Text("打开系统通知使用权设置")
                    }
                }
            }
            SourceSection(
                "日历",
                if (hasCalendarRead) WorkState.Live else WorkState.Flag,
                if (hasCalendarRead) "系统已授予读取权限" else "未授予日历读取权限",
            ) {
                if (!hasCalendarRead) {
                    Text("只申请读取权限，不会写入或发送日历邀请。", style = MaterialTheme.typography.bodyMedium)
                    FilledTonalButton(onClick = onReadCalendar) { Text("允许读取日历") }
                } else if (calendarChoices == null) {
                    Text("正在读取日历列表", style = MaterialTheme.typography.bodyMedium)
                } else {
                    if (calendarChoices.isEmpty()) Text("系统没有提供可选的日历。", style = MaterialTheme.typography.bodyMedium)
                    if (calendarId > 0 && calendarChoices.none { it.id == calendarId }) {
                        Text(
                            "原选定日历不可用，请重新选择或清除原选择。",
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                }
                SourceEntryRow("选择日历", "从本机日历里选一个，只能选一个。") {
                    onCalendarPicker()
                }
                if (calendarId > 0) TextButton(onClick = { onCalendar(0) }) { Text("取消选定日历") }
            }
            if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
            TextButton(onClick = onTools) { Text("其他本机工具") }
        }
    }
}

/** One entry that opens a page of its own: what it is, what it holds, and that it opens. */
@Composable
private fun SourceEntryRow(title: String, note: String, open: () -> Unit) {
    Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open() }) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Column(Modifier.padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, style = MaterialTheme.typography.bodyMedium)
                Text("打开", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
            Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** One source's settings: what it is, the state the system actually reports for it, and what can be done about it. */
@Composable
private fun SourceSection(
    title: String,
    state: WorkState,
    status: String,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                StateMark(state, status)
            }
            content()
        }
    }
}
