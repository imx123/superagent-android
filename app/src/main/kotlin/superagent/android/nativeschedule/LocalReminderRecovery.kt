package superagent.android.nativeschedule

/**
 * What a recovery of this device has to do with the reminders it knows.
 *
 * The plan is pure: it is computed from the records of the store and from the moment of the
 * recovery, so it is checked without a device and without a framework. The scheduler applies
 * it, and the store stays the authority of every state.
 */
internal data class LocalReminderRecoveryPlan(
    /** The reminders that have to be registered again with the platform. */
    val rearm: List<LocalReminderRecord>,
    /** The reminders that were missed for too long and that are ended without a notification. */
    val expire: List<LocalReminderRecord>,
    /** The reminders that a process that is gone had claimed. */
    val abandon: List<LocalReminderRecord>,
) {
    /** True when the recovery has nothing to do. */
    val empty: Boolean get() = rearm.isEmpty() && expire.isEmpty() && abandon.isEmpty()
}

/**
 * The recovery of the reminders of this device.
 *
 * A recovery runs when the platform dropped what it held: after a restart of the device, after
 * the clock or the time zone changed, after the app was replaced and whenever the screen of the
 * reminders is opened. It never invents a notification and it never shows a reminder twice:
 *
 * - a reminder that still waits and whose moment is ahead is registered again;
 * - a reminder whose moment passed recently is registered again, so a reminder that the
 *   platform held back is still shown, late;
 * - a reminder whose moment passed longer ago than the grace is expired, so a stale reminder
 *   of last week never pops up today;
 * - a reminder that a process that is gone had claimed is abandoned: its outcome is not known,
 *   so it is recorded and never shown a second time.
 */
internal object LocalReminderRecovery {

    /** The longest time a reminder may be late and still be shown. */
    const val LATE_GRACE_MILLIS = 6L * 60L * 60L * 1000L

    /** The summary of a reminder that was missed for too long. */
    const val SUMMARY_EXPIRED = "the reminder was missed for longer than the grace of this device"

    /**
     * Computes what the recovery has to do.
     *
     * @param records every reminder the store knows, in any state.
     * @param nowMillis the moment of the recovery.
     * @param runningProcessId the identity of the process that runs the recovery.
     * @param graceMillis the longest time a reminder may be late and still be shown.
     */
    fun plan(
        records: List<LocalReminderRecord>,
        nowMillis: Long,
        runningProcessId: String,
        graceMillis: Long = LATE_GRACE_MILLIS,
    ): LocalReminderRecoveryPlan {
        val rearm = ArrayList<LocalReminderRecord>()
        val expire = ArrayList<LocalReminderRecord>()
        val abandon = ArrayList<LocalReminderRecord>()
        for (record in records) {
            when (record.state) {
                LocalReminderState.SCHEDULED -> {
                    val late = nowMillis - record.reminder.dueAtMillis
                    if (late <= graceMillis) rearm += record else expire += record
                }
                LocalReminderState.CLAIMED -> {
                    // A claim of the running process is a delivery that is in flight. It is
                    // left alone: the process that claimed it is the one that finishes it.
                    if (record.claimedBy != null && record.claimedBy != runningProcessId) abandon += record
                }
                else -> Unit
            }
        }
        return LocalReminderRecoveryPlan(rearm, expire, abandon)
    }
}
