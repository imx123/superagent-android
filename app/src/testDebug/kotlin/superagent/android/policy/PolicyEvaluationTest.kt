package superagent.android.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rules of the policy, checked without a device.
 *
 * The rules decide what a session may do. They are pure, so they are checked here with plain
 * lists of changes: no store, no disk and no control plane.
 */
class PolicyEvaluationTest {

    private val scope = PolicyAppScope.local()
    private val accountScope = PolicyAppScope.account("https://node.example.ts.net", "node-a")
    private val canonical = PolicySessionKey.canonical("session-a")
    private val local = PolicySessionKey.local("session-a")

    @Test
    fun nothingIsGrantedByDefault() {
        val decision = decide(canonical, PolicyCapability.PHONE_USE, changes = emptyList())

        assertFalse(decision.allowed)
        assertEquals(PolicyReason.DENY_BY_DEFAULT, decision.reason)
        assertEquals(PolicySource.DEFAULT, decision.source)
    }

    @Test
    fun aLocalGrantAllowsTheLocalTaskOfItsOwnSession() {
        val decision = decide(
            local,
            PolicyCapability.LOCAL_TOOL,
            changes = listOf(change(local, PolicyCapability.LOCAL_TOOL, PolicyEffect.ALLOW, revision = 1)),
        )

        assertTrue(decision.allowed)
        assertEquals(PolicyReason.LOCAL_GRANT, decision.reason)
        assertEquals(PolicySource.LOCAL_CHANGE, decision.source)
    }

    @Test
    fun theLocalGrantOfOneSessionIsNeverReadForAnotherOne() {
        val other = PolicySessionKey.local("session-b")
        val changes = listOf(change(local, PolicyCapability.LOCAL_TOOL, PolicyEffect.ALLOW, revision = 1))

        assertTrue(decide(local, PolicyCapability.LOCAL_TOOL, changes).allowed)
        assertFalse(decide(other, PolicyCapability.LOCAL_TOOL, changes).allowed)
    }

    @Test
    fun aLocalTaskAndACanonicalSessionNeverShareAPolicy() {
        // The very same id in the two namespaces is two different sessions.
        val changes = listOf(change(local, PolicyCapability.LOCAL_TOOL, PolicyEffect.ALLOW, revision = 1))

        assertTrue(decide(local, PolicyCapability.LOCAL_TOOL, changes).allowed)
        assertFalse(decide(canonical, PolicyCapability.LOCAL_TOOL, changes).allowed)
    }

    @Test
    fun theRevokeOfTheUserBeatsThePolicyOfTheControlPlane() {
        val remote = CanonicalPolicyProvider { _, _, _ ->
            PolicyDecision.allowed(PolicyReason.CANONICAL_POLICY, PolicySource.CANONICAL_POLICY)
        }
        val changes = listOf(change(canonical, PolicyCapability.PHONE_USE, PolicyEffect.DENY, revision = 1))

        val decision = PolicyEvaluation.decide(
            session = canonical,
            capability = PolicyCapability.PHONE_USE,
            subject = null,
            changes = changes,
            canonical = remote,
            configuration = PolicyScopeConfiguration(),
        )

        assertFalse(decision.allowed)
        assertEquals(PolicyReason.LOCAL_REVOKE, decision.reason)
        assertEquals(PolicySource.LOCAL_CHANGE, decision.source)
    }

    @Test
    fun aLocalGrantNeverConfersTheAuthorityOfTheControlPlane() {
        val changes = listOf(change(canonical, PolicyCapability.PHONE_USE, PolicyEffect.ALLOW, revision = 1))

        val decision = decide(canonical, PolicyCapability.PHONE_USE, changes)

        assertFalse(decision.allowed)
        assertEquals(PolicyReason.LOCAL_GRANT_IS_NOT_CANONICAL, decision.reason)
    }

    @Test
    fun aLocalGrantConfersTheAuthorityOfTheControlPlaneOnlyWhenTheScopeSaysSo() {
        val changes = listOf(change(canonical, PolicyCapability.PHONE_USE, PolicyEffect.ALLOW, revision = 1))

        val decision = PolicyEvaluation.decide(
            session = canonical,
            capability = PolicyCapability.PHONE_USE,
            subject = null,
            changes = changes,
            canonical = CanonicalPolicyProvider.denyAll(),
            configuration = PolicyScopeConfiguration(localGrantConfersCanonicalAuthority = true),
        )

        assertTrue(decision.allowed)
        assertEquals(PolicyReason.LOCAL_GRANT_CONFERS_CANONICAL, decision.reason)
    }

    @Test
    fun thePolicyOfTheControlPlaneDecidesWhenTheUserDidNotRevoke() {
        val remote = CanonicalPolicyProvider { _, _, _ ->
            PolicyDecision.allowed(PolicyReason.CANONICAL_POLICY, PolicySource.CANONICAL_POLICY)
        }
        val decision = PolicyEvaluation.decide(
            session = canonical,
            capability = PolicyCapability.PHONE_USE,
            subject = null,
            changes = emptyList(),
            canonical = remote,
            configuration = PolicyScopeConfiguration(),
        )

        assertTrue(decision.allowed)
        assertEquals(PolicyReason.CANONICAL_POLICY, decision.reason)
    }

    @Test
    fun thePolicyOfTheControlPlaneNeverReachesALocalTask() {
        val remote = CanonicalPolicyProvider { _, _, _ ->
            PolicyDecision.allowed(PolicyReason.CANONICAL_POLICY, PolicySource.CANONICAL_POLICY)
        }
        val decision = PolicyEvaluation.decide(
            session = local,
            capability = PolicyCapability.LOCAL_TOOL,
            subject = null,
            changes = emptyList(),
            canonical = remote,
            configuration = PolicyScopeConfiguration(),
        )

        assertFalse(decision.allowed)
        assertEquals(PolicyReason.DENY_BY_DEFAULT, decision.reason)
    }

    @Test
    fun theBlanketOfTheSessionReachesEveryCapability() {
        val changes = listOf(change(canonical, PolicyCapability.SESSION, PolicyEffect.DENY, revision = 1))

        assertFalse(decide(canonical, PolicyCapability.PHONE_USE, changes).allowed)
        assertFalse(decide(canonical, PolicyCapability.LOCAL_TOOL, changes).allowed)
    }

    @Test
    fun theLastWordOfTheUserWins() {
        val changes = listOf(
            change(canonical, PolicyCapability.SESSION, PolicyEffect.DENY, revision = 1),
            change(canonical, PolicyCapability.PHONE_USE, PolicyEffect.ALLOW, revision = 2),
        )

        assertTrue(decide(canonical, PolicyCapability.PHONE_USE, changes, allowLocal = true).allowed)
    }

    @Test
    fun aSubjectIsOnlyAboutThatSubject() {
        val changes = listOf(
            change(canonical, PolicyCapability.PHONE_USE, PolicyEffect.ALLOW, subject = "com.example.one", revision = 1),
        )

        assertTrue(decide(canonical, PolicyCapability.PHONE_USE, changes, subject = "com.example.one", allowLocal = true).allowed)
        assertFalse(decide(canonical, PolicyCapability.PHONE_USE, changes, subject = "com.example.two", allowLocal = true).allowed)
    }

    @Test
    fun aChangeOfTheControlPlaneCarriesItsOwnAuthority() {
        val changes = listOf(
            change(
                canonical,
                PolicyCapability.PHONE_USE,
                PolicyEffect.ALLOW,
                revision = 1,
                authority = PolicyAuthority.CANONICAL,
            ),
        )

        val decision = decide(canonical, PolicyCapability.PHONE_USE, changes)

        assertTrue(decision.allowed)
        assertEquals(PolicyReason.CANONICAL_CHANGE, decision.reason)
    }

    @Test
    fun theAuthorityOfTheControlPlaneIsNotTheAuthorityOfALocalTask() {
        val changes = listOf(
            change(
                local,
                PolicyCapability.LOCAL_TOOL,
                PolicyEffect.ALLOW,
                revision = 1,
                authority = PolicyAuthority.CANONICAL,
            ),
        )

        val decision = decide(local, PolicyCapability.LOCAL_TOOL, changes)

        assertFalse(decision.allowed)
        assertEquals(PolicyReason.AUTHORITY_MISMATCH, decision.reason)
    }

    @Test
    fun aPolicyThatCannotBeReadIsNoPolicyAtAll() {
        val broken = CanonicalPolicyProvider { _, _, _ -> throw IllegalStateException("the control plane is gone") }

        val decision = PolicyEvaluation.decide(
            session = canonical,
            capability = PolicyCapability.PHONE_USE,
            subject = null,
            changes = emptyList(),
            canonical = broken,
            configuration = PolicyScopeConfiguration(),
        )

        assertFalse(decision.allowed)
        assertEquals(PolicyReason.DENY_BY_DEFAULT, decision.reason)
    }

    // ---------------------------------------------------------------- helpers

    /** The decision of the rules, with the policy of the control plane refusing everything. */
    private fun decide(
        session: PolicySessionKey,
        capability: PolicyCapability,
        changes: List<PolicyChange>,
        subject: String? = null,
        allowLocal: Boolean = false,
    ): PolicyDecision = PolicyEvaluation.decide(
        session = session,
        capability = capability,
        subject = subject,
        changes = changes,
        canonical = CanonicalPolicyProvider.denyAll(),
        configuration = PolicyScopeConfiguration(localGrantConfersCanonicalAuthority = allowLocal),
    )

    /** One change of the rules. */
    private fun change(
        session: PolicySessionKey,
        capability: PolicyCapability,
        effect: PolicyEffect,
        revision: Long,
        subject: String? = null,
        authority: PolicyAuthority = PolicyAuthority.LOCAL,
    ): PolicyChange = PolicyChange.create(
        scope = if (session.namespace == PolicySessionNamespace.CANONICAL) accountScope else scope,
        request = PolicyChangeRequest(
            session = session,
            capability = capability,
            subject = subject,
            effect = effect,
            authority = authority,
        ),
        revision = revision,
        createdAt = "2026-01-01T00:00:00.000Z",
    )
}
