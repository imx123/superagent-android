package superagent.android.nativeschedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The identity of the work, of the alarm and of the notification of a reminder.
 *
 * A cancel has to find exactly what a registration left behind, in the same process and in a
 * new one, so every name and every number is derived from the durable sequence of the reminder
 * and nothing is derived from the moment or from the memory of a process.
 */
class LocalReminderIdentityTest {

    @Test
    fun theQueueNameAndTheAlarmNumberOfAReminderAreTheSameInANewProcess() {
        val first = LocalReminderIdentity.uniqueWorkName("rem_a")
        val second = LocalReminderIdentity.uniqueWorkName("rem_a")
        assertEquals(first, second)
        assertEquals(LocalReminderIdentity.WORK_NAME_PREFIX + "rem_a", first)
        assertNotEquals(first, LocalReminderIdentity.uniqueWorkName("rem_b"))

        val code = LocalReminderIdentity.alarmRequestCode(42L)
        assertEquals(code, LocalReminderIdentity.alarmRequestCode(42L))
        assertTrue(code > 0)
        assertNotEquals(code, LocalReminderIdentity.alarmRequestCode(43L))
    }

    @Test
    fun theAlarmNumberAndTheNotificationNumberStayInsideTheirRange() {
        for (sequence in longArrayOf(1L, 2L, 999L, LocalReminderIdentity.MAX_REQUEST_CODE.toLong(), LocalReminderIdentity.MAX_REQUEST_CODE + 1L)) {
            val code = LocalReminderIdentity.alarmRequestCode(sequence)
            assertTrue("alarm code of $sequence", code in 1..LocalReminderIdentity.MAX_REQUEST_CODE)
            val notification = LocalReminderIdentity.notificationId(sequence)
            assertTrue("notification id of $sequence", notification > 0)
            assertTrue(
                "notification id of $sequence",
                notification < LocalReminderIdentity.NOTIFICATION_ID_BASE + LocalReminderIdentity.NOTIFICATION_ID_SPAN,
            )
        }
        // A sequence that was never handed out never produces a negative number.
        assertEquals(0, LocalReminderIdentity.alarmRequestCode(0L))
    }

    @Test
    fun theNotificationOfOneReminderIsStableAndNeverTheNumberOfAnotherOne() {
        val first = LocalReminderIdentity.notificationId(7L)
        assertEquals(first, LocalReminderIdentity.notificationId(7L))
        assertNotEquals(first, LocalReminderIdentity.notificationId(8L))
        // The number of a notification is not the number of an alarm of the platform.
        assertNotEquals(LocalReminderIdentity.alarmRequestCode(7L), first)
    }

}
