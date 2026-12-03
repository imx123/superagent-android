package superagent.android.local

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The durable behaviour of the local triggers.
 *
 * The ledger is the authority of an occurrence: it decides whether the occurrence may run, it
 * keeps the claim of an occurrence across a new process and it refuses a rule that was revoked
 * or that changed after the occurrence was scheduled.
 */
class LocalTriggerLedgerTest {

    @Test
    fun aClaimedOccurrenceIsNeverClaimedAndNeverRunAgain() {
        val directory = temporaryDirectory()
        try {
            val ledger = LocalTriggerLedger.isolated(directory)
            val rule = ledger.defineRule("morning", "Run the approved morning task", false, LocalTriggerModel.CONFIGURED)
            val occurrence = ledger.scheduleOccurrence(rule.id)
            assertNotNull(occurrence)
            val scheduled = requireNotNull(occurrence)

            assertTrue(ledger.admit(scheduled.id, scheduled.ruleRevision) is LocalTriggerAdmission.Admitted)

            assertNotNull(ledger.claim(scheduled.id, scheduled.ruleRevision, PROCESS_A))
            // A second claim of the same occurrence is refused, whoever asks for it.
            assertNull(ledger.claim(scheduled.id, scheduled.ruleRevision, PROCESS_B))
            assertEquals(LocalTriggerAdmission.AlreadyClaimed, ledger.admit(scheduled.id, scheduled.ruleRevision))

            assertTrue(ledger.finish(scheduled.id, LocalTriggerState.COMPLETED, "turn=completed"))
            assertEquals(LocalTriggerState.COMPLETED, ledger.stateOf(scheduled.id))
            // An occurrence that ended is never claimed again.
            assertNull(ledger.claim(scheduled.id, scheduled.ruleRevision, PROCESS_C))
            assertEquals(LocalTriggerAdmission.AlreadyFinished, ledger.admit(scheduled.id, scheduled.ruleRevision))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun theClaimOfAProcessThatIsGoneIsAbandonedAndNeverRunsAgain() {
        val directory = temporaryDirectory()
        try {
            val ledger = LocalTriggerLedger.isolated(directory)
            val rule = ledger.defineRule("morning", "Run the approved morning task", false, LocalTriggerModel.CONFIGURED)
            val scheduled = requireNotNull(ledger.scheduleOccurrence(rule.id))
            assertNotNull(ledger.claim(scheduled.id, scheduled.ruleRevision, PROCESS_A))

            // A new process reads the log of the ledger again and finds the claim of the
            // process that is gone.
            val restarted = LocalTriggerLedger.isolated(directory)
            assertEquals(1, restarted.abandonForeignClaims(PROCESS_B))
            assertEquals(LocalTriggerState.ABANDONED, restarted.stateOf(scheduled.id))
            // The ambiguous death of the process never runs the occurrence again.
            assertNull(restarted.claim(scheduled.id, scheduled.ruleRevision, PROCESS_B))
            assertEquals(LocalTriggerAdmission.AlreadyFinished, restarted.admit(scheduled.id, scheduled.ruleRevision))
            val outcomes = restarted.outcomes()
            assertEquals(1, outcomes.size)
            assertEquals(LocalTriggerState.ABANDONED, outcomes.first().state)
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aStaleRevisionAndARevokedRuleNeverRunTheirOccurrence() {
        val directory = temporaryDirectory()
        try {
            val ledger = LocalTriggerLedger.isolated(directory)
            val rule = ledger.defineRule("morning", "Run the approved morning task", false, LocalTriggerModel.CONFIGURED)
            val scheduled = requireNotNull(ledger.scheduleOccurrence(rule.id))

            // The rule of the device changed, so the occurrence of the older revision is stale.
            val changed = ledger.defineRule("morning", "Run the other approved task", false, LocalTriggerModel.CONFIGURED)
            assertEquals(rule.revision + 1L, changed.revision)
            assertEquals(
                LocalTriggerAdmission.SupersededRule,
                ledger.admit(scheduled.id, scheduled.ruleRevision),
            )
            assertNull(ledger.claim(scheduled.id, scheduled.ruleRevision, PROCESS_A))
            // A job of a revision that does not match the occurrence never runs it.
            assertEquals(
                LocalTriggerAdmission.StaleRevision,
                ledger.admit(scheduled.id, scheduled.ruleRevision + 5L),
            )

            // An occurrence of the current revision is refused when the rule was revoked.
            val fresh = requireNotNull(ledger.scheduleOccurrence("morning"))
            assertTrue(ledger.revokeRule("morning"))
            assertEquals(LocalTriggerAdmission.RevokedRule, ledger.admit(fresh.id, fresh.ruleRevision))
            assertNull(ledger.claim(fresh.id, fresh.ruleRevision, PROCESS_A))
            // The revocation is idempotent and a revoked rule schedules no occurrence.
            assertTrue(ledger.revokeRule("morning"))
            assertNull(ledger.scheduleOccurrence("morning"))
            // The revocation of a rule that does not exist is refused.
            assertFalse(ledger.revokeRule("evening"))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun compactionRetainsTheClaimAtTheBoundary() {
        val directory = temporaryDirectory()
        try {
            val ledger = LocalTriggerLedger.isolated(directory)
            val rule = ledger.defineRule("morning", "Run the approved task", false, LocalTriggerModel.CONFIGURED)
            repeat(170) {
                val occurrence = requireNotNull(ledger.scheduleOccurrence(rule.id))
                assertNotNull(ledger.claim(occurrence.id, occurrence.ruleRevision, PROCESS_A))
                assertTrue(ledger.finish(occurrence.id, LocalTriggerState.COMPLETED, "completed"))
            }
            val occurrence = requireNotNull(ledger.scheduleOccurrence(rule.id))
            assertNotNull(ledger.claim(occurrence.id, occurrence.ruleRevision, PROCESS_A))
            val reopened = LocalTriggerLedger.isolated(directory)
            assertEquals(LocalTriggerState.CLAIMED, reopened.stateOf(occurrence.id))
            assertNull(reopened.claim(occurrence.id, occurrence.ruleRevision, PROCESS_B))
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun aConflictingRetryDoesNotReplaceTheApprovedRule() {
        val directory = temporaryDirectory()
        try {
            val ledger = LocalTriggerLedger.isolated(directory)
            val rule = LocalTriggerRule("morning", "Run the approved task")
            val occurrence = requireNotNull(ledger.scheduleRule(rule, LocalTriggerModel.CONFIGURED, "same-key"))
            assertEquals(occurrence, ledger.scheduleRule(rule, LocalTriggerModel.CONFIGURED, "same-key"))
            assertNull(ledger.scheduleRule(rule.copy(prompt = "Different task"), LocalTriggerModel.CONFIGURED, "same-key"))
            assertEquals(rule, ledger.claim(occurrence.id, occurrence.ruleRevision, PROCESS_A)?.rule)
        } finally {
            directory.deleteRecursively()
        }
    }

    /** A directory of the disk that holds the log of a ledger. */
    private fun temporaryDirectory(): File = Files.createTempDirectory("local-trigger-ledger").toFile()

    private companion object {
        /** The id of the process that claims an occurrence. */
        const val PROCESS_A = "process-a"

        /** The id of a second process that claims an occurrence. */
        const val PROCESS_B = "process-b"

        /** The id of a third process that claims an occurrence. */
        const val PROCESS_C = "process-c"
    }
}
