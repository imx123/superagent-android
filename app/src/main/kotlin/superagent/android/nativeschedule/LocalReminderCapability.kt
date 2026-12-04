package superagent.android.nativeschedule

/**
 * What this device may do for the moment of a reminder.
 *
 * The capability is read from the platform and it never asks the platform for a privilege by
 * itself: the special access of the exact alarms is granted by the person in the settings of
 * the system, and the capability only reports what the platform says right now.
 */
internal data class LocalReminderCapability(
    /** True when an exact alarm may be registered on this device right now. */
    val exactAlarms: Boolean,
    /** The fixed code that explains the answer. */
    val reason: String,
) {
    /** The way the platform is asked to wake this device. */
    val mode: LocalReminderMode
        get() = if (exactAlarms) LocalReminderMode.EXACT else LocalReminderMode.APPROXIMATE
}

/**
 * The selection of the scheduler of a reminder.
 *
 * The selection is pure: it takes what the platform reported and it answers what this device
 * may do, so it is checked without a device and without a framework.
 *
 * From Android 12 (API 31) an exact alarm needs the special access
 * `SCHEDULE_EXACT_ALARM`. When the access is denied, or when the platform cannot be asked, the
 * reminder falls back to the best effort work of the platform and the screen says that the
 * moment is approximate. Below API 31 no special access exists, so an exact alarm is available
 * whenever the platform has an alarm manager.
 */
internal object LocalReminderCapabilities {

    /** The first API level that gates an exact alarm behind a special access. */
    const val EXACT_ALARM_ACCESS_API = 31

    /** The platform of this device has no alarm manager. */
    const val REASON_NO_ALARM_MANAGER = "no-alarm-manager"

    /** The platform of this device asks for no special access for an exact alarm. */
    const val REASON_LEGACY_EXACT = "legacy-exact"

    /** The person granted the special access of the exact alarms. */
    const val REASON_EXACT_ACCESS_GRANTED = "exact-access-granted"

    /** The person did not grant the special access of the exact alarms. */
    const val REASON_EXACT_ACCESS_DENIED = "exact-access-denied"

    /** The platform could not be asked whether the special access is granted. */
    const val REASON_EXACT_ACCESS_UNKNOWN = "exact-access-unknown"

    /** The alarm of the platform was refused although the access was granted. */
    const val REASON_ALARM_REFUSED = "alarm-refused"

    /**
     * Decides what this device may do for the moment of a reminder.
     *
     * @param apiLevel the API level of the device.
     * @param alarmManagerAvailable true when the platform has an alarm manager.
     * @param exactAccessGranted what `canScheduleExactAlarms()` answered, when it could be asked.
     * @param exactAccessThrew true when the platform could not be asked at all.
     */
    fun decide(
        apiLevel: Int,
        alarmManagerAvailable: Boolean,
        exactAccessGranted: Boolean,
        exactAccessThrew: Boolean = false,
    ): LocalReminderCapability {
        if (!alarmManagerAvailable) {
            return LocalReminderCapability(false, REASON_NO_ALARM_MANAGER)
        }
        if (apiLevel < EXACT_ALARM_ACCESS_API) {
            return LocalReminderCapability(true, REASON_LEGACY_EXACT)
        }
        if (exactAccessThrew) {
            // An answer that could not be read is never read as a grant: the reminder is
            // registered as best effort instead of asking the platform for a privilege that
            // may not be there.
            return LocalReminderCapability(false, REASON_EXACT_ACCESS_UNKNOWN)
        }
        return if (exactAccessGranted) {
            LocalReminderCapability(true, REASON_EXACT_ACCESS_GRANTED)
        } else {
            LocalReminderCapability(false, REASON_EXACT_ACCESS_DENIED)
        }
    }

    /**
     * The capability of a device whose exact alarm was refused although the access was granted.
     *
     * The refusal of the platform is never turned into a retry of the privilege: the reminder
     * is registered as best effort and the screen says that the moment is approximate.
     */
    fun degrade(current: LocalReminderCapability): LocalReminderCapability =
        LocalReminderCapability(false, if (current.exactAlarms) REASON_ALARM_REFUSED else current.reason)
}
