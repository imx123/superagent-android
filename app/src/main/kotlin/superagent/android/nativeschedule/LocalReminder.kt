package superagent.android.nativeschedule

/**
 * The state of one reminder of this device.
 *
 * A state is terminal as soon as it is neither [SCHEDULED] nor [CLAIMED]. A terminal state is
 * never left, so a reminder that was shown once is never shown a second time, whatever the
 * platform redelivers.
 */
internal enum class LocalReminderState(val wire: String) {
    /** The reminder waits for the platform. */
    SCHEDULED("scheduled"),

    /** The reminder was claimed durably. Its notification may be in flight. */
    CLAIMED("claimed"),

    /** The notification of the reminder was handed to the platform. */
    DELIVERED("delivered"),

    /** The notification could not be posted. The reason is the summary of the record. */
    UNDELIVERED("undelivered"),

    /** The person cancelled the reminder before it was claimed. */
    CANCELLED("cancelled"),

    /** The reminder was missed for longer than the grace of this device. */
    EXPIRED("expired"),

    /** The process died while the reminder was claimed. Its outcome is not known. */
    ABANDONED("abandoned"),
    ;

    /** True when the state is never left again. */
    val terminal: Boolean get() = this != SCHEDULED && this != CLAIMED

    companion object {
        /** The state of a line of the log, or null when the line is not a state. */
        fun of(wire: String?): LocalReminderState? = values().firstOrNull { it.wire == wire }
    }
}

/**
 * The way the platform was asked to wake this device for a reminder.
 *
 * [EXACT] is an exact alarm of [android.app.AlarmManager]. [APPROXIMATE] is the best effort
 * work of the platform: the reminder is shown, but the moment is not guaranteed.
 */
internal enum class LocalReminderMode(val wire: String) {
    /** An exact alarm of the platform. */
    EXACT("exact"),

    /** The best effort work of the platform. */
    APPROXIMATE("approximate"),
    ;

    companion object {
        /** The mode of a line of the log, or null when the line is not a mode. */
        fun of(wire: String?): LocalReminderMode? = values().firstOrNull { it.wire == wire }
    }
}

/**
 * One reminder of this device.
 *
 * The reminder is app owned: it was typed and confirmed by the person who holds the phone. It
 * never comes from a notification, from a message of another app, from a page of the web or
 * from a model. The id is app owned and it never names anything outside of this device.
 */
internal data class LocalReminder(
    /** The app owned id of the reminder. */
    val id: String,
    /** The number of the reminder. It is the number of its alarm and of its notification. */
    val sequence: Long,
    /** The words the person typed. */
    val title: String,
    /** The note the person typed. It may be empty. */
    val note: String,
    /** The moment the reminder is due, in milliseconds since the epoch. */
    val dueAtMillis: Long,
    /** The moment the reminder was confirmed. */
    val createdAtMillis: Long,
    /** The key that makes a repeated confirmation idempotent. It may be empty. */
    val idempotencyKey: String,
)

/** One reminder of this device with everything the store knows about it. */
internal data class LocalReminderRecord(
    /** The reminder itself. */
    val reminder: LocalReminder,
    /** The state of the reminder. */
    val state: LocalReminderState,
    /** The way the platform was asked to wake this device, when it was asked. */
    val mode: LocalReminderMode?,
    /** The process that claimed the reminder, when it was claimed. */
    val claimedBy: String?,
    /** The moment the reminder was claimed. */
    val claimedAtMillis: Long,
    /** The moment the reminder left [LocalReminderState.SCHEDULED] for a terminal state. */
    val endedAtMillis: Long,
    /** The short, sanitized summary of the outcome. It is empty while the reminder waits. */
    val summary: String,
) {
    /** True when the reminder still waits for the platform. */
    val pending: Boolean get() = !state.terminal
}

/** The answer of the store to a request to show a reminder. */
internal sealed interface LocalReminderClaim {
    /** The caller owns the reminder and may post its notification exactly once. */
    data class Claimed(val record: LocalReminderRecord) : LocalReminderClaim

    /** The reminder is not known to this device. */
    data object Unknown : LocalReminderClaim

    /** The reminder was claimed before, so it is never shown a second time. */
    data object AlreadyClaimed : LocalReminderClaim

    /** The reminder already ended, so it is never shown. */
    data object AlreadyFinished : LocalReminderClaim
}

/** The answer of the store to a cancel of a reminder. */
internal sealed interface LocalReminderCancel {
    /** The reminder was cancelled and the platform may drop its registrations. */
    data object Cancelled : LocalReminderCancel

    /** The reminder was cancelled before. The call has no second effect. */
    data object AlreadyCancelled : LocalReminderCancel

    /** The reminder is not known to this device. */
    data object Unknown : LocalReminderCancel

    /** The reminder was claimed already. The notification is left to the claimer. */
    data object AlreadyClaimed : LocalReminderCancel

    /** The reminder ended already in another terminal state. */
    data object AlreadyFinished : LocalReminderCancel
}

/** The answer of the store to a draft of the person. */
internal sealed interface LocalReminderDraft {
    /** The draft may become a reminder. */
    data class Accepted(
        /** The words of the person, trimmed. */
        val title: String,
        /** The note of the person, trimmed. */
        val note: String,
        /** The moment the reminder is due. */
        val dueAtMillis: Long,
    ) : LocalReminderDraft

    /** The draft may not become a reminder. The reason is a fixed code. */
    data class Refused(val reason: String) : LocalReminderDraft
}

/**
 * The rules of a reminder of this device.
 *
 * The rules are pure, so they are checked without a device and without a framework.
 */
internal object LocalReminderRules {

    /** The largest accepted length of the words of the person. */
    const val MAX_TITLE_LENGTH = 80

    /** The largest accepted length of the note of the person. */
    const val MAX_NOTE_LENGTH = 200

    /** The shortest distance between the confirmation and the moment of the reminder. */
    const val MIN_LEAD_MILLIS = 60_000L

    /** The longest distance between the confirmation and the moment of the reminder. */
    const val MAX_LEAD_MILLIS = 366L * 24L * 60L * 60L * 1000L

    /** The refusal of words that are empty. */
    const val REFUSED_BLANK_TITLE = "blank-title"

    /** The refusal of words that are too long. */
    const val REFUSED_TITLE_TOO_LONG = "title-too-long"

    /** The refusal of a note that is too long. */
    const val REFUSED_NOTE_TOO_LONG = "note-too-long"

    /** The refusal of a moment that already passed. */
    const val REFUSED_DUE_IN_PAST = "due-in-past"

    /** The refusal of a moment that is too close. */
    const val REFUSED_DUE_TOO_SOON = "due-too-soon"

    /** The refusal of a moment that is too far away. */
    const val REFUSED_DUE_TOO_FAR = "due-too-far"

    /** The refusal of a moment that is not a number of milliseconds. */
    const val REFUSED_INVALID_DUE = "invalid-due"

    /**
     * Checks the draft of the person.
     *
     * The words are trimmed and a control character becomes a space, so a reminder never
     * carries a line break or a character that a notification cannot show.
     */
    fun draft(title: String, note: String, dueAtMillis: Long, nowMillis: Long): LocalReminderDraft {
        val cleanTitle = clean(title)
        val cleanNote = clean(note)
        if (cleanTitle.isEmpty()) return LocalReminderDraft.Refused(REFUSED_BLANK_TITLE)
        if (cleanTitle.length > MAX_TITLE_LENGTH) return LocalReminderDraft.Refused(REFUSED_TITLE_TOO_LONG)
        if (cleanNote.length > MAX_NOTE_LENGTH) return LocalReminderDraft.Refused(REFUSED_NOTE_TOO_LONG)
        if (dueAtMillis <= 0L) return LocalReminderDraft.Refused(REFUSED_INVALID_DUE)
        val lead = dueAtMillis - nowMillis
        if (lead < 0L) return LocalReminderDraft.Refused(REFUSED_DUE_IN_PAST)
        if (lead < MIN_LEAD_MILLIS) return LocalReminderDraft.Refused(REFUSED_DUE_TOO_SOON)
        if (lead > MAX_LEAD_MILLIS) return LocalReminderDraft.Refused(REFUSED_DUE_TOO_FAR)
        return LocalReminderDraft.Accepted(cleanTitle, cleanNote, dueAtMillis)
    }

    /** Replaces every control character by a space and trims the text. */
    fun clean(value: String): String = buildString {
        for (character in value) {
            if (character.isISOControl()) append(' ') else append(character)
        }
    }.trim()

    /** Bounds a summary, so a record never carries a long text. */
    fun sanitize(summary: String): String {
        val cleaned = clean(summary)
        return if (cleaned.length <= MAX_SUMMARY_LENGTH) cleaned else cleaned.take(MAX_SUMMARY_LENGTH)
    }

    /** The largest accepted length of the summary of an outcome. */
    const val MAX_SUMMARY_LENGTH = 200
}

/**
 * The stable identities of a reminder.
 *
 * Every name and every number of a reminder is derived from the durable record of the store,
 * so the work of the platform, the alarm of the platform and the notification of the platform
 * of one reminder are the same across a new process, and a cancel always finds what a
 * registration left behind.
 */
internal object LocalReminderIdentity {

    /** The prefix of the id of a reminder. */
    const val PREFIX = "rem_"

    /** The action of the broadcast that wakes this device for a reminder. */
    const val ACTION_FIRE = "superagent.android.nativeschedule.action.FIRE"

    /** The extra of the broadcast that carries the id of the reminder. */
    const val EXTRA_REMINDER_ID = "superagent.android.nativeschedule.extra.REMINDER_ID"

    /** The extra of the work that carries the id of the reminder. */
    const val KEY_REMINDER_ID = "reminderId"

    /** The prefix of the unique name of the work of a reminder. */
    const val WORK_NAME_PREFIX = "superagent.android.nativeschedule.reminder."

    /** The largest number of an alarm of the platform. */
    const val MAX_REQUEST_CODE = 1_000_000_000

    /** The first number of the notifications of the reminders. */
    const val NOTIFICATION_ID_BASE = 700_000_000

    /** The span of the numbers of the notifications of the reminders. */
    const val NOTIFICATION_ID_SPAN = 100_000_000

    /** The unique name of the work of the platform that belongs to a reminder. */
    fun uniqueWorkName(reminderId: String): String = WORK_NAME_PREFIX + reminderId

    /**
     * The number of the pending intent of the alarm of a reminder.
     *
     * The number is derived from the durable sequence of the reminder, so a new process
     * cancels the very alarm that an older process registered.
     */
    fun alarmRequestCode(sequence: Long): Int {
        val bounded = if (sequence <= 0L) 0L else sequence
        return (((bounded - 1L) % MAX_REQUEST_CODE).toInt()) + 1
    }

    /**
     * The number of the notification of a reminder.
     *
     * The number is stable for the life of the reminder and it lives in a range of its own, so
     * a notification of a reminder never replaces the notification of another feature and a
     * second post of the same reminder replaces the first one instead of adding a second one.
     */
    fun notificationId(sequence: Long): Int =
        NOTIFICATION_ID_BASE + (alarmRequestCode(sequence) % NOTIFICATION_ID_SPAN)


}
