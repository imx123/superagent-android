package superagent.android.nativeschedule

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters

/**
 * The regular delivery of a reminder of this device.
 *
 * The work is unique per reminder, one shot and persisted, so it survives a restart of the
 * device and a restart of the process. It carries the id of the reminder and nothing else: the
 * words of the reminder stay in the private directory of the app and are read there when the
 * work runs.
 *
 * The work never retries. A retry of a delivery could show a reminder twice, and a reminder
 * that could not be shown is recorded with its reason instead. The work never asks the
 * platform for a privilege and it never starts a foreground service.
 */
class LocalReminderWorker(
    appContext: Context,
    parameters: WorkerParameters,
) : CoroutineWorker(appContext, parameters) {

    override suspend fun doWork(): Result {
        val reminderId = inputData.getString(LocalReminderIdentity.KEY_REMINDER_ID)
        if (reminderId.isNullOrBlank()) {
            // A work that carries no reminder of this app is not ours to run.
            return Result.failure()
        }
        return when (LocalReminderDelivery.deliver(applicationContext, reminderId, fromWork = true)) {
            LocalReminderDeliveryResult.Delivered -> Result.success()
            is LocalReminderDeliveryResult.Undelivered -> Result.success()
            LocalReminderDeliveryResult.Skipped -> Result.success()
            is LocalReminderDeliveryResult.Failed -> Result.failure()
        }
    }
}
