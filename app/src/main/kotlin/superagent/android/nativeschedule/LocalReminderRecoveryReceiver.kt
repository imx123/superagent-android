package superagent.android.nativeschedule

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * The entry that brings the registrations of the reminders back after the platform dropped
 * them.
 *
 * The exact alarms of the platform do not survive a restart of the device, and an alarm that
 * was registered against the wall clock moves when the clock or the time zone of the device
 * changes. The receiver registers again what the store still holds as waiting, it expires what
 * was missed for too long and it abandons what a process that is gone had claimed. It never
 * shows a notification by itself.
 *
 * The receiver is optional: the same recovery runs whenever the screen of the reminders is
 * opened, so the reminders of this device are never lost when the receiver is not declared.
 */
class LocalReminderRecoveryReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in HANDLED_ACTIONS) return
        val app = context.applicationContext
        val pending = goAsync()
        worker.execute {
            try {
                LocalReminderScheduler.recover(app, System.currentTimeMillis())
            } catch (failure: Exception) {
                // The recovery is idempotent, so the next one starts from the store again.
            } finally {
                pending.finish()
            }
        }
    }

    private companion object {
        /** The broadcasts of the system that make a recovery useful. */
        val HANDLED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            Intent.ACTION_TIME_CHANGED,
            Intent.ACTION_TIMEZONE_CHANGED,
        )

        /** The thread that runs the recovery. It is never the main thread. */
        val worker: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "local-reminder-recovery").apply { isDaemon = true }
        }
    }
}
