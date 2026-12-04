package superagent.android.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The rules of the private screen of the policy, checked without a device.
 *
 * The checks drive the same object the screen drives, on a real store that lives in the memory
 * of the check. They look at what a confirmation of the user may and may not write: one exact
 * entry of one exact session, and nothing else.
 */
class PolicyManagementModelTest {

    private val accountScope = PolicyAppScope.account("https://node.example.ts.net", "node-a")
    private val otherAccountScope = PolicyAppScope.account("https://node.example.ts.net", "node-b")

    private val sessionA = PolicySessionKey.canonical("worker-1")
    private val sessionB = PolicySessionKey.canonical("worker-2")

    private val tokenOne = "com.example.one|101|sig|com.example.one/.Main"
    private val tokenTwo = "com.example.two|102|sig|com.example.two/.Main"

    /** A store of an account whose control plane allows everything it is asked about. */
    private fun store(scope: PolicyAppScope = accountScope): PolicyStore = PolicyStore.inMemory(
        scope = scope,
        canonical = CanonicalPolicyProvider { _, _, _ ->
            PolicyDecision.allowed(PolicyReason.CANONICAL_POLICY, PolicySource.CANONICAL_POLICY)
        },
    )

    private fun grantOf(store: PolicyStore, session: PolicySessionKey, subject: String): PolicyLocalGrant =
        PolicyManagementModel.localGrants(store.effectivePolicy(session))
            .first { it.capability == PolicyCapability.PHONE_USE && it.subject == subject }

    @Test
    fun onlyAnAllowOfThisDeviceIsSomethingTheScreenMayTakeBack() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, tokenOne)

        val grants = PolicyManagementModel.localGrants(store.effectivePolicy(sessionA))

        // The control plane allows every capability, and the screen offers none of that.
        assertEquals(1, grants.size)
        assertEquals(PolicyCapability.PHONE_USE, grants.first().capability)
        assertEquals(tokenOne, grants.first().subject)
        for (entry in store.effectivePolicy(sessionA).entries) {
            if (entry.capability == PolicyCapability.PHONE_USE && entry.subject == tokenOne) continue
            assertFalse(PolicyManagementModel.isLocalGrant(entry))
        }
    }

    @Test
    fun aCapabilityWideGrantIsListedOnceEvenWhenItOverridesAnExactDeny() {
        val store = store()
        store.policyOperator().revokeByUser(sessionA, PolicyCapability.PHONE_USE, tokenOne)
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE)

        val grants = PolicyManagementModel.localGrants(store.effectivePolicy(sessionA))

        assertEquals(1, grants.size)
        assertEquals(null, grants.single().subject)
    }

    @Test
    fun registeredSessionsAreScopedToTheDeploymentAndNode() {
        PolicySessionDirectory.register(accountScope, sessionA, "Account A")
        PolicySessionDirectory.register(otherAccountScope, sessionB, "Account B")

        assertEquals(listOf(sessionA), PolicySessionDirectory.sessions(accountScope).map { it.session })
        assertEquals(listOf(sessionB), PolicySessionDirectory.sessions(otherAccountScope).map { it.session })
        assertTrue(PolicySessionDirectory.sessions(PolicyAppScope.local()).isEmpty())
    }

    @Test
    fun anAllowThatIsNotInForceIsStillAnAllowOfThisDevice() {
        // The default scope: a grant of this device does not stand in for the control plane.
        val store = PolicyStore.inMemory(scope = accountScope)
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, tokenOne)

        val entry = store.effectivePolicy(sessionA).entries
            .first { it.capability == PolicyCapability.PHONE_USE && it.subject == tokenOne }

        assertFalse(entry.decision.allowed)
        assertTrue(PolicyManagementModel.isLocalGrant(entry))
    }

    @Test
    fun aRevokeOfOneEntryReachesThatEntryAndNothingElse() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, tokenOne)
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, tokenTwo)
        store.policyOperator().allowByUser(sessionB, PolicyCapability.PHONE_USE, tokenOne)
        val grant = grantOf(store, sessionA, tokenOne)

        val outcome = PolicyManagementMutations.revokeGrant(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            grant = grant,
        )

        assertTrue(outcome is PolicyMutationOutcome.Recorded)
        assertFalse(store.decide(sessionA, PolicyCapability.PHONE_USE, tokenOne).allowed)
        assertEquals(PolicyReason.LOCAL_REVOKE, store.decide(sessionA, PolicyCapability.PHONE_USE, tokenOne).reason)
        // The other resource of the same session, the same resource of another session and
        // everything the control plane allows are untouched.
        assertTrue(store.decide(sessionA, PolicyCapability.PHONE_USE, tokenTwo).allowed)
        assertTrue(store.decide(sessionB, PolicyCapability.PHONE_USE, tokenOne).allowed)
        assertTrue(store.decide(sessionA, PolicyCapability.TOOL, "mcp__x__y").allowed)
    }

    @Test
    fun aRevokeOfOneExactResourceCarriesItsOwnOriginAndTheCausalBase() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, tokenOne)
        val grant = grantOf(store, sessionA, tokenOne)

        val outcome = PolicyManagementMutations.revokeGrant(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            grant = grant,
            syncBaseRevision = { 12L },
        ) as PolicyMutationOutcome.Recorded

        // The change names the one resource that goes away, under the origin that means exactly
        // that, so the sync never has to export a retain-list the control plane may not know.
        assertEquals(PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE, outcome.change.origin)
        assertEquals(PolicyAuthority.LOCAL, outcome.change.authority)
        assertEquals(PolicyEffect.DENY, outcome.change.effect)
        assertEquals(PolicyCapability.PHONE_USE, outcome.change.capability)
        assertEquals(tokenOne, outcome.change.subject)
        assertEquals(12L, outcome.change.syncBaseRevision)
    }

    @Test
    fun aRevokeOfOneExactResourceWithoutABaseIsStillWrittenAndStaysLocal() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, tokenOne)
        val grant = grantOf(store, sessionA, tokenOne)

        val outcome = PolicyManagementMutations.revokeGrant(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            grant = grant,
            syncBaseRevision = { null },
        ) as PolicyMutationOutcome.Recorded

        assertEquals(PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE, outcome.change.origin)
        assertEquals(null, outcome.change.syncBaseRevision)
        // The device refuses the resource from the next call on, even while it is offline.
        assertFalse(store.decide(sessionA, PolicyCapability.PHONE_USE, tokenOne).allowed)
    }

    @Test
    fun aRevokeOfAWholeCapabilityKeepsTheBehaviourItAlwaysHad() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE)
        val grant = PolicyManagementModel.localGrants(store.effectivePolicy(sessionA)).single()
        assertEquals(null, grant.subject)

        val outcome = PolicyManagementMutations.revokeGrant(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            grant = grant,
            syncBaseRevision = { 12L },
        ) as PolicyMutationOutcome.Recorded

        // A revoke of the whole capability is not a subtraction of one resource, so it is not
        // exported at all: it keeps the origin and the absent base it always had.
        assertEquals(PolicyChange.ORIGIN_TRUSTED_UI, outcome.change.origin)
        assertEquals(null, outcome.change.syncBaseRevision)
    }

    @Test
    fun aConfirmationOfAnotherAccountWritesNothing() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, tokenOne)
        val grant = grantOf(store, sessionA, tokenOne)
        val before = store.readChanges().size

        val outcome = PolicyManagementMutations.revokeGrant(
            confirmed = accountScope,
            currentScope = { otherAccountScope },
            storeOf = { store },
            grant = grant,
        )

        assertEquals(PolicyMutationOutcome.Refused(PolicyManagementMutations.SCOPE_CHANGED), outcome)
        assertEquals(before, store.readChanges().size)
        assertTrue(store.decide(sessionA, PolicyCapability.PHONE_USE, tokenOne).allowed)
    }

    @Test
    fun aConfirmationOfAnAccountThatIsNoLongerPairedWritesNothing() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, tokenOne)
        val grant = grantOf(store, sessionA, tokenOne)
        val before = store.readChanges().size

        val outcome = PolicyManagementMutations.revokeGrant(
            confirmed = accountScope,
            currentScope = { null },
            storeOf = { store },
            grant = grant,
        )

        assertEquals(PolicyMutationOutcome.Refused(PolicyManagementMutations.SCOPE_CHANGED), outcome)
        assertEquals(before, store.readChanges().size)
    }

    @Test
    fun aConfirmationOfAnEntryThatIsNoLongerTheOneTheUserSawWritesNothing() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, tokenOne)
        val grant = grantOf(store, sessionA, tokenOne)
        // The same entry is allowed again, so the change the user saw is not the last word.
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, tokenOne)
        val before = store.readChanges().size

        val outcome = PolicyManagementMutations.revokeGrant(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            grant = grant,
        )

        assertEquals(PolicyMutationOutcome.Refused(PolicyManagementMutations.TARGET_CHANGED), outcome)
        assertEquals(before, store.readChanges().size)
    }

    @Test
    fun aConfirmationOfAnEntryThatWasAlreadyTakenBackWritesNothing() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, tokenOne)
        val grant = grantOf(store, sessionA, tokenOne)
        store.policyOperator().revokeByUser(sessionA, PolicyCapability.PHONE_USE, tokenOne)
        val before = store.readChanges().size

        val outcome = PolicyManagementMutations.revokeGrant(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            grant = grant,
        )

        assertEquals(PolicyMutationOutcome.Refused(PolicyManagementMutations.TARGET_CHANGED), outcome)
        assertEquals(before, store.readChanges().size)
    }

    @Test
    fun theRevokeOfAWholeSessionNeedsTheScopeTheUserConfirmed() {
        val store = store()
        val before = store.readChanges().size

        val refused = PolicyManagementMutations.revokeSession(
            confirmed = accountScope,
            currentScope = { otherAccountScope },
            storeOf = { store },
            syncBaseRevision = { null },
            session = sessionA,
        )
        assertEquals(PolicyMutationOutcome.Refused(PolicyManagementMutations.SCOPE_CHANGED), refused)
        assertEquals(before, store.readChanges().size)

        val recorded = PolicyManagementMutations.revokeSession(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            syncBaseRevision = { null },
            session = sessionA,
        )

        assertTrue(recorded is PolicyMutationOutcome.Recorded)
        assertEquals(before + 1, store.readChanges().size)
        assertFalse(store.decide(sessionA, PolicyCapability.TOOL, "mcp__x__y").allowed)
        assertTrue(store.decide(sessionB, PolicyCapability.TOOL, "mcp__x__y").allowed)
    }

    @Test
    fun anAllowNamesTheTokenThatIsResolvedWhenTheUserConfirms() {
        val store = store()

        val changed = PolicyManagementMutations.allowTarget(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            syncBaseRevision = { null },
            session = sessionA,
            confirmedToken = tokenOne,
            resolveToken = { tokenTwo },
        )
        val unresolved = PolicyManagementMutations.allowTarget(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            syncBaseRevision = { null },
            session = sessionA,
            confirmedToken = tokenOne,
            resolveToken = { null },
        )
        val recorded = PolicyManagementMutations.allowTarget(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            syncBaseRevision = { null },
            session = sessionA,
            confirmedToken = tokenOne,
            resolveToken = { tokenOne },
        )

        assertEquals(PolicyMutationOutcome.Refused(PolicyManagementMutations.TARGET_CHANGED), changed)
        assertEquals(PolicyMutationOutcome.Refused(PolicyManagementMutations.TARGET_CHANGED), unresolved)
        assertTrue(recorded is PolicyMutationOutcome.Recorded)
        val change = (recorded as PolicyMutationOutcome.Recorded).change
        assertEquals(tokenOne, change.subject)
        assertEquals(PolicyCapability.PHONE_USE, change.capability)
        assertEquals(PolicyChange.ORIGIN_TRUSTED_UI, change.origin)
        assertEquals(1, store.readChanges().size)
    }

    @Test
    fun anAllowNeverReachesALocalTask() {
        val store = store()

        val outcome = PolicyManagementMutations.allowTarget(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            syncBaseRevision = { null },
            session = PolicySessionKey.local("task-a"),
            confirmedToken = tokenOne,
            resolveToken = { tokenOne },
        )

        assertEquals(PolicyMutationOutcome.Refused(PolicyManagementMutations.NOT_A_CANONICAL_SESSION), outcome)
        assertTrue(store.readChanges().isEmpty())
    }

    @Test
    fun theConfirmationShowsTheExactSessionCapabilityAndResource() {
        val grant = PolicyLocalGrant(
            session = sessionA,
            capability = PolicyCapability.PHONE_USE,
            subject = tokenOne,
            revision = 3L,
            changeId = "chg-" + "0".repeat(32),
        )

        val text = PolicyManagementModel.revokeGrantText(grant, canQueue = true)

        assertTrue(text.contains(sessionA.storageKey))
        assertTrue(text.contains(PolicyCapability.PHONE_USE.wire))
        assertTrue(text.contains(tokenOne))
    }
}
