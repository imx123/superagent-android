package superagent.android.nativeschedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The entry of the exact alarm of a reminder.
 *
 * The receiver is not exported, so only this app and the alarm of the platform can wake it. It
 * takes the id of the reminder from the broadcast and nothing else, and it hands the reminder
 * to the delivery, which claims it durably before anything is shown. The work of the platform
 * may run at the same moment: the claim lets exactly one of them post the notification.
 */
class LocalReminderAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != LocalReminderIdentity.ACTION_FIRE) return
        val reminderId = intent.getStringExtra(LocalReminderIdentity.EXTRA_REMINDER_ID)
        if (reminderId.isNullOrBlank()) return
        val app = context.applicationContext
        val pending = goAsync()
        worker.execute {
            try {
                LocalReminderDelivery.deliver(app, reminderId, fromWork = false)
            } catch (failure: Exception) {
                // The delivery records its own outcome. A failure that reaches here leaves the
                // reminder as it is, and the recovery of the screen or of the next start of the
                // platform decides what happens to it.
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        /** The thread that delivers the reminders of the alarms. It is never the main thread. */
        val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "local-reminder-alarm").apply { isDaemon = true }
        }
    }
}
