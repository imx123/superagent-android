package superagent.android.nativeschedule

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The selection of the scheduler of a reminder.
 *
 * The selection is pure, so it is checked without a device and without a framework. The case
 * that matters most is the denied special access of the exact alarms: the reminder has to fall
 * back to the best effort work of the platform and the screen has to say that the moment is
 * approximate.
 */
class LocalReminderCapabilityTest {

    @Test
    fun aDeniedExactAlarmAccessFallsBackToTheBestEffortWork() {
        val capability = LocalReminderCapabilities.decide(
            apiLevel = 34,
            alarmManagerAvailable = true,
            exactAccessGranted = false,
        )

        assertFalse(capability.exactAlarms)
        assertEquals(LocalReminderCapabilities.REASON_EXACT_ACCESS_DENIED, capability.reason)
        assertEquals(LocalReminderMode.APPROXIMATE, capability.mode)
    }

    @Test
    fun anExactAlarmAccessThatCannotBeReadIsNeverReadAsAGrant() {
        val capability = LocalReminderCapabilities.decide(
            apiLevel = 31,
            alarmManagerAvailable = true,
            exactAccessGranted = false,
            exactAccessThrew = true,
        )

        assertFalse(capability.exactAlarms)
        assertEquals(LocalReminderCapabilities.REASON_EXACT_ACCESS_UNKNOWN, capability.reason)
        assertEquals(LocalReminderMode.APPROXIMATE, capability.mode)
    }

    @Test
    fun aGrantedExactAlarmAccessSelectsTheExactAlarm() {
        val capability = LocalReminderCapabilities.decide(
            apiLevel = 36,
            alarmManagerAvailable = true,
            exactAccessGranted = true,
        )

        assertTrue(capability.exactAlarms)
        assertEquals(LocalReminderCapabilities.REASON_EXACT_ACCESS_GRANTED, capability.reason)
        assertEquals(LocalReminderMode.EXACT, capability.mode)
    }

    @Test
    fun aDeviceBelowTheSpecialAccessNeedsNoGrant() {
        val capability = LocalReminderCapabilities.decide(
            apiLevel = 30,
            alarmManagerAvailable = true,
            exactAccessGranted = false,
        )

        assertTrue(capability.exactAlarms)
        assertEquals(LocalReminderCapabilities.REASON_LEGACY_EXACT, capability.reason)
    }

    @Test
    fun aDeviceWithoutAnAlarmManagerNeverClaimsAnExactMoment() {
        val capability = LocalReminderCapabilities.decide(
            apiLevel = 24,
            alarmManagerAvailable = false,
            exactAccessGranted = true,
        )

        assertFalse(capability.exactAlarms)
        assertEquals(LocalReminderCapabilities.REASON_NO_ALARM_MANAGER, capability.reason)
    }

    @Test
    fun aRefusedAlarmDegradesToTheBestEffortWorkAndKeepsTheReasonOfADeniedAccess() {
        val granted = LocalReminderCapabilities.decide(36, true, true)
        val degraded = LocalReminderCapabilities.degrade(granted)
        assertFalse(degraded.exactAlarms)
        assertEquals(LocalReminderCapabilities.REASON_ALARM_REFUSED, degraded.reason)

        val denied = LocalReminderCapabilities.decide(36, true, false)
        val kept = LocalReminderCapabilities.degrade(denied)
        assertFalse(kept.exactAlarms)
        assertEquals(LocalReminderCapabilities.REASON_EXACT_ACCESS_DENIED, kept.reason)
    }
}
