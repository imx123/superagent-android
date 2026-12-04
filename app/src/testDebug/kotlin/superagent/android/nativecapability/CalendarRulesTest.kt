package superagent.android.nativecapability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The bounds of the calendar of this device. */
class CalendarRulesTest {

    private val day = 24L * 60 * 60 * 1000

    @Test
    fun aRangeHasToBeInsideTheLargestSpan() {
        assertNull(CalendarRules.rangeRefusal(0L, day))
        assertEquals(CalendarRules.RANGE_INVALID, CalendarRules.rangeRefusal(day, day))
        assertEquals(CalendarRules.RANGE_INVALID, CalendarRules.rangeRefusal(day, 0L))
        assertEquals(CalendarRules.RANGE_INVALID, CalendarRules.rangeRefusal(-1L, day))
        assertEquals(CalendarRules.RANGE_TOO_WIDE, CalendarRules.rangeRefusal(0L, 32 * day))
    }

    @Test
    fun aNewEventNeedsACalendarATitleAndAValidSpan() {
        assertNull(CalendarRules.eventRefusal(draft()))
        assertEquals(CalendarRules.NO_CALENDAR, CalendarRules.eventRefusal(draft(calendarId = 0L)))
        assertEquals(CalendarRules.BLANK_TITLE, CalendarRules.eventRefusal(draft(title = "   ")))
        assertEquals(
            CalendarRules.TITLE_TOO_LONG,
            CalendarRules.eventRefusal(draft(title = "x".repeat(CalendarRules.MAX_TITLE_LENGTH + 1))),
        )
        assertEquals(CalendarRules.RANGE_INVALID, CalendarRules.eventRefusal(draft(endMillis = 0L)))
        assertEquals(CalendarRules.RANGE_TOO_WIDE, CalendarRules.eventRefusal(draft(endMillis = 2 * day)))
    }

    private fun draft(
        calendarId: Long = 7L,
        title: String = "牙医",
        startMillis: Long = 1_000L,
        endMillis: Long = 1_000L + 3_600_000L,
    ) = CalendarEventDraft(calendarId, title, startMillis, endMillis, "Asia/Shanghai")
}
