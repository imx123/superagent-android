package superagent.android.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.policy.PolicyAppScope
import superagent.android.policy.PolicyCapability
import superagent.android.policy.PolicyChange
import superagent.android.policy.PolicyChangeRequest
import superagent.android.policy.PolicyEffect
import superagent.android.policy.PolicySessionKey

/**
 * The capture of the changes of the user, checked without a device.
 *
 * The checks hold the capture to the rules that matter: only the trusted screen of the
 * policy is a decision of the user, the base of a change is the version the change was made
 * on, the chain of an object follows the order of the changes of this device, and the log of
 * the past is never read as a new intention.
 */
class PermissionSyncCaptureTest {

    private val account = PolicyAppScope.account("https://node.example.test", "node-a")
    private val capture = PermissionSyncCapture("node-a")

    @Test
    fun aGrantOfTheTrustedScreenBecomesAnExpansion() {
        val result = captureOf(change(revision = 1))

        assertEquals(1, result.records.size)
        val record = result.records.first().record
        assertEquals(PermissionOperation.EXPAND, record.operation)
        assertEquals(PermissionScope.Canonical("worker-1"), record.scope)
        assertEquals("tool", record.capability)
        assertEquals(listOf("mcp__x__y"), record.resourceScope)
        assertEquals(PermissionEvidenceType.UI_INTERACTION_SESSION, record.userActionEvidence)
        assertEquals(PermissionClaimedStatus.APPLIED_LOCAL_PENDING_SYNC, record.syncStatus)
        assertEquals("install-one", record.installationEpoch)
        assertEquals("node-a", record.originDeviceId)
    }

    @Test
    fun theBaseOfAChangeIsTheVersionTheChangeWasMadeOn() {
        val result = captureOf(change(revision = 1, base = 5))

        assertEquals(5L, result.records.first().record.baseRevision)
    }

    @Test
    fun theChangeOfTheLogOfThePastIsNeverANewIntentionOfTheUser() {
        // A change of an earlier build carries the origin of the local operator.
        val result = captureOf(change(revision = 1, origin = PolicyChange.ORIGIN_LOCAL_OPERATOR))

        assertTrue(result.records.isEmpty())
        assertEquals(1, result.skipped.size)
        assertEquals("not-the-trusted-screen", result.skipped.first().reason)
    }

    @Test
    fun aLocalTaskIsNeverCaptured() {
        val local = PolicyChange.create(
            scope = PolicyAppScope.local(),
            request = PolicyChangeRequest(
                session = PolicySessionKey.local("session-1"),
                capability = PolicyCapability.LOCAL_TOOL,
                subject = "mcp__x__y",
                effect = PolicyEffect.ALLOW,
                note = "",
                origin = PolicyChange.ORIGIN_TRUSTED_UI,
            ),
            revision = 1,
            createdAt = "2026-01-01T00:00:00.000Z",
            origin = PolicyChange.ORIGIN_TRUSTED_UI,
        )

        val result = captureOf(local)

        assertTrue(result.records.isEmpty())
        assertEquals("not-a-canonical-session", result.skipped.first().reason)
    }

    @Test
    fun aGrantOfTheBlanketOfACapabilityIsNotCaptured() {
        // The wire names the reach of a capability as a list of resources and has no marker
        // for "every resource", so this change cannot be expressed on the wire.
        val result = captureOf(change(revision = 1, subject = null))

        assertTrue(result.records.isEmpty())
        assertEquals("no-explicit-subject", result.skipped.first().reason)
    }

    @Test
    fun aRevokeOfTheWholeSessionBecomesARevokeOfEveryCapabilityItHolds() {
        val changes = listOf(
            change(revision = 1, capability = PolicyCapability.TOOL, subject = "mcp__x__y"),
            change(revision = 2, capability = PolicyCapability.PHONE_USE, subject = "app-token"),
            change(
                revision = 3,
                capability = PolicyCapability.SESSION,
                subject = null,
                effect = PolicyEffect.DENY,
            ),
        )

        val result = captureOf(*changes.toTypedArray())

        // The two grants of the user and the revoke of the whole session: the revoke becomes
        // one revoke per capability the session holds.
        assertEquals(4, result.records.size)
        val revokes = result.records.filter { it.record.operation == PermissionOperation.REVOKE }
        assertEquals(2, revokes.size)
        assertEquals(
            setOf("tool", "phone-use"),
            revokes.map { it.record.capability }.toSet(),
        )
        assertTrue(revokes.all { it.record.resourceScope.isEmpty() })
        // The revoke of a capability follows the grant of that capability.
        assertEquals(
            result.records.first { it.record.capability == "tool" }.record.changeId,
            revokes.first { it.record.capability == "tool" }.record.previousChangeId,
        )
    }

    @Test
    fun aRevokeOfOneSubjectKeepsTheOtherOnes() {
        val changes = listOf(
            change(revision = 1, subject = "mcp__x__y"),
            change(revision = 2, subject = "mcp__x__z"),
            change(revision = 3, subject = "mcp__x__y", effect = PolicyEffect.DENY),
        )

        val result = captureOf(*changes.toTypedArray())

        val revoke = result.records.first { it.record.operation != PermissionOperation.EXPAND }
        assertEquals(PermissionOperation.NARROW, revoke.record.operation)
        assertEquals(listOf("mcp__x__z"), revoke.record.resourceScope)
    }

    @Test
    fun theSecondChangeOfTheSameObjectNamesTheFirstOne() {
        val changes = listOf(
            change(revision = 1, subject = "mcp__x__y"),
            change(revision = 2, subject = "mcp__x__z"),
        )

        val result = captureOf(*changes.toTypedArray())

        assertEquals(2, result.records.size)
        assertNull(result.records[0].record.previousChangeId)
        assertEquals(result.records[0].record.changeId, result.records[1].record.previousChangeId)
    }

    @Test
    fun theChangesOfAnotherObjectAreIndependent() {
        val changes = listOf(
            change(revision = 1, capability = PolicyCapability.TOOL, subject = "mcp__x__y"),
            change(revision = 2, capability = PolicyCapability.PHONE_USE, subject = "app-token"),
        )

        val result = captureOf(*changes.toTypedArray())

        assertEquals(2, result.records.size)
        assertNull(result.records[0].record.previousChangeId)
        assertNull(result.records[1].record.previousChangeId)
    }

    @Test
    fun theIdentityOfAChangeIsTheSameEveryTime() {
        val first = captureOf(change(revision = 1)).records.first()
        val again = captureOf(change(revision = 1)).records.first()

        assertEquals(first.record.changeId, again.record.changeId)
        assertTrue(first.record.changeId.startsWith(PermissionSyncCapture.IDENTITY_PREFIX))
    }

    @Test
    fun aCaptureThatRunsTwiceNeverSendsOneChangeTwice() {
        val first = captureOf(change(revision = 1))
        val second = capture.capture(
            changes = listOf(change(revision = 1)),
            cursor = 0,
            epoch = "install-one",
            pending = first.records,
            chains = mapOf("canonical:worker-1|tool" to first.records.first().record.changeId),
            nextSeq = 2,
        )

        assertTrue(second.records.isEmpty())
    }

    @Test
    fun theCursorMovesPastTheChangesThatWereRead() {
        val changes = listOf(
            change(revision = 1, origin = PolicyChange.ORIGIN_LOCAL_OPERATOR),
            change(revision = 2),
        )

        val result = captureOf(*changes.toTypedArray())

        assertEquals(2L, result.cursor)
        assertEquals(1, result.records.size)
    }

    @Test
    fun theChangesOfTheLogThatWereReadBeforeAreNeverReadAgain() {
        val result = capture.capture(
            changes = listOf(change(revision = 1), change(revision = 2)),
            cursor = 1,
            epoch = "install-one",
            pending = emptyList(),
            chains = emptyMap(),
            nextSeq = 1,
        )

        assertEquals(1, result.records.size)
        assertEquals(1L, result.records.first().record.deviceSeq)
    }

    @Test
    fun twoChangesOfTheSameObjectNeverShareTheirNumber() {
        val result = captureOf(change(revision = 1), change(revision = 2))

        assertEquals(1L, result.records[0].record.deviceSeq)
        assertEquals(2L, result.records[1].record.deviceSeq)
        assertNotEquals(result.records[0].record.changeId, result.records[1].record.changeId)
    }

    @Test
    fun anExactRevokeOfTheUserBecomesTheSubtractionOfThatOneResource() {
        val result = captureOf(change(
            revision = 1,
            subject = "mcp__x__y",
            effect = PolicyEffect.DENY,
            origin = PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE,
        ))

        assertEquals(1, result.records.size)
        val record = result.records.first().record
        assertEquals(PermissionOperation.REVOKE_RESOURCE, record.operation)
        // The record names the resource that goes away and never the resources that stay.
        assertEquals(listOf("mcp__x__y"), record.resourceScope)
        assertEquals("tool", record.capability)
        assertEquals(PermissionScope.Canonical("worker-1"), record.scope)
        assertNull(record.expiry)
        assertNull(record.resolves)
        assertTrue(record.isSendable())
    }

    @Test
    fun anExactRevokeOfTheWholeCapabilityOrOfTheWholeSessionIsNotCarried() {
        val blanket = captureOf(change(
            revision = 1,
            subject = null,
            effect = PolicyEffect.DENY,
            origin = PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE,
        ))
        assertTrue(blanket.records.isEmpty())
        assertEquals("no-explicit-subject", blanket.skipped.first().reason)

        val session = captureOf(change(
            revision = 1,
            capability = PolicyCapability.SESSION,
            subject = null,
            effect = PolicyEffect.DENY,
            origin = PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE,
        ))
        assertTrue(session.records.isEmpty())
        assertEquals("not-a-synced-capability", session.skipped.first().reason)
    }

    @Test
    fun anExactRevokeWithoutACausalBaseStaysOnThisDevice() {
        val local = PolicyChange.create(
            scope = account,
            request = PolicyChangeRequest(
                session = PolicySessionKey.canonical("worker-1"),
                capability = PolicyCapability.TOOL,
                subject = "mcp__x__y",
                effect = PolicyEffect.DENY,
                note = "",
                origin = PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE,
            ),
            revision = 1,
            createdAt = "2026-01-01T00:00:00.000Z",
            origin = PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE,
        )

        val result = captureOf(local)

        assertTrue(result.records.isEmpty())
        assertEquals("no-causal-base", result.skipped.first().reason)
    }

    @Test
    fun anExactRevokeOfTheSameLocalChangeAlwaysDerivesTheSameIdentity() {
        val first = captureOf(change(
            revision = 1,
            subject = "mcp__x__y",
            effect = PolicyEffect.DENY,
            origin = PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE,
        )).records.first()
        val again = captureOf(change(
            revision = 1,
            subject = "mcp__x__y",
            effect = PolicyEffect.DENY,
            origin = PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE,
        )).records.first()

        assertEquals(first.record.changeId, again.record.changeId)
    }

    @Test
    fun anExactRevokeAndARetainListOfTheSameResourceAreTwoDifferentChanges() {
        val exact = captureOf(change(
            revision = 2,
            subject = "mcp__x__y",
            effect = PolicyEffect.DENY,
            origin = PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE,
        )).records.first()

        val retained = captureOf(
            change(revision = 1, subject = "mcp__x__y"),
            change(revision = 2, subject = "mcp__x__z"),
            change(revision = 3, subject = "mcp__x__y", effect = PolicyEffect.DENY),
        ).records.last()

        assertEquals(PermissionOperation.REVOKE_RESOURCE, exact.record.operation)
        assertEquals(PermissionOperation.NARROW, retained.record.operation)
        assertNotEquals(exact.record.changeId, retained.record.changeId)
    }

    // ---------------------------------------------------------------- helpers

    /** One change of the policy of the account of this device. */
    private fun change(
        revision: Long,
        capability: PolicyCapability = PolicyCapability.TOOL,
        subject: String? = "mcp__x__y",
        effect: PolicyEffect = PolicyEffect.ALLOW,
        origin: String = PolicyChange.ORIGIN_TRUSTED_UI,
        base: Long = 0L,
    ): PolicyChange = PolicyChange.create(
        scope = account,
        request = PolicyChangeRequest(
            session = PolicySessionKey.canonical("worker-1"),
            capability = capability,
            subject = subject,
            effect = effect,
            note = "",
            origin = origin,
            syncBaseRevision = base,
        ),
        revision = revision,
        createdAt = "2026-01-01T00:00:00.000Z",
        origin = origin,
    )

    /** Runs one capture over the given changes. */
    private fun captureOf(vararg changes: PolicyChange): PermissionSyncCapture.Result =
        capture.capture(
            changes = changes.toList(),
            cursor = 0,
            epoch = "install-one",
            pending = emptyList(),
            chains = emptyMap(),
            nextSeq = 1,
        )
}
