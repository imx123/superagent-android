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
 * The term of an allow on the wire of the permission sync, checked without a device.
 *
 * The wire retimes the grant of one whole capability of one permission object and keeps the
 * reach that grant already has. The checks hold the capture to that: the term of a whole
 * capability becomes a `change_expiry`, and the term of one single resource stays on this
 * device, because it may never become the term of every resource of that capability.
 */
class PermissionSyncExpiryTest {

    private val account = PolicyAppScope.account("https://node.example.test", "node-a")
    private val capture = PermissionSyncCapture("node-a")

    private val end = "2026-02-01T00:00:00.000Z"

    @Test
    fun theTermOfAWholeCapabilityBecomesAChangeOfTheExpiry() {
        val result = captureOf(change(revision = 1, subject = null, expiresAt = end))

        assertEquals(1, result.records.size)
        val record = result.records.first().record
        assertEquals(PermissionOperation.CHANGE_EXPIRY, record.operation)
        assertEquals(PermissionScope.Canonical("worker-1"), record.scope)
        assertEquals("tool", record.capability)
        // The record names no resource: the control plane keeps the reach of the grant and
        // changes only its term.
        assertTrue(record.resourceScope.isEmpty())
        assertEquals(end, record.expiry)
        assertTrue(record.isSendable())
    }

    @Test
    fun aTermThatIsTakenAwayCarriesNoExpiryAtAll() {
        val result = captureOf(change(revision = 1, subject = null, expiresAt = null))

        val record = result.records.single().record
        assertEquals(PermissionOperation.CHANGE_EXPIRY, record.operation)
        // The absence of a term is the absence of the field, never a special date, so the
        // control plane reads the grant as a grant that never runs out.
        assertNull(record.expiry)
        assertTrue(record.isSendable())
        assertTrue(!PermissionSyncWire.encodeRecord(record).contains("\"expiry\":"))
    }

    @Test
    fun theTermOfOneExactResourceIsNeverCarried() {
        val result = captureOf(change(revision = 1, subject = "mcp__x__y", expiresAt = end))

        assertTrue(result.records.isEmpty())
        assertEquals("resource-expiry-is-device-local", result.skipped.single().reason)
    }

    @Test
    fun aChangeOfATermIsNeverReadAsAnythingElse() {
        // The same values under the origin of the trusted screen are a grant, and under the
        // origin of an exact revoke they are a subtraction. Only its own origin is a term.
        val asGrant = captureOf(
            change(
                revision = 1,
                subject = null,
                expiresAt = end,
                origin = PolicyChange.ORIGIN_TRUSTED_UI,
            ),
        )
        assertTrue(asGrant.records.isEmpty())
        assertEquals("no-explicit-subject", asGrant.skipped.single().reason)

        val asRevoke = captureOf(
            change(
                revision = 1,
                subject = "mcp__x__y",
                effect = PolicyEffect.DENY,
                expiresAt = end,
                origin = PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE,
            ),
        )
        assertTrue(asRevoke.records.isEmpty())
        // A subtraction of one resource may not smuggle a term along either.
        assertEquals("not-sendable", asRevoke.skipped.single().reason)
    }

    @Test
    fun aTermWithoutACausalBaseStaysOnThisDevice() {
        val local = PolicyChange.create(
            scope = account,
            request = PolicyChangeRequest(
                session = PolicySessionKey.canonical("worker-1"),
                capability = PolicyCapability.TOOL,
                subject = null,
                effect = PolicyEffect.ALLOW,
                note = "",
                origin = PolicyChange.ORIGIN_TRUSTED_EXPIRY,
                expiresAt = end,
            ),
            revision = 1,
            createdAt = "2026-01-01T00:00:00.000Z",
            origin = PolicyChange.ORIGIN_TRUSTED_EXPIRY,
        )

        val result = captureOf(local)

        assertTrue(result.records.isEmpty())
        assertEquals("no-causal-base", result.skipped.single().reason)
    }

    @Test
    fun theIdentityOfAChangeOfATermIsTheSameEveryTime() {
        val first = captureOf(change(revision = 1, subject = null, expiresAt = end)).records.single()
        val again = captureOf(change(revision = 1, subject = null, expiresAt = end)).records.single()

        assertEquals(first.record.changeId, again.record.changeId)
        // Two different terms of the same object are two different changes.
        val other = captureOf(change(revision = 1, subject = null, expiresAt = "2026-03-01T00:00:00.000Z"))
            .records.single()
        assertNotEquals(first.record.changeId, other.record.changeId)
    }

    @Test
    fun aChangeOfATermFollowsTheGrantOfTheSameCapability() {
        val result = captureOf(
            change(revision = 1, subject = "mcp__x__y", origin = PolicyChange.ORIGIN_TRUSTED_UI),
            change(revision = 2, subject = null, expiresAt = end),
        )

        assertEquals(2, result.records.size)
        val grant = result.records.first()
        val retime = result.records.last()
        assertEquals(PermissionOperation.EXPAND, grant.record.operation)
        assertEquals(PermissionOperation.CHANGE_EXPIRY, retime.record.operation)
        assertEquals(grant.record.changeId, retime.record.previousChangeId)
    }

    @Test
    fun aCaptureThatRunsTwiceNeverSendsAChangeOfATermTwice() {
        val first = captureOf(change(revision = 1, subject = null, expiresAt = end))
        val second = capture.capture(
            changes = listOf(change(revision = 1, subject = null, expiresAt = end)),
            cursor = 0,
            epoch = "install-one",
            pending = first.records,
            chains = mapOf("canonical:worker-1|tool" to first.records.single().record.changeId),
            nextSeq = 2,
        )

        assertTrue(second.records.isEmpty())
    }

    @Test
    fun theSignableRecordCarriesTheTermInItsCanonicalForm() {
        val record = captureOf(change(revision = 1, subject = null, expiresAt = end)).records.single().record

        val canonical = PermissionSyncWire.canonicalPermissionChange(record)

        // The term sits where the control plane writes it: after the resources and before the
        // evidence of the user.
        assertTrue(canonical.contains("[]\n\"$end\"\n\"ui_interaction_session\""))
    }

    // ---------------------------------------------------------------- helpers

    /** One change of the policy of the account of this device. */
    private fun change(
        revision: Long,
        capability: PolicyCapability = PolicyCapability.TOOL,
        subject: String? = "mcp__x__y",
        effect: PolicyEffect = PolicyEffect.ALLOW,
        origin: String = PolicyChange.ORIGIN_TRUSTED_EXPIRY,
        base: Long = 0L,
        expiresAt: String? = null,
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
            expiresAt = expiresAt,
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
