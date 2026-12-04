package superagent.android.nativecapability

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CalendarContract

/**
 * The calendar of this device, through the official provider of the platform.
 *
 * Every read and every write checks the permission of the platform right before it runs, so a
 * permission the user took back in the system settings makes the next call fail instead of
 * returning stale data. The store returns the real ids of the provider: the calendar the user
 * selected is the calendar the provider knows.
 *
 * The store is used by the screen of the native tools and by the one local device tool. It is
 * never used to write from a turn of a local task.
 */
internal class DeviceCalendarStore(context: Context) {

    private val appContext = context.applicationContext

    fun hasReadPermission(): Boolean = has(Manifest.permission.READ_CALENDAR)

    fun hasWritePermission(): Boolean = has(Manifest.permission.WRITE_CALENDAR)

    /** The calendars the provider of the platform reports. Empty without the read permission. */
    fun calendars(): List<CalendarSource> {
        if (!hasReadPermission()) return emptyList()
        val rows = mutableListOf<CalendarSource>()
        runCatching {
            appContext.contentResolver.query(
                CalendarContract.Calendars.CONTENT_URI,
                arrayOf(
                    CalendarContract.Calendars._ID,
                    CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
                    CalendarContract.Calendars.VISIBLE,
                ),
                null,
                null,
                CalendarContract.Calendars.CALENDAR_DISPLAY_NAME,
            )?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow(CalendarContract.Calendars._ID)
                val nameIndex = cursor.getColumnIndexOrThrow(CalendarContract.Calendars.CALENDAR_DISPLAY_NAME)
                val visibleIndex = cursor.getColumnIndexOrThrow(CalendarContract.Calendars.VISIBLE)
                while (cursor.moveToNext() && rows.size < MAX_CALENDARS) {
                    rows += CalendarSource(
                        id = cursor.getLong(idIndex),
                        displayName = cursor.getString(nameIndex).orEmpty(),
                        visible = cursor.getInt(visibleIndex) != 0,
                    )
                }
            }
        }
        return rows
    }

    /**
     * The events of one calendar inside one range.
     *
     * The result is null when the permission is missing or the provider failed, so the caller
     * can tell an empty calendar from a calendar it may not read any more. At most [limit] rows
     * are returned and the limit is never larger than [CalendarRules.MAX_ROWS].
     */
    fun events(calendarId: Long, startMillis: Long, endMillis: Long, limit: Int): List<CalendarEventRow>? {
        if (!hasReadPermission()) return null
        if (CalendarRules.rangeRefusal(startMillis, endMillis) != null) return null
        if (calendarId <= 0L) return null
        val bounded = limit.coerceIn(1, CalendarRules.MAX_ROWS)
        val rows = mutableListOf<CalendarEventRow>()
        return try {
            appContext.contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(
                    CalendarContract.Events.DTSTART,
                    CalendarContract.Events.DTEND,
                    CalendarContract.Events.TITLE,
                ),
                "${CalendarContract.Events.CALENDAR_ID} = ? AND " +
                    "${CalendarContract.Events.DELETED} = 0 AND " +
                    "${CalendarContract.Events.DTSTART} < ? AND " +
                    "${CalendarContract.Events.DTEND} > ?",
                arrayOf(calendarId.toString(), endMillis.toString(), startMillis.toString()),
                "${CalendarContract.Events.DTSTART} ASC",
            )?.use { cursor ->
                val startIndex = cursor.getColumnIndexOrThrow(CalendarContract.Events.DTSTART)
                val endIndex = cursor.getColumnIndexOrThrow(CalendarContract.Events.DTEND)
                val titleIndex = cursor.getColumnIndexOrThrow(CalendarContract.Events.TITLE)
                while (cursor.moveToNext() && rows.size < bounded) {
                    val start = cursor.getLong(startIndex)
                    // An event without an end is an all day event of one day in the provider.
                    val end = if (cursor.isNull(endIndex)) start + ONE_DAY_MILLIS else cursor.getLong(endIndex)
                    rows += CalendarEventRow(
                        startMillis = start,
                        endMillis = end,
                        title = cursor.getString(titleIndex).orEmpty(),
                    )
                }
            }
            rows
        } catch (failure: Exception) {
            null
        }
    }

    /**
     * Writes one new event on the calendar the user selected.
     *
     * The draft carries no attendee, so the event never sends an invitation. The result is the
     * id the provider gave the event, or null when the write permission is missing, the draft
     * is not valid or the provider refused the write.
     */
    fun insertEvent(draft: CalendarEventDraft): Long? {
        if (!hasWritePermission()) return null
        if (CalendarRules.eventRefusal(draft) != null) return null
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, draft.calendarId)
            put(CalendarContract.Events.TITLE, draft.title)
            put(CalendarContract.Events.DTSTART, draft.startMillis)
            put(CalendarContract.Events.DTEND, draft.endMillis)
            put(CalendarContract.Events.EVENT_TIMEZONE, draft.timeZoneId ?: java.util.TimeZone.getDefault().id)
            put(CalendarContract.Events.HAS_ATTENDEE_DATA, 0)
        }
        return try {
            val uri = appContext.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values)
            uri?.lastPathSegment?.toLongOrNull()
        } catch (failure: Exception) {
            null
        }
    }

    private fun has(permission: String): Boolean =
        appContext.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

    private companion object {
        const val MAX_CALENDARS = 50
        const val ONE_DAY_MILLIS = 24L * 60 * 60 * 1000
    }
}
