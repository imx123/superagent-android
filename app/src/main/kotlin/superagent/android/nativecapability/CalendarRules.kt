package superagent.android.nativecapability

/**
 * The rules of the calendar of this device.
 *
 * The rules are pure Kotlin, so the bounds of a range and the shape of a new event can be
 * checked without a device. Nothing here reads or writes a calendar.
 */
internal object CalendarRules {

    /** The largest span one local view or one tool call may ask for. */
    const val MAX_RANGE_MILLIS = 31L * 24 * 60 * 60 * 1000

    /** The largest span one new event may cover. */
    const val MAX_EVENT_SPAN_MILLIS = 24L * 60 * 60 * 1000

    /** The largest number of rows one local view or one tool call may return. */
    const val MAX_ROWS = 50

    /** The largest title one new event may carry. */
    const val MAX_TITLE_LENGTH = 200

    const val RANGE_INVALID = "range-invalid"
    const val RANGE_TOO_WIDE = "range-too-wide"
    const val NO_CALENDAR = "no-calendar"
    const val BLANK_TITLE = "blank-title"
    const val TITLE_TOO_LONG = "title-too-long"

    /** The refusal of a range, or null when the range may be read. */
    fun rangeRefusal(startMillis: Long, endMillis: Long): String? = when {
        startMillis < 0 || endMillis < 0 -> RANGE_INVALID
        endMillis <= startMillis -> RANGE_INVALID
        endMillis - startMillis > MAX_RANGE_MILLIS -> RANGE_TOO_WIDE
        else -> null
    }

    /** The refusal of a new event, or null when the event may be written. */
    fun eventRefusal(draft: CalendarEventDraft): String? = when {
        draft.calendarId <= 0L -> NO_CALENDAR
        draft.title.isBlank() -> BLANK_TITLE
        draft.title.length > MAX_TITLE_LENGTH -> TITLE_TOO_LONG
        draft.startMillis < 0 || draft.endMillis < 0 -> RANGE_INVALID
        draft.endMillis <= draft.startMillis -> RANGE_INVALID
        draft.endMillis - draft.startMillis > MAX_EVENT_SPAN_MILLIS -> RANGE_TOO_WIDE
        else -> null
    }
}

/** One calendar of the device, as the provider of the platform reports it. */
internal data class CalendarSource(
    /** The real id of the calendar in the provider of the platform. */
    val id: Long,
    val displayName: String,
    val visible: Boolean,
)

/** One event of a calendar, as the local view and the local tool show it. */
internal data class CalendarEventRow(
    val startMillis: Long,
    val endMillis: Long,
    val title: String,
    val allDay: Boolean = false,
    val eventId: Long? = null,
)

/**
 * The draft of one new event.
 *
 * The draft carries no attendee, no reminder and no attachment: a new event of this app is a
 * block of time on the calendar the user selected, and it never sends an invitation.
 */
internal data class CalendarEventDraft(
    val calendarId: Long,
    val title: String,
    val startMillis: Long,
    val endMillis: Long,
    val timeZoneId: String?,
)
