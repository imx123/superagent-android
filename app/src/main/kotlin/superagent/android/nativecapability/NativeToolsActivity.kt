package superagent.android.nativecapability

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import superagent.android.phone.Ledger
import superagent.android.phone.LedgerRow
import superagent.android.phone.TrialActivity
import superagent.android.phone.TrialAlarm
import superagent.android.phone.TrialNote
import superagent.android.phone.TrialSection
import superagent.android.phone.TrialTheme
import superagent.android.phone.TrialTopBar
import superagent.android.phone.WorkState
import superagent.android.phoneuse.PhoneUseControlActivity

/**
 * The page of the native tools of this device, as a host that may live inside another page.
 *
 * The state of the page belongs to this host: it survives a change of the [active] flag and it
 * is gone only when the host leaves the composition. The host never assumes that it is an
 * Activity: it takes the context, the host Activity and the lifecycle it needs from the
 * composition, and it only reports the way back to whoever put it on the screen.
 *
 * The [active] flag says whether this page is the page in front.
 *
 * - It becomes true: the host does what the old onStart and onResume did. It takes the
 *   notification listener and it redraws every block of the page.
 * - It becomes false: the host does what the old onPause and onStop did. It gives the
 *   notification listener back.
 * - The host leaves the composition: the host does what the old onDestroy did.
 *
 * While the flag stays false the host takes no listener, redraws nothing and starts nothing,
 * and the state of the page and everything the person typed stay exactly as they were, so the
 * page is the same when it comes back to the front.
 */
@Composable
internal fun NativeToolsHost(onBack: () -> Unit, active: Boolean = true) {
    val context = LocalContext.current
    // The Activity of the host may be missing when the page is not put on one, so every use of
    // it below is written for a missing one.
    val hostActivity: Activity? = LocalActivity.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    // The way out is read at the moment it is used, so the page keeps its state while the page
    // around it is replaced.
    val leave by rememberUpdatedState(onBack)

    // The stores of this device. They live as long as the page lives.
    val store = remember(context) { NativeCapabilityStore(context) }
    val calendarStore = remember(context) { DeviceCalendarStore(context) }
    val resourceStore = remember(context) { SelectedResourceStore(context) }
    // The launcher opens another app, so it needs the Activity of the host. Without one the
    // page still draws, it only refuses to open an entry.
    val launcher = remember(hostActivity, store) {
        hostActivity?.let { HostCapabilityLauncher(it, store) }
    }

    // ------------------------------------------------------------- the state of the page

    /** The state of the white list of the external entries. */
    var hostEnabled by remember { mutableStateOf(false) }
    var hostStatus by remember { mutableStateOf("") }
    var hostMessage by remember { mutableStateOf("") }
    var hostEntries by remember { mutableStateOf(emptyList<HostEntry>()) }

    /** The state of the calendar. */
    var calendarRead by remember { mutableStateOf(false) }
    var calendarStatus by remember { mutableStateOf("") }
    var calendarSources by remember { mutableStateOf(emptyList<CalendarSource>()) }
    var calendarSelectedId by remember { mutableStateOf(0L) }
    var calendarResult by remember { mutableStateOf("") }

    /** The state of the notification listener. */
    var noticeEnabled by remember { mutableStateOf(false) }
    var noticeConnected by remember { mutableStateOf(false) }
    var noticeStatus by remember { mutableStateOf("") }
    var noticeDigest by remember { mutableStateOf(emptyList<NotificationDigest>()) }

    /** The state of the selected files and media. */
    var resourceStatus by remember { mutableStateOf("") }
    var resources by remember { mutableStateOf(emptyList<SelectedResource>()) }
    var resourcesWithoutGrant by remember { mutableStateOf(0) }

    /** The range of the calendar the person set. */
    var rangeStart by remember { mutableStateOf(0L) }
    var rangeEnd by remember { mutableStateOf(0L) }

    /**
     * Which page of this screen is in front: the list of the areas, one page for each area,
     * and a page of its own for every list the person chooses from. It is state of this page
     * alone, so a step never touches the [active] flag of the host.
     */
    var step by remember { mutableStateOf(NativeToolsStep.Home) }

    /** True while the app itself is in the foreground, the way the old screen saw it. */
    var resumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }

    /** The page is live when it is the page in front and the app is in the foreground. */
    val live = active && resumed

    /**
     * The live flag the listener reads when it answers, so an answer that arrives after the
     * page left the front draws nothing.
     */
    val liveState = remember { mutableStateOf(false) }

    // ------------------------------------------------------------- the actions of the page

    /** The way out of the page goes through the context, so the host may live in another page. */
    fun start(intent: Intent) {
        if (context !is Activity) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
    }

    fun renderHost() {
        hostEnabled = store.hostEntriesEnabled
        hostStatus = if (store.hostEntriesEnabled) {
            "外部入口：已启用。只有你点“打开”的条目才会启动，应用不在前台时不会启动。"
        } else {
            "外部入口：已关闭。点上面的按钮启用后，才能打开白名单条目。"
        }
        hostEntries = store.hostEntries()
    }

    fun toggleHost() {
        store.hostEntriesEnabled = !store.hostEntriesEnabled
        renderHost()
    }

    fun openHostEntry(entry: HostEntry) {
        val result = launcher?.launch(entry.id, live)
        hostMessage = when (result) {
            is HostLaunchResult.Launched -> "已打开：${result.label}"
            is HostLaunchResult.Refused -> "已拒绝（${result.reason}），没有启动任何应用。"
            is HostLaunchResult.Blocked -> "系统未启动（${result.reason}）。"
            null -> "无法打开：这一页没有宿主应用。"
        }
    }

    fun removeHostEntry(entry: HostEntry) {
        store.removeHostEntry(entry.id)
        renderHost()
    }

    /**
     * The step of the screen. A page of a choice returns to the page that opened it, an area
     * returns to the list of the areas, and the list itself leaves the screen.
     */
    fun previousStep() {
        val target = when (step) {
            NativeToolsStep.Home -> null
            NativeToolsStep.Host,
            NativeToolsStep.Calendar,
            NativeToolsStep.Notice,
            NativeToolsStep.Resources -> NativeToolsStep.Home
        }
        if (target == null) leave() else step = target
    }

    fun renderCalendarStatus() {
        val read = calendarStore.hasReadPermission()
        calendarRead = read
        calendarSelectedId = store.selectedCalendarId
        calendarStatus = "读取权限：${granted(read)} · " +
            "已选日历 ID：${store.selectedCalendarId.takeIf { it > 0L } ?: "未选择"}"
    }

    fun renderCalendars() {
        if (!calendarStore.hasReadPermission()) {
            calendarSources = emptyList()
            return
        }
        calendarSources = calendarStore.calendars()
    }

    fun selectCalendar(id: Long) {
        store.selectedCalendarId = id
        renderCalendarStatus()
        renderCalendars()
    }

    fun setRange(startOffsetDays: Int, endOffsetDays: Int) {
        val start = startOfToday() + startOffsetDays * DAY_MILLIS
        rangeStart = start
        rangeEnd = start + (endOffsetDays - startOffsetDays) * DAY_MILLIS
        calendarResult = "范围已设定：${formatMoment(rangeStart)} 至 ${formatMoment(rangeEnd)}"
    }

    fun setRangeFromNow(startOffsetDays: Int, endOffsetDays: Int) {
        val now = System.currentTimeMillis()
        rangeStart = now + startOffsetDays * DAY_MILLIS
        rangeEnd = now + endOffsetDays * DAY_MILLIS
        calendarResult = "范围已设定：${formatMoment(rangeStart)} 至 ${formatMoment(rangeEnd)}"
    }

    fun showCalendarEvents() {
        val calendarId = store.selectedCalendarId
        if (calendarId <= 0L) {
            calendarResult = "请先选定一个日历来源。"
            return
        }
        if (rangeEnd <= rangeStart) {
            calendarResult = "请先设定范围。"
            return
        }
        val rows = calendarStore.events(calendarId, rangeStart, rangeEnd, CalendarRules.MAX_ROWS)
        calendarResult = when {
            rows == null -> "无法读取：权限可能已被撤回，或日历来源已不存在。"
            rows.isEmpty() -> "该范围内没有事件。"
            else -> rows.joinToString("\n") { row ->
                "${formatMoment(row.startMillis)} – ${formatMoment(row.endMillis)}  ${row.title}"
            }
        }
    }

    fun openNotificationListenerSettings() {
        // The grant of the notification access is given by hand in the system settings. This
        // tap only opens that screen; the app can never grant itself the access.
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        try {
            start(intent)
        } catch (failure: Exception) {
            noticeStatus = "无法打开系统设置。"
        }
    }

    fun renderNotifications() {
        val enabled = notificationListenerEnabled(context)
        val selected = store.notificationPackages()
        val status = HostNotificationListenerState.status
        noticeEnabled = enabled
        noticeConnected = status == NotificationListenerStatus.CONNECTED
        noticeStatus = "系统授权：${granted(enabled)} · 服务状态：$status · 已选应用：${selected.size}"
        if (!enabled && selected.isNotEmpty()) {
            noticeStatus = noticeStatus + "\n授权已被撤回，本机摘要已清空。"
            if (HostNotificationListenerState.buffer.snapshot().isNotEmpty()) {
                HostNotificationListenerState.clear()
            }
        }
        noticeDigest = HostNotificationListenerState.buffer.snapshot()
    }

    fun renderResources() {
        val kept = resourceStore.keptResources()
        val withoutGrant = resourceStore.addressesWithoutGrant()
        resourcesWithoutGrant = withoutGrant.size
        resourceStatus = "已保留 ${kept.size} 个资源 · 授权已失效 ${withoutGrant.size} 个"
        resources = kept
    }

    /** The result of the picker of the platform, read the way the old result was read. */
    fun handlePickedResource(resultCode: Int, data: Intent?) {
        if (resultCode != Activity.RESULT_OK) {
            resourceStatus = "没有选择任何资源。"
            return
        }
        val uri = data?.data
        if (uri == null) {
            resourceStatus = "没有选择任何资源。"
            return
        }
        val flags = data.flags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        val refusal = resourceStore.rememberFromPicker(uri, flags)
        resourceStatus = refusal?.let { "未保留（$it）" } ?: "已保留该资源。"
        renderResources()
    }

    fun forgetResource(resource: SelectedResource) {
        resourceStore.forget(resource.uri)
        renderResources()
    }

    fun refreshAll() {
        renderHost()
        renderCalendarStatus()
        renderCalendars()
        renderNotifications()
        renderResources()
    }

    // ------------------------------------------------------------- the launchers of the platform

    /**
     * The permission of the calendar. The old request code of this screen asked for one
     * permission at a time, so one launcher asks for the reading and one for the writing, and
     * both redraw the calendar the same way the old result did.
     */
    val requestCalendarRead = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        renderCalendarStatus()
        renderCalendars()
    }

    /**
     * The two pickers of the system. The intent that leaves this screen is the intent the old
     * screen built, so the type and the list of the media types stay exactly the same; the
     * request code only decides which of the two results is read.
     */
    val pickDocument = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        handlePickedResource(result.resultCode, result.data)
    }

    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        handlePickedResource(result.resultCode, result.data)
    }

    fun openPicker(requestCode: Int, mimeTypes: Array<String>?) {
        // Only the picker of the platform is used. This app never touches a file path and never
        // asks for a broad storage permission.
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (mimeTypes == null) "*/*" else mimeTypes.first()
            mimeTypes?.let { putExtra(Intent.EXTRA_MIME_TYPES, it) }
        }
        try {
            if (requestCode == REQUEST_DOCUMENT) {
                pickDocument.launch(intent)
            } else {
                pickMedia.launch(intent)
            }
        } catch (failure: Exception) {
            resourceStatus = "无法打开系统选择器。"
        }
    }

    // ------------------------------------------------------------- the life of the page

    // The page follows the life of the app the way the old screen followed it in its onResume
    // and its onPause.
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> resumed = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP, Lifecycle.Event.ON_DESTROY -> resumed = false
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // The back gesture and the back button of the bar run the same step: a page of a choice
    // returns to the page that opened it, an area returns to the list of the areas, and the
    // list leaves the screen. The callback is only enabled while this page is in front.
    DisposableEffect(hostActivity, active) {
        val callback = object : OnBackPressedCallback(active) {
            override fun handleOnBackPressed() {
                previousStep()
            }
        }
        val dispatcher = (hostActivity as? ComponentActivity)?.onBackPressedDispatcher
        dispatcher?.addCallback(callback)
        onDispose { callback.remove() }
    }

    // The page takes the notification listener and redraws itself while it is the page in front,
    // and it gives the listener back as soon as it is not.
    DisposableEffect(live) {
        liveState.value = live
        var listener: AutoCloseable? = null
        if (live) {
            listener = HostNotificationListenerState.addListener {
                mainHandler.post { if (liveState.value) renderNotifications() }
            }
            refreshAll()
        }
        onDispose {
            liveState.value = false
            listener?.let { closeable -> runCatching { closeable.close() } }
        }
    }

    NativeToolsPage(
        step = step,
        openStep = { target -> step = target },
        host = HostView(
            enabled = hostEnabled,
            status = hostStatus,
            message = hostMessage,
            entries = hostEntries,
        ),
        calendar = CalendarView(
            read = calendarRead,
            status = calendarStatus,
            sources = calendarSources,
            selectedId = calendarSelectedId,
            result = calendarResult,
        ),
        notice = NoticeView(
            enabled = noticeEnabled,
            connected = noticeConnected,
            status = noticeStatus,
            digest = noticeDigest,
        ),
        resources = ResourceView(
            status = resourceStatus,
            resources = resources,
            withoutGrant = resourcesWithoutGrant,
        ),
        previousStep = { previousStep() },
        actions = NativeToolsActions(
            toggleHost = { toggleHost() },
            openHost = { entry -> openHostEntry(entry) },
            removeHost = { entry -> removeHostEntry(entry) },
            pickHostApp = { start(Intent(context, HostAppPickerActivity::class.java)) },
            pickHostLink = { start(Intent(context, HostLinkPickerActivity::class.java)) },
            requestRead = {
                requestCalendarRead.launch(Manifest.permission.READ_CALENDAR)
            },
            refreshCalendars = { renderCalendars() },
            openCalendarPicker = { start(Intent(context, CalendarPickerActivity::class.java)) },
            selectCalendar = { id -> selectCalendar(id) },
            setRange = { from, to -> setRange(from, to) },
            setRangeFromNow = { from, to -> setRangeFromNow(from, to) },
            showEvents = { showCalendarEvents() },
            openNotificationSettings = { openNotificationListenerSettings() },
            openAppPicker = { start(Intent(context, NotificationAppPickerActivity::class.java)) },
            clearDigest = {
                HostNotificationListenerState.clear()
                renderNotifications()
            },
            pickDocument = { openPicker(REQUEST_DOCUMENT, null) },
            pickMedia = { openPicker(REQUEST_MEDIA, arrayOf("image/*", "video/*", "audio/*")) },
            forgetResource = { resource -> forgetResource(resource) },
            openPhoneUse = { start(Intent(context, PhoneUseControlActivity::class.java)) },
        ),
    )
}

/**
 * The screen of the native tools of this device.
 *
 * The screen is not exported, it declares no intent filter and it reads nothing from the
 * intent that opens it, so everything on it comes from the taps of the person who holds the
 * phone. The model of this device never opens this screen and never starts an authorization
 * flow: a grant, a selection and a start are all taps.
 *
 * The screen shows calendar titles, notification digests and the metadata of selected files, so
 * the release build protects the window from a screenshot. The base class of the trial pages
 * takes that flag on itself, so the debug build never sets it and the acceptance screenshots of
 * the test build stay readable.
 *
 * The page itself is [NativeToolsHost], so it may also be put inside another page. This activity
 * is only the thin shell around it: it opens the host and it closes itself when the host asks
 * for the way back.
 */
class NativeToolsActivity : TrialActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            TrialTheme {
                NativeToolsHost(onBack = { finish() })
            }
        }
    }
}

/**
 * The pages of this screen: the list of the areas, one page for each area, and a page of its
 * own for every list the person chooses from.
 */
private enum class NativeToolsStep {
    Home,
    Host,
    Calendar,
    Notice,
    Resources,
}

/** What the white list section shows. */
private data class HostView(
    val enabled: Boolean,
    val status: String,
    val message: String,
    val entries: List<HostEntry>,
)

/** What the calendar section shows. */
private data class CalendarView(
    val read: Boolean,
    val status: String,
    val sources: List<CalendarSource>,
    val selectedId: Long,
    val result: String,
)

/** What the notification section shows. */
private data class NoticeView(
    val enabled: Boolean,
    val connected: Boolean,
    val status: String,
    val digest: List<NotificationDigest>,
)

/** What the resource section shows. */
private data class ResourceView(
    val status: String,
    val resources: List<SelectedResource>,
    val withoutGrant: Int,
)

/** What a tap on this page does. */
private class NativeToolsActions(
    val toggleHost: () -> Unit,
    val openHost: (HostEntry) -> Unit,
    val removeHost: (HostEntry) -> Unit,
    val pickHostApp: () -> Unit,
    val pickHostLink: () -> Unit,
    val requestRead: () -> Unit,
    val refreshCalendars: () -> Unit,
    val openCalendarPicker: () -> Unit,
    val selectCalendar: (Long) -> Unit,
    val setRange: (Int, Int) -> Unit,
    val setRangeFromNow: (Int, Int) -> Unit,
    val showEvents: () -> Unit,
    val openNotificationSettings: () -> Unit,
    val openAppPicker: () -> Unit,
    val clearDigest: () -> Unit,
    val pickDocument: () -> Unit,
    val pickMedia: () -> Unit,
    val forgetResource: (SelectedResource) -> Unit,
    val openPhoneUse: () -> Unit,
)

/**
 * The pages of the native tools of this device.
 *
 * The first page is the list of the areas. Every area is a page of its own, and every list the
 * person chooses from is a page of its own as well, so a choice is never squeezed beside the
 * thing it changes. A step is state of this screen alone: the [active] flag of the host is not
 * touched by it.
 */
@Composable
private fun NativeToolsPage(
    step: NativeToolsStep,
    openStep: (NativeToolsStep) -> Unit,
    host: HostView,
    calendar: CalendarView,
    notice: NoticeView,
    resources: ResourceView,
    previousStep: () -> Unit,
    actions: NativeToolsActions,
) {
    when (step) {
        NativeToolsStep.Home -> HomePage(openStep, actions, previousStep)
        NativeToolsStep.Host -> HostPage(host, actions, previousStep)
        NativeToolsStep.Calendar -> CalendarPage(calendar, actions, previousStep)
        NativeToolsStep.Notice -> NoticePage(notice, actions, previousStep)
        NativeToolsStep.Resources -> ResourcePage(resources, actions, previousStep)
    }
}

/** One page of this screen: the bar that carries its name and the way back, and the sheet below it. */
@Composable
private fun NativeToolsScaffold(
    title: String,
    previousStep: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { TrialTopBar(title, previousStep) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            content = content,
        )
    }
}

/**
 * An entry of a list of entries: what it is, what it holds, and that it opens.
 *
 * It carries no state line, because nothing here is a state.
 */
@Composable
private fun EntryRow(title: String, note: String, rule: Boolean, open: () -> Unit) {
    Column(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open() }) {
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
            Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** The first page: one entry for each area of the native tools of this device. */
@Composable
private fun HomePage(
    openStep: (NativeToolsStep) -> Unit,
    actions: NativeToolsActions,
    previousStep: () -> Unit,
) {
    NativeToolsScaffold("本机工具", previousStep) {
        TrialNote(
            "这一页只做你点下的动作。授权、选择和打开都由你手动完成，" +
                "模型不会替你打开授权流程，也不会向外部发送任何信息。",
        )
        Ledger {
            EntryRow("外部入口", "允许打开你选定的应用与链接", true) { openStep(NativeToolsStep.Host) }
            EntryRow("日历", "查看你选定日历里的事件", true) { openStep(NativeToolsStep.Calendar) }
            EntryRow("通知", "查看你选定应用的通知", true) { openStep(NativeToolsStep.Notice) }
            EntryRow("文件与媒体", "用系统选择器选文件并管理", true) {
                openStep(NativeToolsStep.Resources)
            }
            // This tap only opens the screen of the phone use of this device. The accessibility
            // service itself is turned on by the user in the system settings, and the allows of
            // the clicks are given on that screen: nothing here grants anything and nothing here
            // is ever opened by a model.
            EntryRow(
                "受控手机使用",
                "由你在系统设置里亲手开启无障碍服务，并逐个允许精确控件的点击。模型不能自己开启，也不能替你点。",
                true,
            ) { actions.openPhoneUse() }
        }
    }
}

/** The white list of the external entries: what is on it and what may be added to it. */
@Composable
private fun HostPage(host: HostView, actions: NativeToolsActions, previousStep: () -> Unit) {
    NativeToolsScaffold("外部入口", previousStep) {
        TrialSection(
            title = "外部入口（白名单）",
            state = if (host.enabled) WorkState.Live else WorkState.Stopped,
            word = if (host.enabled) "外部入口已启用" else "外部入口已关闭",
        ) {
            TrialNote(host.status)
            OutlinedButton(
                onClick = actions.toggleHost,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text("启用 / 关闭外部入口")
            }
            if (host.message.isNotBlank()) TrialNote(host.message)
            if (host.entries.isEmpty()) {
                TrialNote("白名单为空。")
            } else {
                TrialNote("点条目本身即打开该入口；移除要先点一次「从白名单移除」，再点一次确认。")
                Ledger {
                    host.entries.forEach { entry ->
                        var armed by remember(entry.id) { mutableStateOf(false) }
                        LedgerRow(
                            title = entry.label,
                            state = WorkState.Live,
                            word = "在白名单上",
                            facts = listOf(entry.packageName ?: entry.httpsUrl.orEmpty()),
                            modifier = Modifier.heightIn(min = 48.dp).clickable { actions.openHost(entry) },
                        ) {
                            TextButton(
                                onClick = {
                                    if (armed) actions.removeHost(entry) else armed = true
                                },
                                modifier = Modifier.heightIn(min = 48.dp),
                            ) { Text(if (armed) "确认从白名单移除" else "从白名单移除") }
                        }
                    }
                }
            }
        }
        Ledger {
            EntryRow("从本机应用中选择入口", "列出本机应用，选定后加入白名单。", true) {
                actions.pickHostApp()
            }
            EntryRow("显示可添加的官方文档链接", "只有精确的 https 地址可以成为入口。", true) {
                actions.pickHostLink()
            }
        }
    }
}

/** The calendar: the permissions it has, the range it shows and the new event it writes. */
@Composable
private fun CalendarPage(calendar: CalendarView, actions: NativeToolsActions, previousStep: () -> Unit) {
    NativeToolsScaffold("日历", previousStep) {
        TrialSection(
            title = "日历",
            state = if (calendar.read) WorkState.Live else WorkState.Flag,
            word = if (calendar.read) "读取权限已授予" else "未授予读取权限",
        ) {
            TrialNote(calendar.status)
            if (!calendar.read) {
                OutlinedButton(
                    onClick = actions.requestRead,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                ) {
                    Text("允许读取所选日历")
                }
            }
            Ledger {
                EntryRow("选择日历", "从本机日历里选一个。", true) {
                    actions.openCalendarPicker()
                }
            }
            OutlinedButton(
                onClick = actions.refreshCalendars,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text("刷新日历来源")
            }
            TrialNote("选择要查看的时间范围：")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { actions.setRange(0, 1) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("今天") }
                OutlinedButton(
                    onClick = { actions.setRangeFromNow(0, 7) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("未来 7 天") }
                OutlinedButton(
                    onClick = { actions.setRangeFromNow(-30, 0) },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("过去 30 天") }
            }
            OutlinedButton(
                onClick = actions.showEvents,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text("查看所选日历的该范围（最多 50 条）")
            }
            if (calendar.result.isNotBlank()) TrialNote(calendar.result)
        }
    }
}

/** The notification listener: what the system granted and what the digest holds. */
@Composable
private fun NoticePage(notice: NoticeView, actions: NativeToolsActions, previousStep: () -> Unit) {
    NativeToolsScaffold("通知", previousStep) {
        NoticeSection(notice, actions)
    }
}

/** What the notification listener shows. */
@Composable
private fun NoticeSection(notice: NoticeView, actions: NativeToolsActions) {
    val state = when {
        !notice.enabled -> WorkState.Flag
        !notice.connected -> WorkState.Waiting
        else -> WorkState.Live
    }
    val word = when {
        !notice.enabled -> "未授予通知使用权"
        !notice.connected -> "有权限，监听尚未连接"
        else -> "系统监听已连接"
    }
    TrialSection(title = "通知监听", state = state, word = word) {
        TrialNote(notice.status)
        if (!notice.enabled) {
            OutlinedButton(
                onClick = actions.openNotificationSettings,
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) {
                Text("打开系统的通知使用权设置")
            }
        }
        OutlinedButton(
            onClick = actions.openAppPicker,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text("选择通知应用（支持搜索应用名或包名）")
        }
        OutlinedButton(
            onClick = actions.clearDigest,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text("清空本机摘要")
        }
        if (notice.digest.isEmpty()) {
            TrialNote("暂无摘要。服务未连接或所选应用没有通知。")
        } else {
            Ledger {
                notice.digest.forEach { digest ->
                    LedgerRow(
                        title = digest.packageName,
                        state = WorkState.Live,
                        word = "本机摘要",
                        facts = listOf(
                            formatMoment(digest.postedAtMillis),
                            if (digest.hasText) "有文本" else "无文本",
                        ),
                    )
                }
            }
        }
    }
}

/** The documents and the media the person picked with the picker of the platform. */
@Composable
private fun ResourcePage(resources: ResourceView, actions: NativeToolsActions, previousStep: () -> Unit) {
    NativeToolsScaffold("文件与媒体", previousStep) {
        ResourceSection(resources, actions)
    }
}

/** What the picked documents and media show. */
@Composable
private fun ResourceSection(resources: ResourceView, actions: NativeToolsActions) {
    val state = when {
        resources.resources.isEmpty() -> WorkState.Unconfirmed
        resources.withoutGrant > 0 -> WorkState.Flag
        else -> WorkState.Live
    }
    val word = when {
        resources.resources.isEmpty() -> "还没有选定任何资源"
        resources.withoutGrant > 0 -> "有资源的授权已失效"
        else -> "已保留 ${resources.resources.size} 个资源"
    }
    TrialSection(title = "文件与媒体", state = state, word = word) {
        TrialNote(resources.status)
        OutlinedButton(
            onClick = actions.pickDocument,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text("用系统选择器选择文档")
        }
        OutlinedButton(
            onClick = actions.pickMedia,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) {
            Text("用系统选择器选择媒体")
        }
        if (resources.resources.isEmpty()) {
            TrialNote("还没有选定任何文档或媒体。")
        } else {
            Ledger {
                resources.resources.forEach { resource ->
                    val lost = resource.displayName == null
                    var armed by remember(resource.uri) { mutableStateOf(false) }
                    LedgerRow(
                        title = resource.displayName ?: resource.uri,
                        state = if (lost) WorkState.Flag else WorkState.Live,
                        word = if (lost) "授权已失效" else "已保留",
                        facts = if (lost) {
                            listOf(resource.uri, "授权已失效，需要重新选择。")
                        } else {
                            listOf(
                                "类型 ${resource.mimeType ?: "未知"} · 大小 ${resource.sizeBytes ?: -1L} 字节",
                                resource.uri,
                            )
                        },
                    ) {
                        TextButton(
                            onClick = {
                                if (armed) actions.forgetResource(resource) else armed = true
                            },
                            modifier = Modifier.heightIn(min = 48.dp),
                        ) {
                            Text(if (armed) "确认移除并归还授权" else "移除并归还授权")
                        }
                    }
                }
            }
        }
    }
}

/** True when the person gave the notification access to this app in the system settings. */
private fun notificationListenerEnabled(context: Context): Boolean = runCatching {
    val listener = ComponentName(context, HostNotificationListenerService::class.java)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
        context.getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(listener) == true
    } else {
        Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
            .split(':').any { ComponentName.unflattenFromString(it) == listener }
    }
}.getOrDefault(false)

private fun granted(value: Boolean): String = if (value) "已授予" else "缺失"

private fun startOfToday(): Long = Calendar.getInstance().apply {
    set(Calendar.HOUR_OF_DAY, 0)
    set(Calendar.MINUTE, 0)
    set(Calendar.SECOND, 0)
    set(Calendar.MILLISECOND, 0)
}.timeInMillis

/** The moment on this page, in the format the old page used. */
private fun formatMoment(millis: Long): String =
    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))

private const val REQUEST_CALENDAR = 41
private const val REQUEST_DOCUMENT = 42
private const val REQUEST_MEDIA = 43
private const val DAY_MILLIS = 24L * 60 * 60 * 1000
