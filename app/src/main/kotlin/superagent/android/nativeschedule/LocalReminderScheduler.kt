package superagent.android.nativeschedule

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import java.io.File
import java.util.concurrent.TimeUnit
import superagent.android.node.NodeProcess

/** The answer of the scheduler to a reminder the person confirmed. */
internal sealed interface LocalReminderScheduleOutcome {
    /** The reminder waits for the platform. The capability says whether the moment is exact. */
    data class Scheduled(
        /** The durable record of the reminder. */
        val record: LocalReminderRecord,
        /** What this device may do for the moment of the reminder. */
        val capability: LocalReminderCapability,
    ) : LocalReminderScheduleOutcome

    /** The reminder is durable and can be rearmed if the platform did not accept it yet. */
    data object SavedForRetry : LocalReminderScheduleOutcome

    /** The reminder was not scheduled. The reason is a fixed code. */
    data class Refused(val reason: String) : LocalReminderScheduleOutcome
}

/** The answer of the scheduler to a cancel of a reminder. */
internal sealed interface LocalReminderCancelOutcome {
    /** The reminder was cancelled and the platform holds nothing of it anymore. */
    data object Cancelled : LocalReminderCancelOutcome

    /** The reminder was cancelled before. The call has no second effect. */
    data object AlreadyCancelled : LocalReminderCancelOutcome

    /** The reminder is not known to this device. */
    data object Unknown : LocalReminderCancelOutcome

    /** The reminder was claimed already, so its notification may be on its way. */
    data object AlreadyClaimed : LocalReminderCancelOutcome

    /** The reminder ended already in another terminal state. */
    data object AlreadyFinished : LocalReminderCancelOutcome

    /** The reminder could not be cancelled. The reason is a fixed code. */
    data class Refused(val reason: String) : LocalReminderCancelOutcome
}

/** What one recovery of this device did. */
internal data class LocalReminderRecoveryResult(
    /** The number of the reminders that were registered again. */
    val rearmed: Int,
    /** The number of the reminders that were missed for too long. */
    val expired: Int,
    /** The number of the reminders that a process that is gone had claimed. */
    val abandoned: Int,
    /** True when an exact alarm was available for the reminders that were registered again. */
    val exact: Boolean,
) {
    /** True when the recovery had nothing to do. */
    val empty: Boolean get() = rearmed == 0 && expired == 0 && abandoned == 0
}

/**
 * The scheduler of the reminders of this device.
 *
 * One reminder is registered twice with the platform, on purpose:
 *
 * - a unique, persisted, one shot work of `WorkManager` is the regular delivery of the
 *   reminder. It survives a restart of the device and it is the delivery that needs no
 *   privilege at all;
 * - an exact alarm of `AlarmManager` is the moment itself, and it is registered only when the
 *   platform says that this device may schedule one.
 *
 * The two registrations may race: both of them hand the reminder to the same delivery, and the
 * durable claim of the store lets exactly one of them post the notification. A reminder is
 * therefore never shown twice, and the losing registration is dropped as soon as it runs.
 *
 * The scheduler never asks the platform for a privilege. The special access of the exact
 * alarms is granted by the person in the settings of the system, and the screen of the
 * reminders only opens those settings when the person taps the button that says so.
 */
internal object LocalReminderScheduler {

    /** The tag of every work of the reminders. */
    const val WORK_TAG = "superagent.android.nativeschedule.reminder"

    /** The refusal of a reminder whose store cannot be read or written. */
    const val REFUSED_STORE = "store-unavailable"

    /** The refusal of a reminder that the store could not hold. */
    const val REFUSED_FULL = "store-full"
    const val REFUSED_ALREADY_FINISHED = "reminder-already-finished"

    /** The store of the reminders of this device. */
    fun store(context: Context): LocalReminderStore =
        LocalReminderStore.open(File(context.noBackupFilesDir, LocalReminderStore.DIRECTORY_NAME))

    /**
     * What this device may do for the moment of a reminder right now.
     *
     * The platform is only asked what it grants. An answer that cannot be read is never read
     * as a grant.
     */
    fun capability(context: Context): LocalReminderCapability {
        val apiLevel = Build.VERSION.SDK_INT
        val alarms = runCatching { context.getSystemService(AlarmManager::class.java) }.getOrNull()
            ?: return LocalReminderCapabilities.decide(apiLevel, alarmManagerAvailable = false, exactAccessGranted = false)
        if (apiLevel < LocalReminderCapabilities.EXACT_ALARM_ACCESS_API) {
            return LocalReminderCapabilities.decide(apiLevel, true, true)
        }
        var granted = false
        var threw = false
        try {
            granted = alarms.canScheduleExactAlarms()
        } catch (failure: Exception) {
            // The platform could not be asked. The reminder is registered as best effort.
            threw = true
        }
        return LocalReminderCapabilities.decide(apiLevel, true, granted, threw)
    }

    /**
     * Records a reminder the person confirmed and registers it with the platform.
     *
     * The reminder is written to the store before the platform hears about it, so a
     * registration that the platform runs always finds the reminder it belongs to.
     */
    fun schedule(
        context: Context,
        title: String,
        note: String,
        dueAtMillis: Long,
        nowMillis: Long,
        confirmationId: String,
    ): LocalReminderScheduleOutcome {
        val accepted = LocalReminderRules.draft(title, note, dueAtMillis, nowMillis)
        if (accepted is LocalReminderDraft.Refused) return LocalReminderScheduleOutcome.Refused(accepted.reason)
        val draft = accepted as LocalReminderDraft.Accepted
        val added: LocalReminderRecord? = try {
            store(context).add(
                title = draft.title,
                note = draft.note,
                dueAtMillis = draft.dueAtMillis,
                nowMillis = nowMillis,
                idempotencyKey = confirmationId,
            )
        } catch (failure: LocalReminderStoreException) {
            return LocalReminderScheduleOutcome.Refused(REFUSED_STORE)
        } catch (failure: RuntimeException) {
            return LocalReminderScheduleOutcome.Refused(REFUSED_STORE)
        }
        val record = added ?: return LocalReminderScheduleOutcome.Refused(REFUSED_FULL)
        if (record.state != LocalReminderState.SCHEDULED) return LocalReminderScheduleOutcome.Refused(REFUSED_ALREADY_FINISHED)
        val capability = register(context, record, keepPendingWork = false, nowMillis = nowMillis, confirmWork = true)
            ?: return LocalReminderScheduleOutcome.SavedForRetry
        val registered = runCatching { store(context).get(record.reminder.id) }.getOrNull() ?: record
        return LocalReminderScheduleOutcome.Scheduled(registered, capability)
    }

    /**
     * Cancels a reminder.
     *
     * The cancel is idempotent, and it always leaves the platform without a registration of
     * the reminder: a reminder that is not waiting anymore has no alarm and no work.
     */
    fun cancel(context: Context, reminderId: String, nowMillis: Long): LocalReminderCancelOutcome {
        val outcome = try {
            store(context).cancel(reminderId, nowMillis)
        } catch (failure: RuntimeException) {
            return LocalReminderCancelOutcome.Refused(REFUSED_STORE)
        }
        if (outcome is LocalReminderCancel.Cancelled || outcome is LocalReminderCancel.AlreadyCancelled) {
            disarm(context, reminderId, cancelWork = true)
        }
        return when (outcome) {
            LocalReminderCancel.Cancelled -> LocalReminderCancelOutcome.Cancelled
            LocalReminderCancel.AlreadyCancelled -> LocalReminderCancelOutcome.AlreadyCancelled
            LocalReminderCancel.Unknown -> LocalReminderCancelOutcome.Unknown
            LocalReminderCancel.AlreadyClaimed -> LocalReminderCancelOutcome.AlreadyClaimed
            LocalReminderCancel.AlreadyFinished -> {
                // The reminder ended before, so nothing of it may still wait in the platform.
                disarm(context, reminderId, cancelWork = true)
                LocalReminderCancelOutcome.AlreadyFinished
            }
        }
    }

    /**
     * Registers a reminder that waits with the platform.
     *
     * The regular work of the platform is always registered. The exact alarm is registered only
     * when the platform says that this device may schedule one, and a refusal of the platform
     * degrades the reminder to the best effort work instead of asking for a privilege.
     */
    private fun register(
        context: Context,
        record: LocalReminderRecord,
        keepPendingWork: Boolean,
        nowMillis: Long,
        confirmWork: Boolean = false,
    ): LocalReminderCapability? {
        var capability = capability(context)
        val reminder = record.reminder
        val workAccepted = enqueueWork(context, reminder.id, reminder.dueAtMillis - nowMillis, keepPendingWork, confirmWork)
        if (capability.exactAlarms) {
            val refused = armExactAlarm(context, reminder.id, reminder.sequence, reminder.dueAtMillis)
            if (refused) {
                capability = LocalReminderCapabilities.degrade(capability)
                cancelAlarm(context, reminder.id, reminder.sequence)
            }
        } else {
            cancelAlarm(context, reminder.id, reminder.sequence)
        }
        if (!workAccepted && !capability.exactAlarms) return null
        runCatching { store(context).recordMode(reminder.id, capability.mode) }
        return capability
    }

    /**
     * Drops every registration of a reminder from the platform.
     *
     * The call is idempotent: the alarm and the work of a reminder that the platform does not
     * hold are simply not there. A caller that is the work of the reminder itself does not
     * cancel its own work.
     */
    fun disarm(context: Context, reminderId: String, cancelWork: Boolean) {
        val sequence = runCatching { store(context).get(reminderId)?.reminder?.sequence }.getOrNull()
        if (sequence != null) cancelAlarm(context, reminderId, sequence)
        if (!cancelWork) return
        runCatching {
            WorkManager.getInstance(context).cancelUniqueWork(LocalReminderIdentity.uniqueWorkName(reminderId))
        }
    }

    /**
     * Brings the registrations of this device back in line with the store.
     *
     * The recovery runs when the platform dropped what it held and whenever the screen of the
     * reminders is opened. It never shows a notification by itself: it registers again what
     * still waits, it expires what was missed for too long and it abandons what a process that
     * is gone had claimed.
     */
    fun recover(context: Context, nowMillis: Long): LocalReminderRecoveryResult {
        val store = try {
            store(context)
        } catch (failure: RuntimeException) {
            return LocalReminderRecoveryResult(0, 0, 0, false)
        }
        val records = runCatching { store.all() }.getOrNull() ?: return LocalReminderRecoveryResult(0, 0, 0, false)
        val plan = LocalReminderRecovery.plan(records, nowMillis, NodeProcess.bootId)
        if (plan.abandon.isNotEmpty()) {
            runCatching { store.abandonForeignClaims(NodeProcess.bootId, nowMillis) }
        }
        var expired = 0
        for (record in plan.expire) {
            val ended = runCatching {
                store.abort(record.reminder.id, LocalReminderState.EXPIRED, LocalReminderRecovery.SUMMARY_EXPIRED, nowMillis)
            }.getOrDefault(false)
            if (ended) {
                expired += 1
                disarm(context, record.reminder.id, cancelWork = true)
            }
        }
        var rearmed = 0
        var exact = false
        for (record in plan.rearm) {
            val current = runCatching { store.get(record.reminder.id) }.getOrNull() ?: continue
            if (current.state != LocalReminderState.SCHEDULED) continue
            val capability = register(context, current, keepPendingWork = true, nowMillis = nowMillis) ?: continue
            rearmed += 1
            if (capability.exactAlarms) exact = true
        }
        return LocalReminderRecoveryResult(rearmed, expired, plan.abandon.size, exact)
    }

    // ------------------------------------------------------------- internals

    /** Registers the unique, persisted, one shot work of a reminder. */
    private fun enqueueWork(
        context: Context,
        reminderId: String,
        delayMillis: Long,
        keepPendingWork: Boolean,
        confirmWork: Boolean,
    ): Boolean {
        val request = OneTimeWorkRequestBuilder<LocalReminderWorker>()
            .setInitialDelay(if (delayMillis > 0L) delayMillis else 0L, TimeUnit.MILLISECONDS)
            .setInputData(workDataOf(LocalReminderIdentity.KEY_REMINDER_ID to reminderId))
            .addTag(WORK_TAG)
            .build()
        return runCatching {
            val queued = WorkManager.getInstance(context).enqueueUniqueWork(
                LocalReminderIdentity.uniqueWorkName(reminderId),
                if (keepPendingWork) ExistingWorkPolicy.KEEP else ExistingWorkPolicy.REPLACE,
                request,
            )
            if (confirmWork) queued.result.get(2, TimeUnit.SECONDS)
            true
        }.getOrDefault(false)
    }

    /**
     * Registers the exact alarm of a reminder.
     *
     * The result is true when the platform refused the alarm. The refusal is never turned into
     * a request for a privilege: the reminder falls back to the best effort work.
     */
    private fun armExactAlarm(context: Context, reminderId: String, sequence: Long, dueAtMillis: Long): Boolean {
        val alarms = runCatching { context.getSystemService(AlarmManager::class.java) }.getOrNull() ?: return true
        val pending = runCatching {
            PendingIntent.getBroadcast(
                context,
                LocalReminderIdentity.alarmRequestCode(sequence),
                fireIntent(context, reminderId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }.getOrNull() ?: return true
        return try {
            alarms.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, dueAtMillis, pending)
            false
        } catch (failure: SecurityException) {
            true
        } catch (failure: RuntimeException) {
            true
        }
    }

    /** Drops the alarm of a reminder, whatever the platform holds. */
    private fun cancelAlarm(context: Context, reminderId: String, sequence: Long) {
        val alarms = runCatching { context.getSystemService(AlarmManager::class.java) }.getOrNull() ?: return
        val pending = runCatching {
            PendingIntent.getBroadcast(
                context,
                LocalReminderIdentity.alarmRequestCode(sequence),
                fireIntent(context, reminderId),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
        }.getOrNull() ?: return
        runCatching { alarms.cancel(pending) }
        runCatching { pending.cancel() }
    }

    /** The explicit broadcast that wakes this device for a reminder. */
    private fun fireIntent(context: Context, reminderId: String): Intent =
        Intent(LocalReminderIdentity.ACTION_FIRE).apply {
            setClass(context, LocalReminderAlarmReceiver::class.java)
            putExtra(LocalReminderIdentity.EXTRA_REMINDER_ID, reminderId)
        }
}
