package superagent.android.nativecapability

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import superagent.android.BuildConfig
import superagent.android.phoneuse.PhoneUseControlActivity

/**
 * The screen of the native tools of this device.
 *
 * The screen is not exported, it declares no intent filter and it reads nothing from the
 * intent that opens it, so everything on it comes from the taps of the person who holds the
 * phone. The model of this device never opens this screen and never starts an authorization
 * flow: a grant, a selection and a start are all taps.
 *
 * The screen shows calendar titles, notification digests and the metadata of selected files, so
 * the release build protects the window from a screenshot. The debug build never sets the flag,
 * so the acceptance screenshots of the test build stay readable.
 */
class NativeToolsActivity : Activity() {

    private val store by lazy { NativeCapabilityStore(this) }
    private val calendarStore by lazy { DeviceCalendarStore(this) }
    private val resourceStore by lazy { SelectedResourceStore(this) }
    private val launcher by lazy { HostCapabilityLauncher(this, store) }

    private lateinit var column: LinearLayout
    private lateinit var hostStatus: TextView
    private lateinit var hostList: LinearLayout
    private lateinit var hostPicker: LinearLayout
    private lateinit var calendarStatus: TextView
    private lateinit var calendarList: LinearLayout
    private lateinit var calendarResult: TextView
    private lateinit var eventTitle: EditText
    private lateinit var eventStart: EditText
    private lateinit var eventEnd: EditText
    private lateinit var eventStatus: TextView
    private lateinit var notificationStatus: TextView
    private lateinit var notificationList: LinearLayout
    private lateinit var notificationDigest: TextView
    private lateinit var resourceStatus: TextView
    private lateinit var resourceList: LinearLayout

    private var resumed = false
    private var rangeStart = 0L
    private var rangeEnd = 0L
    private var eventDayOffset = 0
    private var notificationListener: AutoCloseable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.DEBUG) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        buildUi()
        refreshAll()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        notificationListener = HostNotificationListenerState.addListener {
            runOnUiThread { if (resumed) renderNotifications() }
        }
        refreshAll()
    }

    override fun onPause() {
        resumed = false
        notificationListener?.let { listener ->
            notificationListener = null
            runCatching { listener.close() }
        }
        super.onPause()
    }

    // ------------------------------------------------------------------ ui

    private fun buildUi() {
        val padding = dp(20)
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(column)
        })

        addHeading("本机工具")
        addNote(
            "这一页只做你点下的动作。授权、选择和打开都由你手动完成，" +
                "模型不会替你打开授权流程，也不会向外部发送任何信息。",
        )

        buildHostSection()
        buildCalendarSection()
        buildNotificationSection()
        buildResourceSection()
        buildPhoneUseSection()
    }

    /**
     * The entry of the trusted screen of the controlled phone use.
     *
     * This tap only opens the screen of the phone use of this device. The accessibility service
     * itself is turned on by the user in the system settings, and the allows of the clicks are
     * given on that screen: nothing here grants anything and nothing here is ever opened by a
     * model.
     */
    private fun buildPhoneUseSection() {
        addHeading("五、受控手机使用（无障碍）")
        addNote("由你在系统设置里亲手开启无障碍服务，并逐个允许精确控件的点击。模型不能自己开启，也不能替你点。")
        addButton("打开受控手机使用的设置与状态") {
            startActivity(Intent(this, PhoneUseControlActivity::class.java))
        }
    }

    private fun buildHostSection() {
        addHeading("一、外部入口（白名单）")
        hostStatus = addLabel("")
        addButton("启用 / 关闭外部入口") {
            store.hostEntriesEnabled = !store.hostEntriesEnabled
            renderHost()
        }
        hostList = addColumn()
        addButton("从本机应用中选择入口") { renderHostAppPicker() }
        addButton("显示可添加的官方文档链接") { renderHostLinkPicker() }
        hostPicker = addColumn()
    }

    private fun buildCalendarSection() {
        addHeading("二、日历（CalendarContract）")
        calendarStatus = addLabel("")
        addButton("请求日历读取与写入权限") { requestCalendarPermissions() }
        addButton("刷新日历来源") { renderCalendars() }
        calendarList = addColumn()
        addLabel("限时范围：")
        val ranges = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        ranges.addView(Button(this).apply {
            text = "今天"
            setOnClickListener { setRange(0, 1) }
        })
        ranges.addView(Button(this).apply {
            text = "未来 7 天"
            setOnClickListener { setRangeFromNow(0, 7) }
        })
        ranges.addView(Button(this).apply {
            text = "过去 30 天"
            setOnClickListener { setRangeFromNow(-30, 0) }
        })
        column.addView(ranges)
        addButton("查看所选日历的该范围（最多 50 条）") { showCalendarEvents() }
        calendarResult = addLabel("")

        addLabel("新建事件（只写入你选定的日历，不发送邀请）：")
        val days = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        days.addView(Button(this).apply {
            text = "今天"
            setOnClickListener { eventDayOffset = 0; eventStatus.text = "日期：今天" }
        })
        days.addView(Button(this).apply {
            text = "明天"
            setOnClickListener { eventDayOffset = 1; eventStatus.text = "日期：明天" }
        })
        column.addView(days)
        eventTitle = addField("事件标题")
        eventStart = addField("开始时间，HH:mm")
        eventEnd = addField("结束时间，HH:mm")
        addButton("确认新建事件") { confirmNewEvent() }
        eventStatus = addLabel("")
    }

    private fun buildNotificationSection() {
        addHeading("三、通知监听（NotificationListenerService）")
        notificationStatus = addLabel("")
        addButton("打开系统的通知使用权设置") { openNotificationListenerSettings() }
        addButton("刷新可选应用") { renderNotificationApps() }
        notificationList = addColumn()
        addButton("清空本机摘要") {
            HostNotificationListenerState.clear()
            renderNotifications()
        }
        notificationDigest = addLabel("")
    }

    private fun buildResourceSection() {
        addHeading("四、文件与媒体（系统选择器）")
        resourceStatus = addLabel("")
        addButton("用系统选择器选择文档") { openPicker(REQUEST_DOCUMENT, null) }
        addButton("用系统选择器选择媒体") {
            openPicker(REQUEST_MEDIA, arrayOf("image/*", "video/*", "audio/*"))
        }
        resourceList = addColumn()
    }

    // ------------------------------------------------------------- actions

    private fun refreshAll() {
        renderHost()
        renderCalendarStatus()
        renderCalendars()
        renderNotifications()
        renderResources()
    }

    private fun renderHost() {
        hostStatus.text = if (store.hostEntriesEnabled) {
            "外部入口：已启用。只有你点“打开”的条目才会启动，应用不在前台时不会启动。"
        } else {
            "外部入口：已关闭。点上面的按钮启用后，才能打开白名单条目。"
        }
        hostList.removeAllViews()
        val entries = store.hostEntries()
        if (entries.isEmpty()) {
            hostList.addView(noteView("白名单为空。"))
            return
        }
        entries.forEach { entry ->
            hostList.addView(TextView(this).apply {
                text = "${entry.label}\n${entry.packageName ?: entry.httpsUrl}"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            })
            hostList.addView(Button(this).apply {
                text = "打开"
                setOnClickListener { openHostEntry(entry) }
            })
            hostList.addView(Button(this).apply {
                text = "从白名单移除"
                setOnClickListener {
                    store.removeHostEntry(entry.id)
                    renderHost()
                }
            })
        }
    }

    private fun openHostEntry(entry: HostEntry) {
        val result = launcher.launch(entry.id, resumed)
        hostStatus.text = when (result) {
            is HostLaunchResult.Launched -> "已打开：${result.label}"
            is HostLaunchResult.Refused -> "已拒绝（${result.reason}），没有启动任何应用。"
            is HostLaunchResult.Blocked -> "系统未启动（${result.reason}）。"
        }
    }

    private fun renderHostAppPicker() {
        hostPicker.removeAllViews()
        hostPicker.addView(noteView("选择一个应用作为入口。系统设置、选择器与本应用不会出现。"))
        launchableApps().forEach { app ->
            hostPicker.addView(Button(this).apply {
                text = "选定 ${app.label}"
                setOnClickListener {
                    val entry = HostEntry(
                        id = "app:${app.packageName}/${app.className}",
                        label = app.label,
                        kind = HostEntryKind.APP_COMPONENT,
                        packageName = app.packageName,
                        className = app.className,
                    )
                    val refusal = store.addHostEntry(entry, packageName)
                    hostStatus.text = refusal?.let { "未添加（$it）" } ?: "已加入白名单：${app.label}"
                    renderHost()
                }
            })
        }
    }

    private fun renderHostLinkPicker() {
        hostPicker.removeAllViews()
        hostPicker.addView(noteView("只有下列精确的 https 地址可以成为入口。"))
        HostIntentPolicy.DEFAULT_HTTPS_LINKS.forEach { entry ->
            hostPicker.addView(Button(this).apply {
                text = "选定 ${entry.label}"
                setOnClickListener {
                    val refusal = store.addHostEntry(entry, packageName)
                    hostStatus.text = refusal?.let { "未添加（$it）" } ?: "已加入白名单：${entry.label}"
                    renderHost()
                }
            })
        }
    }

    private fun requestCalendarPermissions() {
        // The request only happens on this tap. Nothing requests a permission on its own.
        requestPermissions(
            arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR),
            REQUEST_CALENDAR,
        )
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CALENDAR) {
            renderCalendarStatus()
            renderCalendars()
        }
    }

    private fun renderCalendarStatus() {
        calendarStatus.text = "读取权限：${granted(calendarStore.hasReadPermission())} · " +
            "写入权限：${granted(calendarStore.hasWritePermission())} · " +
            "已选日历 ID：${store.selectedCalendarId.takeIf { it > 0L } ?: "未选择"}"
    }

    private fun renderCalendars() {
        calendarList.removeAllViews()
        if (!calendarStore.hasReadPermission()) {
            calendarList.addView(noteView("没有读取权限，无法列出日历来源。"))
            return
        }
        val calendars = calendarStore.calendars()
        if (calendars.isEmpty()) {
            calendarList.addView(noteView("本机没有可用的日历来源。"))
            return
        }
        calendars.forEach { source ->
            calendarList.addView(Button(this).apply {
                val mark = if (source.id == store.selectedCalendarId) "（已选）" else ""
                text = "选定 ${source.displayName} · ID ${source.id}$mark"
                setOnClickListener {
                    store.selectedCalendarId = source.id
                    renderCalendarStatus()
                    renderCalendars()
                }
            })
        }
    }

    private fun setRange(startOffsetDays: Int, endOffsetDays: Int) {
        val start = startOfToday() + startOffsetDays * DAY_MILLIS
        rangeStart = start
        rangeEnd = start + (endOffsetDays - startOffsetDays) * DAY_MILLIS
        calendarResult.text = "范围已设定：${formatTime(rangeStart)} 至 ${formatTime(rangeEnd)}"
    }

    private fun setRangeFromNow(startOffsetDays: Int, endOffsetDays: Int) {
        val now = System.currentTimeMillis()
        rangeStart = now + startOffsetDays * DAY_MILLIS
        rangeEnd = now + endOffsetDays * DAY_MILLIS
        calendarResult.text = "范围已设定：${formatTime(rangeStart)} 至 ${formatTime(rangeEnd)}"
    }

    private fun showCalendarEvents() {
        val calendarId = store.selectedCalendarId
        if (calendarId <= 0L) {
            calendarResult.text = "请先选定一个日历来源。"
            return
        }
        if (rangeEnd <= rangeStart) {
            calendarResult.text = "请先设定范围。"
            return
        }
        val rows = calendarStore.events(calendarId, rangeStart, rangeEnd, CalendarRules.MAX_ROWS)
        calendarResult.text = when {
            rows == null -> "无法读取：权限可能已被撤回，或日历来源已不存在。"
            rows.isEmpty() -> "该范围内没有事件。"
            else -> rows.joinToString("\n") { row ->
                "${formatTime(row.startMillis)} – ${formatTime(row.endMillis)}  ${row.title}"
            }
        }
    }

    private fun confirmNewEvent() {
        val calendarId = store.selectedCalendarId
        if (calendarId <= 0L) {
            eventStatus.text = "请先选定一个日历来源。"
            return
        }
        if (!calendarStore.hasWritePermission()) {
            eventStatus.text = "没有写入权限，无法新建事件。"
            return
        }
        val startMinute = parseMinuteOfDay(eventStart.text?.toString().orEmpty())
        val endMinute = parseMinuteOfDay(eventEnd.text?.toString().orEmpty())
        if (startMinute == null || endMinute == null) {
            eventStatus.text = "时间格式应为 HH:mm。"
            return
        }
        val dayStart = startOfToday() + eventDayOffset * DAY_MILLIS
        val draft = CalendarEventDraft(
            calendarId = calendarId,
            title = eventTitle.text?.toString().orEmpty().trim(),
            startMillis = dayStart + startMinute * 60_000L,
            endMillis = dayStart + endMinute * 60_000L,
            timeZoneId = java.util.TimeZone.getDefault().id,
        )
        val refusal = CalendarRules.eventRefusal(draft)
        if (refusal != null) {
            eventStatus.text = "未新建（$refusal）。"
            return
        }
        val id = calendarStore.insertEvent(draft)
        eventStatus.text = if (id == null) {
            "新建失败：权限可能已被撤回，或日历来源拒绝写入。"
        } else {
            "已新建事件，ID $id。标题：${draft.title}，${formatTime(draft.startMillis)} – ${formatTime(draft.endMillis)}"
        }
    }

    private fun openNotificationListenerSettings() {
        // The grant of the notification access is given by hand in the system settings. This
        // tap only opens that screen; the app can never grant itself the access.
        val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        try {
            startActivity(intent)
        } catch (failure: Exception) {
            notificationStatus.text = "无法打开系统设置。"
        }
    }

    private fun renderNotifications() {
        val enabled = notificationListenerEnabled()
        val selected = store.notificationPackages()
        val status = HostNotificationListenerState.status
        notificationStatus.text = "系统授权：${granted(enabled)} · 服务状态：$status · 已选应用：${selected.size}"
        if (!enabled && selected.isNotEmpty()) {
            notificationStatus.text = notificationStatus.text.toString() + "\n授权已被撤回，本机摘要已清空。"
            if (HostNotificationListenerState.buffer.snapshot().isNotEmpty()) {
                HostNotificationListenerState.clear()
            }
        }
        notificationDigest.text = HostNotificationListenerState.buffer.snapshot()
            .joinToString("\n") { digest ->
                "${digest.packageName} · ${formatTime(digest.postedAtMillis)} · " +
                    "${if (digest.hasText) "有文本" else "无文本"}"
            }
            .ifEmpty { "暂无摘要。服务未连接或所选应用没有通知。" }
    }

    private fun renderNotificationApps() {
        notificationList.removeAllViews()
        val selected = store.notificationPackages()
        launchableApps().forEach { app ->
            notificationList.addView(Button(this).apply {
                val chosen = app.packageName in selected
                text = if (chosen) "取消 ${app.label}" else "选定 ${app.label}"
                setOnClickListener {
                    val next = if (chosen) selected - app.packageName else selected + app.packageName
                    store.setNotificationPackages(next)
                    HostNotificationListenerState.clear()
                    renderNotificationApps()
                    renderNotifications()
                }
            })
        }
    }

    private fun notificationListenerEnabled(): Boolean = runCatching {
        val listener = ComponentName(this, HostNotificationListenerService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            getSystemService(NotificationManager::class.java)?.isNotificationListenerAccessGranted(listener) == true
        } else {
            Settings.Secure.getString(contentResolver, "enabled_notification_listeners").orEmpty()
                .split(':').any { ComponentName.unflattenFromString(it) == listener }
        }
    }.getOrDefault(false)

    private fun openPicker(requestCode: Int, mimeTypes: Array<String>?) {
        // Only the picker of the platform is used. This app never touches a file path and never
        // asks for a broad storage permission.
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = if (mimeTypes == null) "*/*" else mimeTypes.first()
            mimeTypes?.let { putExtra(Intent.EXTRA_MIME_TYPES, it) }
        }
        try {
            startActivityForResult(intent, requestCode)
        } catch (failure: Exception) {
            resourceStatus.text = "无法打开系统选择器。"
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_DOCUMENT && requestCode != REQUEST_MEDIA) return
        if (resultCode != RESULT_OK) {
            resourceStatus.text = "没有选择任何资源。"
            return
        }
        val uri = data?.data
        if (uri == null) {
            resourceStatus.text = "没有选择任何资源。"
            return
        }
        val flags = data.flags and
            (Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
        val refusal = resourceStore.rememberFromPicker(uri, flags)
        resourceStatus.text = refusal?.let { "未保留（$it）" } ?: "已保留该资源。"
        renderResources()
    }

    private fun renderResources() {
        val kept = resourceStore.keptResources()
        val withoutGrant = resourceStore.addressesWithoutGrant()
        resourceStatus.text = "已保留 ${kept.size} 个资源 · 授权已失效 ${withoutGrant.size} 个"
        resourceList.removeAllViews()
        if (kept.isEmpty()) {
            resourceList.addView(noteView("还没有选定任何文档或媒体。"))
            return
        }
        kept.forEach { resource ->
            resourceList.addView(TextView(this).apply {
                text = if (resource.displayName == null) {
                    "${resource.uri}\n授权已失效，需要重新选择。"
                } else {
                    "${resource.displayName}\n类型 ${resource.mimeType ?: "未知"} · " +
                        "大小 ${resource.sizeBytes ?: -1L} 字节\n${resource.uri}"
                }
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            })
            resourceList.addView(Button(this).apply {
                text = "移除并归还授权"
                setOnClickListener {
                    resourceStore.forget(resource.uri)
                    renderResources()
                }
            })
        }
    }

    // ------------------------------------------------------------- helpers

    private data class LaunchableApp(val label: String, val packageName: String, val className: String)

    private fun launchableApps(): List<LaunchableApp> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = runCatching { packageManager.queryIntentActivities(intent, 0) }.getOrNull().orEmpty()
        return resolved.asSequence()
            .mapNotNull { info ->
                val packageName = info.activityInfo?.packageName ?: return@mapNotNull null
                val className = info.activityInfo?.name ?: return@mapNotNull null
                if (packageName == this.packageName) return@mapNotNull null
                if (packageName in HostIntentPolicy.SYSTEM_PACKAGES) return@mapNotNull null
                if (HostIntentPolicy.looksLikeResolver(className)) return@mapNotNull null
                LaunchableApp(
                    label = runCatching { info.loadLabel(packageManager).toString() }.getOrDefault(packageName),
                    packageName = packageName,
                    className = className,
                )
            }
            .distinctBy { it.packageName + it.className }
            .sortedBy { it.label }
            .take(MAX_APPS)
            .toList()
    }

    private fun addHeading(text: String) {
        column.addView(TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setPadding(0, dp(16), 0, dp(6))
        })
    }

    private fun addNote(text: String) {
        column.addView(noteView(text))
    }

    private fun noteView(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setPadding(0, dp(4), 0, dp(4))
    }

    private fun addLabel(text: String): TextView {
        val label = noteView(text)
        column.addView(label)
        return label
    }

    private fun addColumn(): LinearLayout {
        val child = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(child)
        return child
    }

    private fun addButton(text: String, action: () -> Unit) {
        column.addView(Button(this).apply {
            this.text = text
            setOnClickListener { action() }
        })
    }

    private fun addField(hintText: String): EditText {
        val field = EditText(this).apply {
            hint = hintText
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT
            isSaveEnabled = false
        }
        column.addView(field)
        return field
    }

    private fun granted(value: Boolean): String = if (value) "已授予" else "缺失"

    private fun startOfToday(): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, 0)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
    }.timeInMillis

    private fun parseMinuteOfDay(text: String): Int? {
        val parts = text.trim().split(':')
        if (parts.size != 2) return null
        val hour = parts[0].toIntOrNull() ?: return null
        val minute = parts[1].toIntOrNull() ?: return null
        if (hour !in 0..23 || minute !in 0..59) return null
        return hour * 60 + minute
    }

    private fun formatTime(millis: Long): String =
        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(millis))

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        const val REQUEST_CALENDAR = 41
        const val REQUEST_DOCUMENT = 42
        const val REQUEST_MEDIA = 43
        const val MAX_APPS = 30
        const val DAY_MILLIS = 24L * 60 * 60 * 1000
    }
}
