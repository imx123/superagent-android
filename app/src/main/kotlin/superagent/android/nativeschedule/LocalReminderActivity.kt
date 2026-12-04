package superagent.android.nativeschedule

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.lang.ref.WeakReference
import java.util.Calendar
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import superagent.android.BuildConfig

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
class LocalReminderActivity : Activity() {

    /** The thread that reads and writes the store of the reminders. */
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "local-reminder-screen").apply { isDaemon = true }
    }

    /** The thread of the screen. */
    private val main = Handler(Looper.getMainLooper())

    private lateinit var capabilityLabel: TextView
    private lateinit var notificationLabel: TextView
    private lateinit var statusLabel: TextView
    private lateinit var draftLabel: TextView
    private lateinit var titleInput: EditText
    private lateinit var noteInput: EditText
    private lateinit var timeButton: Button
    private lateinit var confirmButton: Button
    private lateinit var exactSettingsButton: Button
    private lateinit var permissionButton: Button
    private lateinit var pendingColumn: LinearLayout
    private lateinit var historyColumn: LinearLayout

    /** The moment the person picked. It is zero until a moment was picked. */
    private var pickedDueAt: Long = 0L

    /** True while a schedule or a cancel is in flight, so a second tap changes nothing. */
    private var busy = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        refresh(recover = true)
    }

    override fun onDestroy() {
        super.onDestroy()
        worker.shutdownNow()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_NOTIFICATIONS) refresh(recover = false)
    }

    // ------------------------------------------------------------------- ui

    private fun buildUi() {
        val padding = dp(20)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(column)
        }
        setContentView(scroll)

        column.addView(TextView(this).apply {
            text = "本机提醒"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(0, 0, 0, dp(8))
        })
        column.addView(TextView(this).apply {
            text = "提醒只保存在这台手机上，只在这台手机上弹出，不会发送给任何人，也不会触发任何自动任务。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(8))
        })

        capabilityLabel = label(column)
        notificationLabel = label(column)

        permissionButton = Button(this).apply {
            text = "开启通知"
            setOnClickListener { onPermissionClicked() }
        }
        column.addView(permissionButton)

        exactSettingsButton = Button(this).apply {
            text = "在系统设置中开启精确闹钟"
            setOnClickListener { onExactSettingsClicked() }
        }
        column.addView(exactSettingsButton)

        statusLabel = label(column)
        statusLabel.setPadding(0, dp(8), 0, dp(12))

        column.addView(TextView(this).apply {
            text = "新的提醒"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, dp(8), 0, dp(4))
        })
        titleInput = EditText(this).apply {
            hint = "提醒的内容（必填，最多 ${LocalReminderRules.MAX_TITLE_LENGTH} 字）"
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        column.addView(titleInput)
        noteInput = EditText(this).apply {
            hint = "备注（可不填，最多 ${LocalReminderRules.MAX_NOTE_LENGTH} 字）"
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        column.addView(noteInput)

        timeButton = Button(this).apply {
            text = "选择日期和时间"
            setOnClickListener { onPickTimeClicked() }
        }
        column.addView(timeButton)

        draftLabel = label(column)
        draftLabel.setPadding(0, dp(4), 0, dp(4))

        confirmButton = Button(this).apply {
            text = "确认添加提醒"
            isEnabled = false
            setOnClickListener { onConfirmClicked() }
        }
        column.addView(confirmButton)

        column.addView(TextView(this).apply {
            text = "即将到来"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, dp(16), 0, dp(4))
        })
        pendingColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(pendingColumn)

        val recoverButton = Button(this).apply {
            text = "重新登记未完成的提醒"
            setOnClickListener { refresh(recover = true, announce = true) }
        }
        column.addView(recoverButton)

        column.addView(TextView(this).apply {
            text = "最近的记录"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, dp(16), 0, dp(4))
        })
        historyColumn = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        column.addView(historyColumn)
    }

    private fun label(parent: LinearLayout): TextView = TextView(this).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        setPadding(0, 0, 0, dp(4))
        parent.addView(this)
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
                    target.statusLabel.text = if (recovery.empty) {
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
        capabilityLabel.text = capabilityText(capability)
        notificationLabel.text = notificationText(notifications)
        exactSettingsButton.isEnabled = capability != null && !capability.exactAlarms &&
            Build.VERSION.SDK_INT >= LocalReminderCapabilities.EXACT_ALARM_ACCESS_API
        permissionButton.isEnabled = notifications != null && notifications != LocalReminderNotificationState.ALLOWED

        pendingColumn.removeAllViews()
        historyColumn.removeAllViews()
        if (records == null) {
            pendingColumn.addView(TextView(this).apply {
                text = "本机提醒记录暂时无法读取。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            })
            return
        }
        val pending = records.filter { it.pending }.sortedBy { it.reminder.dueAtMillis }
        if (pending.isEmpty()) {
            pendingColumn.addView(TextView(this).apply {
                text = "没有即将到来的提醒。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            })
        }
        for (record in pending) {
            pendingColumn.addView(pendingRow(record))
        }
        val history = records.filter { it.state.terminal }
            .sortedByDescending { it.endedAtMillis }
            .take(MAX_HISTORY)
        if (history.isEmpty()) {
            historyColumn.addView(TextView(this).apply {
                text = "还没有已结束的提醒。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            })
        }
        for (record in history) {
            historyColumn.addView(TextView(this).apply {
                text = "${record.reminder.title}\n${LocalReminderNotifier.format(record.reminder.dueAtMillis)} · " +
                    stateText(record)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(0, dp(4), 0, dp(8))
            })
        }
    }

    private fun pendingRow(record: LocalReminderRecord): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4), 0, dp(8))
        }
        val mode = when (record.mode) {
            LocalReminderMode.EXACT -> "精确"
            LocalReminderMode.APPROXIMATE -> "大致"
            null -> "待登记"
        }
        row.addView(TextView(this).apply {
            text = "${record.reminder.title}\n${LocalReminderNotifier.format(record.reminder.dueAtMillis)} · $mode" +
                if (record.reminder.note.isEmpty()) "" else "\n${record.reminder.note}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Button(this).apply {
            text = "取消"
            setOnClickListener { onCancelClicked(record.reminder.id) }
        })
        return row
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

    private fun stateText(record: LocalReminderRecord): String = when (record.state) {
        LocalReminderState.DELIVERED -> "已提醒"
        LocalReminderState.UNDELIVERED -> "未弹出（${reasonText(record.summary)}）"
        LocalReminderState.CANCELLED -> "已取消"
        LocalReminderState.EXPIRED -> "已过期"
        LocalReminderState.ABANDONED -> "结果未知"
        LocalReminderState.SCHEDULED -> "等待中"
        LocalReminderState.CLAIMED -> "正在弹出"
    }

    private fun reasonText(summary: String): String = when {
        summary.contains(LocalReminderNotifier.REASON_PERMISSION_DENIED) -> "未授予通知权限"
        summary.contains(LocalReminderNotifier.REASON_NOTIFICATIONS_DISABLED) -> "通知已关闭"
        summary.contains(LocalReminderNotifier.REASON_CHANNEL_BLOCKED) -> "提醒渠道已关闭"
        else -> "系统未接受通知"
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
            draftLabel.text = "还没有选择时间。"
            confirmButton.isEnabled = false
            return
        }
        val exact = runCatching { LocalReminderScheduler.capability(applicationContext) }.getOrNull()?.exactAlarms
        draftLabel.text = "提醒时间：${LocalReminderNotifier.format(pickedDueAt)}" +
            if (exact == true) "（精确）" else "（大致，系统会尽力在相近时间弹出）"
        confirmButton.isEnabled = !busy
    }

    /**
     * Asks the person to confirm the reminder.
     *
     * The dialog repeats the words and the moment, so nothing is recorded that the person did
     * not read.
     */
    private fun onConfirmClicked() {
        if (busy) return
        val title = titleInput.text?.toString().orEmpty()
        val note = noteInput.text?.toString().orEmpty()
        val due = pickedDueAt
        val draft = LocalReminderRules.draft(title, note, due, System.currentTimeMillis())
        if (draft is LocalReminderDraft.Refused) {
            statusLabel.text = refusalText(draft.reason)
            return
        }
        val accepted = draft as LocalReminderDraft.Accepted
        val confirmationId = UUID.randomUUID().toString()
        AlertDialog.Builder(this)
            .setTitle("确认添加本机提醒")
            .setMessage(
                "内容：${accepted.title}\n" +
                    (if (accepted.note.isEmpty()) "" else "备注：${accepted.note}\n") +
                    "时间：${LocalReminderNotifier.format(accepted.dueAtMillis)}\n\n" +
                    "提醒只在这台手机上弹出，不会发送给任何人。",
            )
            .setNegativeButton("返回") { dialog, _ -> dialog.dismiss() }
            .setPositiveButton("确认添加") { dialog, _ ->
                dialog.dismiss()
                schedule(accepted, confirmationId)
            }
            .show()
    }

    private fun schedule(draft: LocalReminderDraft.Accepted, confirmationId: String) {
        if (busy || worker.isShutdown) return
        busy = true
        confirmButton.isEnabled = false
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
                        target.statusLabel.text = if (outcome.capability.exactAlarms) {
                            "已添加：${outcome.record.reminder.title}，" +
                                "${LocalReminderNotifier.format(outcome.record.reminder.dueAtMillis)}，精确提醒。"
                        } else {
                            "已添加：${outcome.record.reminder.title}，" +
                                "${LocalReminderNotifier.format(outcome.record.reminder.dueAtMillis)}，" +
                                "大致时间提醒（系统未允许精确闹钟）。"
                        }
                        target.titleInput.text?.clear()
                        target.noteInput.text?.clear()
                        target.pickedDueAt = 0L
                        target.renderDraft()
                        target.refresh(recover = false)
                    }
                    LocalReminderScheduleOutcome.SavedForRetry -> {
                        target.statusLabel.text = "提醒已保存在本机，系统登记尚未确认。可在列表中重新登记。"
                        target.titleInput.text?.clear()
                        target.noteInput.text?.clear()
                        target.pickedDueAt = 0L
                        target.renderDraft()
                        target.refresh(recover = false)
                    }
                    is LocalReminderScheduleOutcome.Refused -> {
                        target.statusLabel.text = refusalText(outcome.reason)
                        target.renderDraft()
                    }
                    null -> {
                        target.statusLabel.text = "暂时无法写入本机提醒记录。"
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
                target.statusLabel.text = when (outcome) {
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
        if (Build.VERSION.SDK_INT < LocalReminderCapabilities.EXACT_ALARM_ACCESS_API) return
        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM)
            .setData(Uri.parse("package:$packageName"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(packageManager) == null) {
            statusLabel.text = "这台设备没有可用的精确闹钟设置页。"
            return
        }
        runCatching { startActivity(intent) }
            .onFailure { statusLabel.text = "无法打开系统设置。" }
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
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQUEST_NOTIFICATIONS)
            return
        }
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (intent.resolveActivity(packageManager) == null) {
            statusLabel.text = "这台设备没有可用的通知设置页。"
            return
        }
        runCatching { startActivity(intent) }
            .onFailure { statusLabel.text = "无法打开系统设置。" }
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

    /** The size of a value in the density of the screen. */
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private companion object {
        /** The request of the runtime permission of the notifications. */
        const val REQUEST_NOTIFICATIONS = 6101

        /** The number of the ended reminders the screen shows. */
        const val MAX_HISTORY = 20
    }
}
