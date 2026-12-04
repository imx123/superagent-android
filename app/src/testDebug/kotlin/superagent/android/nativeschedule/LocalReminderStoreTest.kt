package superagent.android.nativeschedule

import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The durable behaviour of the reminders of this device.
 *
 * The store is the authority of a reminder: it decides whether a reminder may still be shown,
 * it keeps a claim across a new process and it refuses a second claim whatever the platform
 * redelivers. Nothing of this needs a device or a framework.
 */
class LocalReminderStoreTest {

    @Test
    fun aReminderIsClaimedOnceWhateverRacesForIt() {
        val directory = temporaryDirectory()
        try {
            val store = LocalReminderStore.isolated(directory)
            val reminder = add(store, "买牛奶", DUE)

            // The alarm of the platform and the work of the platform hand the same reminder to
            // the delivery at the same moment. Exactly one of them owns it.
            val first = store.claim(reminder.id, PROCESS_A, NOW)
            val second = store.claim(reminder.id, PROCESS_B, NOW)
            assertTrue(first is LocalReminderClaim.Claimed)
            assertEquals(LocalReminderClaim.AlreadyClaimed, second)

            // Only the owner of the claim may end the reminder.
            assertFalse(store.finish(reminder.id, PROCESS_B, LocalReminderState.DELIVERED, "posted", NOW))
            assertEquals(LocalReminderState.CLAIMED, store.stateOf(reminder.id))
            assertTrue(store.finish(reminder.id, PROCESS_A, LocalReminderState.DELIVERED, "posted", NOW + 1L))
            assertEquals(LocalReminderState.DELIVERED, store.stateOf(reminder.id))

            // A reminder that ended is never claimed again and never ended again.
            assertEquals(LocalReminderClaim.AlreadyFinished, store.claim(reminder.id, PROCESS_C, NOW + 2L))
            assertFalse(store.finish(reminder.id, PROCESS_A, LocalReminderState.UNDELIVERED, "late", NOW + 3L))
            assertEquals(LocalReminderState.DELIVERED, store.stateOf(reminder.id))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aReminderWhoseNotificationWasRefusedIsNeverRecordedAsDelivered() {
        val directory = temporaryDirectory()
        try {
            val store = LocalReminderStore.isolated(directory)
            val reminder = add(store, "交房租", DUE)
            assertTrue(store.claim(reminder.id, PROCESS_A, NOW) is LocalReminderClaim.Claimed)

            assertTrue(
                store.finish(
                    reminder.id,
                    PROCESS_A,
                    LocalReminderState.UNDELIVERED,
                    "notification-denied:" + LocalReminderNotifier.REASON_PERMISSION_DENIED,
                    NOW + 1L,
                ),
            )
            val record = requireNotNull(store.get(reminder.id))
            assertEquals(LocalReminderState.UNDELIVERED, record.state)
            assertTrue(record.summary.contains(LocalReminderNotifier.REASON_PERMISSION_DENIED))
            assertEquals(LocalReminderClaim.AlreadyFinished, store.claim(reminder.id, PROCESS_B, NOW + 2L))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aCancelIsIdempotentAndNeverTouchesAClaimedReminder() {
        val directory = temporaryDirectory()
        try {
            val store = LocalReminderStore.isolated(directory)
            val cancelled = add(store, "取快递", DUE)
            val claimed = add(store, "接电话", DUE + 60_000L)

            assertEquals(LocalReminderCancel.Cancelled, store.cancel(cancelled.id, NOW))
            assertEquals(LocalReminderCancel.AlreadyCancelled, store.cancel(cancelled.id, NOW + 1L))
            assertEquals(LocalReminderState.CANCELLED, store.stateOf(cancelled.id))
            // A cancelled reminder is never claimed, so it is never shown.
            assertEquals(LocalReminderClaim.AlreadyFinished, store.claim(cancelled.id, PROCESS_A, NOW + 2L))

            assertTrue(store.claim(claimed.id, PROCESS_A, NOW) is LocalReminderClaim.Claimed)
            assertEquals(LocalReminderCancel.AlreadyClaimed, store.cancel(claimed.id, NOW + 3L))
            assertEquals(LocalReminderState.CLAIMED, store.stateOf(claimed.id))

            assertEquals(LocalReminderCancel.Unknown, store.cancel("rem_unknown", NOW))

            // A reminder that ended in another terminal state is not cancelled a second time.
            assertTrue(store.finish(claimed.id, PROCESS_A, LocalReminderState.DELIVERED, "posted", NOW + 4L))
            assertEquals(LocalReminderCancel.AlreadyFinished, store.cancel(claimed.id, NOW + 5L))
            assertEquals(LocalReminderState.DELIVERED, store.stateOf(claimed.id))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aConfirmedReminderAndItsClaimSurviveANewProcess() {
        val directory = temporaryDirectory()
        try {
            val store = LocalReminderStore.isolated(directory)
            val reminder = add(store, "吃药", DUE)
            assertTrue(store.recordMode(reminder.id, LocalReminderMode.EXACT))
            assertTrue(store.claim(reminder.id, PROCESS_A, NOW) is LocalReminderClaim.Claimed)

            // A new process reads the log again and finds the reminder, its mode and its claim.
            val restarted = LocalReminderStore.isolated(directory)
            val record = requireNotNull(restarted.get(reminder.id))
            assertEquals("吃药", record.reminder.title)
            assertEquals(DUE, record.reminder.dueAtMillis)
            assertEquals(LocalReminderMode.EXACT, record.mode)
            assertEquals(LocalReminderState.CLAIMED, record.state)
            assertEquals(LocalReminderClaim.AlreadyClaimed, restarted.claim(reminder.id, PROCESS_B, NOW + 1L))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun theSameConfirmationNeverRecordsASecondReminder() {
        val directory = temporaryDirectory()
        try {
            val store = LocalReminderStore.isolated(directory)
            val key = "reminder-confirmation-one"
            val first = requireNotNull(store.add("买牛奶", "", DUE, NOW, key))
            val second = requireNotNull(store.add("买牛奶", "", DUE, NOW + 1L, key))

            assertEquals(first.reminder.id, second.reminder.id)
            assertEquals(1, store.all().size)
            // Another moment is another reminder, even with the same words.
            val other = requireNotNull(store.add("买牛奶", "", DUE + 60_000L, NOW, key + "-other"))
            assertEquals(2, store.all().size)
            assertEquals(first.reminder.sequence + 1L, other.reminder.sequence)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aClaimOfAProcessThatIsGoneIsAbandonedAndNeverShownAgain() {
        val directory = temporaryDirectory()
        try {
            val store = LocalReminderStore.isolated(directory)
            val reminder = add(store, "喂猫", DUE)
            assertTrue(store.claim(reminder.id, PROCESS_A, NOW) is LocalReminderClaim.Claimed)

            val restarted = LocalReminderStore.isolated(directory)
            assertEquals(1, restarted.abandonForeignClaims(PROCESS_B, NOW + 1L))
            assertEquals(LocalReminderState.ABANDONED, restarted.stateOf(reminder.id))
            assertEquals(LocalReminderClaim.AlreadyFinished, restarted.claim(reminder.id, PROCESS_B, NOW + 2L))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aLineThatWasNotCommittedIsDroppedAndNeverBecomesAClaim() {
        val directory = temporaryDirectory()
        try {
            val store = LocalReminderStore.isolated(directory)
            val reminder = add(store, "关窗", DUE)
            val log = File(directory, LocalReminderStore.LOG_FILE_NAME)
            val torn = "C\t${reminder.id}\t${"00".repeat(8)}\t$NOW"
            log.appendBytes(torn.toByteArray(StandardCharsets.UTF_8))

            val restarted = LocalReminderStore.isolated(directory)
            assertEquals(LocalReminderState.SCHEDULED, restarted.stateOf(reminder.id))
            assertTrue(restarted.claim(reminder.id, PROCESS_A, NOW + 1L) is LocalReminderClaim.Claimed)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun theModeOfAReminderThatEndedIsNeverRewritten() {
        val directory = temporaryDirectory()
        try {
            val store = LocalReminderStore.isolated(directory)
            val reminder = add(store, "倒垃圾", DUE)
            assertTrue(store.recordMode(reminder.id, LocalReminderMode.EXACT))
            assertEquals(LocalReminderCancel.Cancelled, store.cancel(reminder.id, NOW))
            assertFalse(store.recordMode(reminder.id, LocalReminderMode.APPROXIMATE))
            assertEquals(LocalReminderMode.EXACT, requireNotNull(store.get(reminder.id)).mode)
            assertFalse(store.recordMode("rem_unknown", LocalReminderMode.EXACT))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun theSameTextAndTimeCanBeConfirmedAgainAfterCancellation() {
        val directory = temporaryDirectory()
        try {
            val store = LocalReminderStore.isolated(directory)
            val first = requireNotNull(store.add("买牛奶", "", DUE, NOW, "confirmation-one"))
            assertEquals(LocalReminderCancel.Cancelled, store.cancel(first.id, NOW))
            val second = requireNotNull(store.add("买牛奶", "", DUE, NOW, "confirmation-two"))
            assertTrue(first.id != second.id)
            assertEquals(LocalReminderState.SCHEDULED, second.state)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aDraftThatThePersonDidNotFillIsRefused() {
        assertEquals(
            LocalReminderDraft.Refused(LocalReminderRules.REFUSED_BLANK_TITLE),
            LocalReminderRules.draft("   ", "", DUE, NOW),
        )
        assertEquals(
            LocalReminderDraft.Refused(LocalReminderRules.REFUSED_DUE_IN_PAST),
            LocalReminderRules.draft("买牛奶", "", NOW - 1L, NOW),
        )
        assertEquals(
            LocalReminderDraft.Refused(LocalReminderRules.REFUSED_DUE_TOO_SOON),
            LocalReminderRules.draft("买牛奶", "", NOW + 1_000L, NOW),
        )
        assertEquals(
            LocalReminderDraft.Refused(LocalReminderRules.REFUSED_DUE_TOO_FAR),
            LocalReminderRules.draft("买牛奶", "", NOW + LocalReminderRules.MAX_LEAD_MILLIS + 1L, NOW),
        )
        assertEquals(
            LocalReminderDraft.Refused(LocalReminderRules.REFUSED_TITLE_TOO_LONG),
            LocalReminderRules.draft("字".repeat(LocalReminderRules.MAX_TITLE_LENGTH + 1), "", DUE, NOW),
        )
        assertEquals(
            LocalReminderDraft.Refused(LocalReminderRules.REFUSED_NOTE_TOO_LONG),
            LocalReminderRules.draft("买牛奶", "字".repeat(LocalReminderRules.MAX_NOTE_LENGTH + 1), DUE, NOW),
        )
        assertEquals(
            LocalReminderDraft.Refused(LocalReminderRules.REFUSED_INVALID_DUE),
            LocalReminderRules.draft("买牛奶", "", 0L, NOW),
        )
        val accepted = LocalReminderRules.draft("  买牛奶\n", " 两盒 ", DUE, NOW)
        assertTrue(accepted is LocalReminderDraft.Accepted)
        val clean = accepted as LocalReminderDraft.Accepted
        assertEquals("买牛奶", clean.title)
        assertEquals("两盒", clean.note)
        assertEquals(DUE, clean.dueAtMillis)
    }

    @Test
    fun aStoreThatCannotHoldAnotherReminderRefusesIt() {
        val directory = temporaryDirectory()
        try {
            val store = LocalReminderStore.isolated(directory)
            var refused = false
            for (index in 0 until LocalReminderStore.MAX_REMINDERS + 1) {
                val record = store.add("提醒 $index", "", DUE + index * 1_000L, NOW, "key-$index")
                if (record == null) {
                    refused = true
                    break
                }
            }
            assertTrue(refused)
            assertEquals(LocalReminderStore.MAX_REMINDERS, store.all().size)
            // An ended reminder makes room again.
            val oldest = store.all().first()
            assertEquals(LocalReminderCancel.Cancelled, store.cancel(oldest.reminder.id, NOW))
            assertNotNull(store.add("再一条", "", DUE + 10_000_000L, NOW, "key-extra"))
        } finally {
            directory.deleteRecursively()
        }
    }

    private val LocalReminderRecord.id: String get() = reminder.id

    private fun add(store: LocalReminderStore, title: String, dueAtMillis: Long): LocalReminderRecord =
        requireNotNull(store.add(title, "", dueAtMillis, NOW, "key-$title-$dueAtMillis"))

    private fun temporaryDirectory(): File = Files.createTempDirectory("local-reminder-store").toFile()

    private companion object {
        /** The moment of the tests. */
        const val NOW = 1_800_000_000_000L

        /** A moment that is ahead of [NOW]. */
        const val DUE = NOW + 3_600_000L

        /** The id of the process that claims a reminder. */
        const val PROCESS_A = "process-a"

        /** The id of a second process that claims a reminder. */
        const val PROCESS_B = "process-b"

        /** The id of a third process that claims a reminder. */
        const val PROCESS_C = "process-c"
    }
}
