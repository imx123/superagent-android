package superagent.android.nativeschedule

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The recovery of the reminders after the platform dropped what it held.
 *
 * The plan is pure, so it is checked without a device and without a framework: it is computed
 * from the records of the store and from the moment of the recovery.
 */
class LocalReminderRecoveryTest {

    @Test
    fun aReminderThatStillWaitsIsRegisteredAgain() {
        val directory = temporaryDirectory()
        try {
            val store = LocalReminderStore.isolated(directory)
            val ahead = add(store, "买牛奶", NOW + 60_000L)
            val late = add(store, "取快递", NOW - 60_000L)

            val plan = LocalReminderRecovery.plan(store.all(), NOW, PROCESS_A)

            assertEquals(
                setOf(ahead.reminder.id, late.reminder.id),
                plan.rearm.map { it.reminder.id }.toSet(),
            )
            assertTrue(plan.expire.isEmpty())
            assertTrue(plan.abandon.isEmpty())
            assertTrue(!plan.empty)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aReminderThatWasMissedForTooLongIsExpiredAndNeverShown() {
        val directory = temporaryDirectory()
        try {
            val store = LocalReminderStore.isolated(directory)
            val stale = add(store, "上周的提醒", NOW - LocalReminderRecovery.LATE_GRACE_MILLIS - 1L)

            val plan = LocalReminderRecovery.plan(store.all(), NOW, PROCESS_A)

            assertTrue(plan.rearm.isEmpty())
            assertEquals(listOf(stale.reminder.id), plan.expire.map { it.reminder.id })

            // The store ends the reminder without a notification, and the state is terminal.
            assertTrue(
                store.abort(
                    stale.reminder.id,
                    LocalReminderState.EXPIRED,
                    LocalReminderRecovery.SUMMARY_EXPIRED,
                    NOW,
                ),
            )
            assertEquals(LocalReminderState.EXPIRED, store.stateOf(stale.reminder.id))
            assertEquals(LocalReminderClaim.AlreadyFinished, store.claim(stale.reminder.id, PROCESS_A, NOW))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aClaimOfAProcessThatIsGoneIsAbandonedAndAClaimOfTheRunningProcessIsLeftAlone() {
        val directory = temporaryDirectory()
        try {
            val store = LocalReminderStore.isolated(directory)
            val foreign = add(store, "喂猫", NOW + 60_000L)
            val running = add(store, "吃药", NOW + 120_000L)
            assertTrue(store.claim(foreign.reminder.id, PROCESS_A, NOW) is LocalReminderClaim.Claimed)
            assertTrue(store.claim(running.reminder.id, PROCESS_B, NOW) is LocalReminderClaim.Claimed)

            val plan = LocalReminderRecovery.plan(store.all(), NOW + 1L, PROCESS_B)

            assertEquals(listOf(foreign.reminder.id), plan.abandon.map { it.reminder.id })
            assertTrue(plan.rearm.isEmpty())
            assertTrue(plan.expire.isEmpty())
            assertEquals(LocalReminderState.CLAIMED, store.stateOf(running.reminder.id))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aRecoveryOfAnEmptyDeviceHasNothingToDo() {
        val plan = LocalReminderRecovery.plan(emptyList(), NOW, PROCESS_A)
        assertTrue(plan.empty)
    }

    private fun add(store: LocalReminderStore, title: String, dueAtMillis: Long): LocalReminderRecord =
        requireNotNull(store.add(title, "", dueAtMillis, NOW, "key-$title-$dueAtMillis"))

    private fun temporaryDirectory(): File = Files.createTempDirectory("local-reminder-recovery").toFile()

    private companion object {
        /** The moment of the tests. */
        const val NOW = 1_800_000_000_000L

        /** The id of a process that is gone. */
        const val PROCESS_A = "process-a"

        /** The id of the process that runs the recovery. */
        const val PROCESS_B = "process-b"
    }
}
