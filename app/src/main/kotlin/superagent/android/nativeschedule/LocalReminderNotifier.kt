package superagent.android.nativeschedule

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import superagent.android.R

/** The real state of the notifications of this app, as the platform reports it. */
internal enum class LocalReminderNotificationState {
    /** The app may post a notification right now. */
    ALLOWED,

    /** The person did not grant the runtime permission of the notifications. */
    PERMISSION_DENIED,

    /** The notifications of the app are turned off in the settings of the system. */
    DISABLED,

    /** The channel of the reminders is turned off in the settings of the system. */
    CHANNEL_BLOCKED,

    /** The platform of this device has no notification manager. */
    UNAVAILABLE,
}

/** The answer of the platform to one post of a notification of a reminder. */
internal sealed interface LocalReminderPost {
    /** The platform took the notification. This is the only answer that is a delivery. */
    data object Posted : LocalReminderPost

    /** The platform refused the notification, because the person did not allow it. */
    data class Denied(val reason: String) : LocalReminderPost

    /** The platform failed for another reason. */
    data class Failed(val reason: String) : LocalReminderPost
}

/**
 * The notifications of the reminders of this device.
 *
 * The notification is app local: it carries the words the person typed on this phone and
 * nothing else. It never carries a message of another app, a message of the network or an
 * instruction for a model, and tapping it opens the private screen of the reminders of this
 * device and nothing else.
 */
internal object LocalReminderNotifier {

    /** The id of the channel of the reminders. */
    const val CHANNEL_ID = "local-reminders"

    /** The refusal of the runtime permission of the notifications. */
    const val REASON_PERMISSION_DENIED = "permission-denied"

    /** The refusal of the settings of the system. */
    const val REASON_NOTIFICATIONS_DISABLED = "notifications-disabled"

    /** The refusal of the channel of the reminders. */
    const val REASON_CHANNEL_BLOCKED = "channel-blocked"

    /** The failure of a device without a notification manager. */
    const val REASON_NO_MANAGER = "no-notification-manager"

    /** The failure of the platform while it took the notification. */
    const val REASON_PLATFORM = "platform-failed"

    /** The first API level that asks for a runtime permission before a notification. */
    const val NOTIFICATION_PERMISSION_API = 33

    /**
     * The real state of the notifications of this app.
     *
     * The state is read from the platform every time it is shown, so the screen never claims
     * that a reminder may be shown while the person turned the notifications off.
     */
    @Suppress("DEPRECATION")
    fun state(context: Context): LocalReminderNotificationState {
        val manager = runCatching { context.getSystemService(NotificationManager::class.java) }.getOrNull()
            ?: return LocalReminderNotificationState.UNAVAILABLE
        if (Build.VERSION.SDK_INT >= NOTIFICATION_PERMISSION_API &&
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return LocalReminderNotificationState.PERMISSION_DENIED
        }
        if (!manager.areNotificationsEnabled()) return LocalReminderNotificationState.DISABLED
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = manager.getNotificationChannel(CHANNEL_ID) ?: return LocalReminderNotificationState.ALLOWED
            if (channel.importance == NotificationManager.IMPORTANCE_NONE) {
                return LocalReminderNotificationState.CHANNEL_BLOCKED
            }
        }
        return LocalReminderNotificationState.ALLOWED
    }

    /**
     * Posts the notification of one reminder.
     *
     * The notification has one stable number per reminder, so a second post of the same
     * reminder would replace the first one instead of adding a second one. The answer is
     * [LocalReminderPost.Posted] only when the platform really took the notification: a
     * refusal of the person or of the platform is reported as it is, so a reminder is never
     * recorded as delivered while nothing was shown.
     */
    @Suppress("DEPRECATION")
    fun post(context: Context, record: LocalReminderRecord): LocalReminderPost {
        val manager = runCatching { context.getSystemService(NotificationManager::class.java) }.getOrNull()
            ?: return LocalReminderPost.Failed(REASON_NO_MANAGER)
        when (state(context)) {
            LocalReminderNotificationState.ALLOWED -> Unit
            LocalReminderNotificationState.PERMISSION_DENIED -> return LocalReminderPost.Denied(REASON_PERMISSION_DENIED)
            LocalReminderNotificationState.DISABLED -> return LocalReminderPost.Denied(REASON_NOTIFICATIONS_DISABLED)
            LocalReminderNotificationState.CHANNEL_BLOCKED -> return LocalReminderPost.Denied(REASON_CHANNEL_BLOCKED)
            LocalReminderNotificationState.UNAVAILABLE -> return LocalReminderPost.Failed(REASON_NO_MANAGER)
        }
        val reminder = record.reminder
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ensureChannel(manager)
            Notification.Builder(context, CHANNEL_ID)
        } else {
            Notification.Builder(context)
        }
        val content = contentIntent(context, reminder)
        builder.setSmallIcon(R.drawable.ic_local_reminder)
            .setContentTitle(reminder.title)
            .setContentText(reminder.note.ifEmpty { DEFAULT_TEXT })
            .setWhen(reminder.dueAtMillis)
            .setShowWhen(true)
            .setAutoCancel(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setContentIntent(content)
        return try {
            manager.notify(LocalReminderIdentity.notificationId(reminder.sequence), builder.build())
            LocalReminderPost.Posted
        } catch (failure: SecurityException) {
            LocalReminderPost.Denied(REASON_PERMISSION_DENIED)
        } catch (failure: RuntimeException) {
            LocalReminderPost.Failed(REASON_PLATFORM)
        }
    }

    /** Creates the channel of the reminders when the platform needs one. */
    private fun ensureChannel(manager: NotificationManager) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_DEFAULT)
        channel.description = CHANNEL_DESCRIPTION
        manager.createNotificationChannel(channel)
    }

    /**
     * The intent that opens the private screen of the reminders when a notification is tapped.
     *
     * The screen takes nothing from the intent that opens it, so the tap cannot name a
     * reminder, an account or anything outside of this device. The pending intent is immutable,
     * so nothing can rewrite what the tap does.
     */
    private fun contentIntent(context: Context, reminder: LocalReminder): PendingIntent {
        val intent = Intent(context, LocalReminderActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        return PendingIntent.getActivity(
            context,
            LocalReminderIdentity.alarmRequestCode(reminder.sequence),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** The text of the notification when the person typed no note. */
    const val DEFAULT_TEXT = "本机提醒"

    /** The name of the channel of the reminders. */
    const val CHANNEL_NAME = "本机提醒"

    /** The description of the channel of the reminders. */
    const val CHANNEL_DESCRIPTION = "只显示你在本机确认的提醒，不包含任何外部消息。"

    /** The moment of a reminder, as the person reads it. */
    fun format(millis: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(millis))
}
