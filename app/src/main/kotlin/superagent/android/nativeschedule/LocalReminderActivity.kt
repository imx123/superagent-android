package superagent.android.nativeschedule

import android.Manifest
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.lang.ref.WeakReference
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import superagent.android.phone.Ledger
import superagent.android.phone.LedgerRow
import superagent.android.phone.TrialActivity
import superagent.android.phone.TrialAlarm
import superagent.android.phone.TrialNote
import superagent.android.phone.TrialSection
import superagent.android.phone.TrialSheet
import superagent.android.phone.TrialTheme
import superagent.android.phone.TrialTopBar
import superagent.android.phone.WorkState

/**
 * The private screen of the reminders of this device.
 *
 * **The screen is the only way to make a reminder.** It is not exported, it declares no intent
 * filter and it reads nothing from the intent that opens it, so a reminder can only come from
 * the taps of the person who holds the phone. The words and the moment are typed here, the
 * person confirms them in a dialog that repeats them, and only then the reminder is written to
 * the store and handed to the platform.
 *
 * **A reminder is app local.** The screen never sends a message, never calls a model and never
 * lets an agent schedule anything: the notification carries the words of the person and
 * nothing else.
 *
 * **The screen tells the truth of the platform.** It reads whether this device may schedule an
 * exact alarm and whether the notifications of the app are allowed, and it says when the
 * moment of a reminder is approximate. It never asks the platform for a privilege by itself:
 * the settings of the system open only when the person taps the button that says so.
 *
 * **The screen keeps the reminders of the device alive.** Opening it runs the recovery, which
 * registers again what still waits, expires what was missed for too long and abandons what a
 * process that is gone had claimed.
 */
class LocalReminderActivity : TrialActivity() {

    /** The thread that reads and writes the store of the reminders. */
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "local-reminder-screen").apply { isDaemon = true }
    }

    /** The thread of the screen. */
    private val main = Handler(Looper.getMainLooper())

    /** What the platform may do for the moment of a reminder. */
    private var capabilityNote by mutableStateOf("")
    private var capabilityState by mutableStateOf(WorkState.Unconfirmed)
    private var capabilityWord by mutableStateOf("")

    /** What the notifications of this app may do. */
    private var notificationNote by mutableStateOf("")
    private var notificationState by mutableStateOf(WorkState.Unconfirmed)
    private var notificationWord by mutableStateOf("")

    /** The buttons that open the settings of the system. */
    private var exactSettingsShown by mutableStateOf(false)
    private var capabilityUnreadable by mutableStateOf(false)
    private var permissionEnabled by mutableStateOf(false)

    /** The line that tells what happened. */
    private var statusText by mutableStateOf("")

    /** The words and the note of the person. */
    private var titleText by mutableStateOf("")
    private var noteText by mutableStateOf("")

    /** The moment the person picked. It is zero until a moment was picked. */
    private var pickedDueAt: Long = 0L

    /** The draft of the moment, as it is shown. */
    private var draftText by mutableStateOf("")
    private var confirmEnabled by mutableStateOf(false)

    /** The reminders that wait and the reminders that ended. */
    private var pendingRecords by mutableStateOf(emptyList<LocalReminderRecord>())
    private var historyRecords by mutableStateOf(emptyList<LocalReminderRecord>())
    private var recordsUnavailable by mutableStateOf(false)

    /** The confirmation of the person, as it is shown. */
    private var confirming by mutableStateOf(false)
    private var confirmDraft by mutableStateOf<LocalReminderDraft.Accepted?>(null)
    private var confirmationId by mutableStateOf("")

    /** True while a schedule or a cancel is in flight, so a second tap changes nothing. */
    private var busy = false

    /**
     * The permission of the notifications. The old request code of this screen asked for it and
     * redrew the page when the answer came, so the launcher does the same.
     */
    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refresh(recover = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        setContent {
            TrialTheme {
                LocalReminderPage(
                    capabilityText = capabilityNote,
                    capabilityState = capabilityState,
                    capabilityWord = capabilityWord,
                    notificationText = notificationNote,
                    notificationState = notificationState,
                    notificationWord = notificationWord,
                    exactSettingsShown = exactSettingsShown,
                    permissionEnabled = permissionEnabled,
                    status = statusText,
                    title = titleText,
                    note = noteText,
                    draft = draftText,
                    confirmEnabled = confirmEnabled,
                    pending = pendingRecords,
                    history = historyRecords,
                    recordsUnavailable = recordsUnavailable,
                    onBack = ::finish,
                    actions = ReminderActions(
                        setTitle = { titleText = it },
                        setNote = { noteText = it },
                        pickTime = ::onPickTimeClicked,
                        confirm = ::onConfirmClicked,
                        recover = { refresh(recover = true, announce = true) },
                        cancel = ::onCancelClicked,
                        exactSettings = ::onExactSettingsClicked,
                        permission = ::onPermissionClicked,
                    ),
                )
                val accepted = confirmDraft
                if (confirming && accepted != null) {
                    TrialSheet(
                        title = "确认添加本机提醒",
                        dismiss = { confirming = false },
                        actionLabel = "确认添加",
                        action = {
                            confirming = false
                            schedule(accepted, confirmationId)
                        },
                    ) {
                        Text("内容：${accepted.title}")
                        if (accepted.note.isNotEmpty()) Text("备注：${accepted.note}")
                        Text("时间：${LocalReminderNotifier.format(accepted.dueAtMillis)}")
                        TrialNote("提醒只在这台手机上弹出，不会发送给任何人。")
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh(recover = true)
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdownNow()
    }

    // ------------------------------------------------------------- the state

    /**
     * Reads the truth of the platform and of the store.
     *
     * The recovery runs first when it was asked for, so the list shows the registrations that
     * the platform really holds.
     */
    private fun refresh(recover: Boolean, announce: Boolean = false) {
        if (worker.isShutdown) return
        val weak = WeakReference(this)
        worker.execute {
            val app = applicationContext
            val now = System.currentTimeMillis()
            val recovery = if (recover) {
                runCatching { LocalReminderScheduler.recover(app, now) }.getOrNull()
            } else {
                null
            }
            val capability = runCatching { LocalReminderScheduler.capability(app) }.getOrNull()
            val notifications = runCatching { LocalReminderNotifier.state(app) }.getOrNull()
            val records = runCatching { LocalReminderScheduler.store(app).all() }.getOrNull()
            val target = weak.get() ?: return@execute
            target.main.post {
                if (target.isDestroyed) return@post
                target.render(capability, notifications, records)
                if (announce && recovery != null) {
                    target.statusText = if (recovery.empty) {
                        "没有需要重新登记的提醒。"
                    } else {
                        "已重新登记 ${recovery.rearmed} 条，过期 ${recovery.expired} 条，未知结果 ${recovery.abandoned} 条。"
                    }
                }
            }
        }
    }

    private fun render(
        capability: LocalReminderCapability?,
        notifications: LocalReminderNotificationState?,
        records: List<LocalReminderRecord>?,
    ) {
        capabilityNote = capabilityText(capability)
        capabilityState = when {
            capability == null -> WorkState.Unconfirmed
            capability.exactAlarms -> WorkState.Live
            else -> WorkState.Waiting
        }
        capabilityWord = when {
            capability == null -> "无法读取调度能力"
            capability.exactAlarms -> "精确提醒"
            else -> "大致时间"
        }
        notificationNote = notificationText(notifications)
        notificationState = when (notifications) {
            LocalReminderNotificationState.ALLOWED -> WorkState.Live
            LocalReminderNotificationState.PERMISSION_DENIED -> WorkState.Flag
            LocalReminderNotificationState.DISABLED -> WorkState.Flag
            LocalReminderNotificationState.CHANNEL_BLOCKED -> WorkState.Flag
            LocalReminderNotificationState.UNAVAILABLE -> WorkState.Flag
            null -> WorkState.Unconfirmed
        }
        notificationWord = when (notifications) {
            LocalReminderNotificationState.ALLOWED -> "已开启"
            LocalReminderNotificationState.PERMISSION_DENIED -> "未授权，不会弹出"
            LocalReminderNotificationState.DISABLED -> "已关闭，不会弹出"
            LocalReminderNotificationState.CHANNEL_BLOCKED -> "渠道已关闭，不会弹出"
            LocalReminderNotificationState.UNAVAILABLE -> "没有通知服务"
            null -> "暂时无法读取"
        }
        // The button stays in sight while the capability cannot be read, so the person can still
        // ask for it; the click then says what is missing instead of opening a setting that may
        // not apply to this device.
        capabilityUnreadable = capability == null
        exactSettingsShown = capability == null ||
            (!capability.exactAlarms && Build.VERSION.SDK_INT >= LocalReminderCapabilities.EXACT_ALARM_ACCESS_API)
        permissionEnabled = notifications != null && notifications != LocalReminderNotificationState.ALLOWED

        if (records == null) {
            recordsUnavailable = true
            pendingRecords = emptyList()
            historyRecords = emptyList()
            return
        }
        recordsUnavailable = false
        pendingRecords = records.filter { it.pending }.sortedBy { it.reminder.dueAtMillis }
        historyRecords = records.filter { it.state.terminal }
            .sortedByDescending { it.endedAtMillis }
            .take(MAX_HISTORY)
    }

    private fun capabilityText(capability: LocalReminderCapability?): String = when {
        capability == null -> "提醒时间：暂时无法读取系统的调度能力。"
        capability.exactAlarms -> "提醒时间：精确。系统允许这台手机设置精确闹钟。"
        capability.reason == LocalReminderCapabilities.REASON_EXACT_ACCESS_DENIED ->
            "提醒时间：大致。系统未授予「精确闹钟」权限，提醒会在相近的时间弹出。"
        capability.reason == LocalReminderCapabilities.REASON_EXACT_ACCESS_UNKNOWN ->
            "提醒时间：大致。无法读取「精确闹钟」权限的状态，提醒会在相近的时间弹出。"
        capability.reason == LocalReminderCapabilities.REASON_ALARM_REFUSED ->
            "提醒时间：大致。系统拒绝了精确闹钟，提醒会在相近的时间弹出。"
        else -> "提醒时间：大致。这台设备没有可用的闹钟服务，提醒会在相近的时间弹出。"
    }

    private fun notificationText(state: LocalReminderNotificationState?): String = when (state) {
        LocalReminderNotificationState.ALLOWED -> "通知：已开启。"
        LocalReminderNotificationState.PERMISSION_DENIED -> "通知：未授权，提醒不会被弹出。"
        LocalReminderNotificationState.DISABLED -> "通知：已在系统设置中关闭，提醒不会被弹出。"
        LocalReminderNotificationState.CHANNEL_BLOCKED -> "通知：本机提醒渠道已被关闭，提醒不会被弹出。"
        LocalReminderNotificationState.UNAVAILABLE -> "通知：这台设备没有通知服务。"
        null -> "通知：暂时无法读取通知状态。"
    }

    // ------------------------------------------------------------- the actions

    /** Lets the person pick the date and then the time of the reminder. */
    private fun onPickTimeClicked() {
        val start = Calendar.getInstance().apply {
            if (pickedDueAt > 0L) timeInMillis = pickedDueAt
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }
        DatePickerDialog(
            this,
            { _, year, month, day ->
                val picked = Calendar.getInstance().apply {
                    timeInMillis = start.timeInMillis
                    set(Calendar.YEAR, year)
                    set(Calendar.MONTH, month)
                    set(Calendar.DAY_OF_MONTH, day)
                }
                TimePickerDialog(
                    this,
                    { _, hour, minute ->
                        picked.set(Calendar.HOUR_OF_DAY, hour)
                        picked.set(Calendar.MINUTE, minute)
                        picked.set(Calendar.SECOND, 0)
                        picked.set(Calendar.MILLISECOND, 0)
                        pickedDueAt = picked.timeInMillis
                        renderDraft()
                    },
                    start.get(Calendar.HOUR_OF_DAY),
                    start.get(Calendar.MINUTE),
                    android.text.format.DateFormat.is24HourFormat(this),
                ).show()
            },
            start.get(Calendar.YEAR),
            start.get(Calendar.MONTH),
            start.get(Calendar.DAY_OF_MONTH),
        ).show()
    }

    private fun renderDraft() {
        if (pickedDueAt <= 0L) {
            draftText = "还没有选择时间。"
            confirmEnabled = false
            return
        }
        val exact = runCatching { LocalReminderScheduler.capability(applicationContext) }.getOrNull()?.exactAlarms
        draftText = "提醒时间：${LocalReminderNotifier.format(pickedDueAt)}" +
            if (exact == true) "（精确）" else "（大致，系统会尽力在相近时间弹出）"
        confirmEnabled = !busy
    }

    /**
     * Asks the person to confirm the reminder.
     *
     * The dialog repeats the words and the moment, so nothing is recorded that the person did
     * not read.
     */
    private fun onConfirmClicked() {
        if (busy) return
        val title = titleText
        val note = noteText
        val due = pickedDueAt
        val draft = LocalReminderRules.draft(title, note, due, System.currentTimeMillis())
        if (draft is LocalReminderDraft.Refused) {
            statusText = refusalText(draft.reason)
            return
        }
        val accepted = draft as LocalReminderDraft.Accepted
        val confirmationId = UUID.randomUUID().toString()
        confirmDraft = accepted
        this.confirmationId = confirmationId
        confirming = true
    }

    private fun schedule(draft: LocalReminderDraft.Accepted, confirmationId: String) {
        if (busy || worker.isShutdown) return
        busy = true
        confirmEnabled = false
        val weak = WeakReference(this)
        worker.execute {
            val outcome = runCatching {
                LocalReminderScheduler.schedule(
                    applicationContext,
                    draft.title,
                    draft.note,
                    draft.dueAtMillis,
                    System.currentTimeMillis(),
                    confirmationId,
                )
            }.getOrNull()
            val target = weak.get() ?: return@execute
            target.main.post {
                if (target.isDestroyed) return@post
                target.busy = false
                when (outcome) {
                    is LocalReminderScheduleOutcome.Scheduled -> {
                        target.statusText = if (outcome.capability.exactAlarms) {
                            "已添加：${outcome.record.reminder.title}，" +
                                "${LocalReminderNotifier.format(outcome.record.reminder.dueAtMillis)}，精确提醒。"
                        } else {
                            "已添加：${outcome.record.reminder.title}，" +
                                "${LocalReminderNotifier.format(outcome.record.reminder.dueAtMillis)}，" +
                                "大致时间提醒（系统未允许精确闹钟）。"
                        }
                        target.titleText = ""
                        target.noteText = ""
                        target.pickedDueAt = 0L
                        target.renderDraft()
                        target.refresh(recover = false)
                    }
                    LocalReminderScheduleOutcome.SavedForRetry -> {
                        target.statusText = "提醒已保存在本机，系统登记尚未确认。可在列表中重新登记。"
                        target.titleText = ""
                        target.noteText = ""
                        target.pickedDueAt = 0L
                        target.renderDraft()
                        target.refresh(recover = false)
                    }
                    is LocalReminderScheduleOutcome.Refused -> {
                        target.statusText = refusalText(outcome.reason)
                        target.renderDraft()
                    }
                    null -> {
                        target.statusText = "暂时无法写入本机提醒记录。"
                        target.renderDraft()
                    }
                }
            }
        }
    }

    private fun onCancelClicked(reminderId: String) {
        if (busy || worker.isShutdown) return
        busy = true
        val weak = WeakReference(this)
        worker.execute {
            val outcome = runCatching {
                LocalReminderScheduler.cancel(applicationContext, reminderId, System.currentTimeMillis())
            }.getOrNull()
            val target = weak.get() ?: return@execute
            target.main.post {
                if (target.isDestroyed) return@post
                target.busy = false
                target.statusText = when (outcome) {
                    LocalReminderCancelOutcome.Cancelled -> "已取消这条提醒。"
                    LocalReminderCancelOutcome.AlreadyCancelled -> "这条提醒之前已经取消。"
                    LocalReminderCancelOutcome.AlreadyClaimed -> "这条提醒已经在弹出，无法取消。"
                    LocalReminderCancelOutcome.AlreadyFinished -> "这条提醒已经结束。"
                    LocalReminderCancelOutcome.Unknown -> "本机没有这条提醒。"
                    is LocalReminderCancelOutcome.Refused -> "暂时无法取消这条提醒。"
                    null -> "暂时无法读取本机提醒记录。"
                }
                target.refresh(recover = false)
            }
        }
    }

    /**
     * Opens the settings of the system where the person grants the exact alarms.
     *
     * The screen opens the settings only when the person taps this button, and it never opens
     * them from a broadcast, from a work or from a service.
     */
    private fun onExactSettingsClicked() {
        if (capabilityUnreadable) {
            statusText = "没有读到调度能力，暂时打不开精确闹钟设置；稍后刷新本页再试。"
            return
        }
        if (Build.VERSION.SDK_INT < LocalReminderCapabilities.EXACT_ALARM_ACCESS_API) return
        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
            .setData(Uri.parse("package:$packageName"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(packageManager) == null) {
            statusText = "这台设备没有可用的精确闹钟设置页。"
            return
        }
        runCatching { startActivity(intent) }
            .onFailure { statusText = "无法打开系统设置。" }
    }

    /**
     * Asks for the notifications of this app.
     *
     * The runtime permission is asked only when the person taps this button. Below the API
     * level that has the permission, the button opens the settings of the notifications of
     * this app instead.
     */
    private fun onPermissionClicked() {
        if (Build.VERSION.SDK_INT >= LocalReminderNotifier.NOTIFICATION_PERMISSION_API) {
            requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(packageManager) == null) {
            statusText = "这台设备没有可用的通知设置页。"
            return
        }
        runCatching { startActivity(intent) }
            .onFailure { statusText = "无法打开系统设置。" }
    }

    private fun refusalText(reason: String): String = when (reason) {
        LocalReminderRules.REFUSED_BLANK_TITLE -> "请填写提醒的内容。"
        LocalReminderRules.REFUSED_TITLE_TOO_LONG -> "提醒的内容太长，请缩短。"
        LocalReminderRules.REFUSED_NOTE_TOO_LONG -> "备注太长，请缩短。"
        LocalReminderRules.REFUSED_DUE_IN_PAST -> "提醒时间已经过去，请重新选择。"
        LocalReminderRules.REFUSED_DUE_TOO_SOON -> "提醒时间太近，请至少选择一分钟之后。"
        LocalReminderRules.REFUSED_DUE_TOO_FAR -> "提醒时间太远，请选择一年以内的日期。"
        LocalReminderRules.REFUSED_INVALID_DUE -> "请先选择提醒的日期和时间。"
        LocalReminderScheduler.REFUSED_ALREADY_FINISHED -> "这次确认已经处理。可以重新确认添加一条提醒。"
        LocalReminderScheduler.REFUSED_FULL -> "本机等待中的提醒太多，请先取消一些。"
        else -> "无法添加这条提醒。"
    }

    private companion object {
        /** The number of the ended reminders the screen shows. */
        const val MAX_HISTORY = 20
    }
}

/** The state of one reminder, as it was told before. */
private fun stateText(record: LocalReminderRecord): String = when (record.state) {
    LocalReminderState.DELIVERED -> "已提醒"
    LocalReminderState.UNDELIVERED -> "未弹出（${reasonText(record.summary)}）"
    LocalReminderState.CANCELLED -> "已取消"
    LocalReminderState.EXPIRED -> "已过期"
    LocalReminderState.ABANDONED -> "结果未知"
    LocalReminderState.SCHEDULED -> "等待中"
    LocalReminderState.CLAIMED -> "正在弹出"
}

/** The line of a record that ended, as it was told before. */
private fun stateMark(record: LocalReminderRecord): WorkState = when (record.state) {
    LocalReminderState.DELIVERED -> WorkState.Live
    LocalReminderState.UNDELIVERED -> WorkState.Flag
    LocalReminderState.CANCELLED -> WorkState.Stopped
    LocalReminderState.EXPIRED -> WorkState.Stopped
    LocalReminderState.ABANDONED -> WorkState.Unconfirmed
    LocalReminderState.SCHEDULED -> WorkState.Waiting
    LocalReminderState.CLAIMED -> WorkState.Live
}

/** The way the platform was asked to wake this device, as it was told before. */
private fun modeText(record: LocalReminderRecord): String = when (record.mode) {
    LocalReminderMode.EXACT -> "精确"
    LocalReminderMode.APPROXIMATE -> "大致"
    null -> "待登记"
}

/** The reason the platform did not show a reminder, as it was told before. */
private fun reasonText(summary: String): String = when {
    summary.contains(LocalReminderNotifier.REASON_PERMISSION_DENIED) -> "未授予通知权限"
    summary.contains(LocalReminderNotifier.REASON_NOTIFICATIONS_DISABLED) -> "通知已关闭"
    summary.contains(LocalReminderNotifier.REASON_CHANNEL_BLOCKED) -> "提醒渠道已关闭"
    else -> "系统未接受通知"
}

/** What a tap on this page does. */
private class ReminderActions(
    val setTitle: (String) -> Unit,
    val setNote: (String) -> Unit,
    val pickTime: () -> Unit,
    val confirm: () -> Unit,
    val recover: () -> Unit,
    val cancel: (String) -> Unit,
    val exactSettings: () -> Unit,
    val permission: () -> Unit,
)

/** The page of the reminders of this device. */
@Composable
private fun LocalReminderPage(
    capabilityText: String,
    capabilityState: WorkState,
    capabilityWord: String,
    notificationText: String,
    notificationState: WorkState,
    notificationWord: String,
    exactSettingsShown: Boolean,
    permissionEnabled: Boolean,
    status: String,
    title: String,
    note: String,
    draft: String,
    confirmEnabled: Boolean,
    pending: List<LocalReminderRecord>,
    history: List<LocalReminderRecord>,
    recordsUnavailable: Boolean,
    onBack: () -> Unit,
    actions: ReminderActions,
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = { TrialTopBar("本机提醒", onBack) },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            TrialNote("提醒只保存在这台手机上，只在这台手机上弹出，不会发送给任何人，也不会触发任何自动任务。")
            TrialSection(
                title = "提醒时间",
                state = capabilityState,
                word = capabilityWord,
            ) {
                TrialNote(capabilityText)
                if (exactSettingsShown) {
                    OutlinedButton(
                        onClick = actions.exactSettings,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("在系统设置中开启精确闹钟")
                    }
                }
            }
            TrialSection(
                title = "通知",
                state = notificationState,
                word = notificationWord,
            ) {
                TrialNote(notificationText)
                if (permissionEnabled) {
                    OutlinedButton(
                        onClick = actions.permission,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("开启通知")
                    }
                }
            }
            if (status.isNotBlank()) {
                Text(status, style = MaterialTheme.typography.bodyMedium)
            }
            TrialSection(title = "新的提醒") {
                OutlinedTextField(
                    value = title,
                    onValueChange = actions.setTitle,
                    label = { Text("提醒的内容（必填，最多 ${LocalReminderRules.MAX_TITLE_LENGTH} 字）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = note,
                    onValueChange = actions.setNote,
                    label = { Text("备注（可不填，最多 ${LocalReminderRules.MAX_NOTE_LENGTH} 字）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedButton(onClick = actions.pickTime, modifier = Modifier.fillMaxWidth()) {
                    Text("选择日期和时间")
                }
                TrialNote(draft)
                Button(
                    onClick = actions.confirm,
                    enabled = confirmEnabled,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("确认添加提醒")
                }
            }
            TrialSection(title = "即将到来") {
                if (recordsUnavailable) {
                    TrialAlarm("本机提醒记录暂时无法读取。")
                } else if (pending.isEmpty()) {
                    TrialNote("没有即将到来的提醒。")
                } else {
                    Ledger {
                        pending.forEach { record ->
                            LedgerRow(
                                title = record.reminder.title,
                                state = when (record.mode) {
                                    LocalReminderMode.EXACT -> WorkState.Live
                                    LocalReminderMode.APPROXIMATE -> WorkState.Waiting
                                    null -> WorkState.Unconfirmed
                                },
                                word = modeText(record),
                                facts = listOfNotNull(
                                    LocalReminderNotifier.format(record.reminder.dueAtMillis),
                                    record.reminder.note.takeIf { it.isNotEmpty() },
                                ),
                            ) {
                                OutlinedButton(onClick = { actions.cancel(record.reminder.id) }) {
                                    Text("取消")
                                }
                            }
                        }
                    }
                }
                OutlinedButton(onClick = actions.recover, modifier = Modifier.fillMaxWidth()) {
                    Text("重新登记未完成的提醒")
                }
            }
            TrialSection(title = "最近的记录") {
                if (recordsUnavailable) {
                    TrialAlarm("本机提醒记录暂时无法读取。")
                } else if (history.isEmpty()) {
                    TrialNote("还没有已结束的提醒。")
                } else {
                    Ledger {
                        history.forEach { record ->
                            LedgerRow(
                                title = record.reminder.title,
                                state = stateMark(record),
                                word = stateText(record),
                                facts = listOf(LocalReminderNotifier.format(record.reminder.dueAtMillis)),
                            )
                        }
                    }
                }
            }
        }
    }
}
