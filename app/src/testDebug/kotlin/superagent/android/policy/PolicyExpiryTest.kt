package superagent.android.policy

import java.io.File
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The term of an allow of this device, checked without a device and without waiting.
 *
 * The checks hold the store to the three things the term has to do: an allow that ran out is
 * refused from the next call on, an old record without a term stays the record it always was,
 * and a confirmation of the user may only retime the very grant the user saw.
 */
class PolicyExpiryTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    private val accountScope = PolicyAppScope.account("https://node.example.ts.net", "node-a")
    private val sessionA = PolicySessionKey.canonical("worker-1")
    private val sessionB = PolicySessionKey.canonical("worker-2")
    private val token = "com.example.one|101|sig|com.example.one/.Main"
    private val otherToken = "com.example.two|102|sig|com.example.two/.Main"

    private val start = "2026-01-01T00:00:00.000Z"
    private val end = "2026-01-02T00:00:00.000Z"

    /** The clock every store of a check reads; it moves only when a check moves it. */
    private var now: Long = millis(start)

    private fun millis(text: String): Long = PolicyExpiry.millisOf(text)!!

    private fun clock(): PolicyClock = PolicyClock { now }

    /** A store of an account whose control plane allows everything it is asked about. */
    private fun store(
        scope: PolicyAppScope = accountScope,
        log: PolicyChangeLog = MemoryPolicyChangeLog(),
    ): PolicyStore = PolicyStore(
        scope = scope,
        log = log,
        canonical = CanonicalPolicyProvider { _, _, _ ->
            PolicyDecision.allowed(PolicyReason.CANONICAL_POLICY, PolicySource.CANONICAL_POLICY)
        },
        configuration = PolicyScopeConfiguration(localGrantConfersCanonicalAuthority = true),
        clock = clock(),
    )

    // ------------------------------------------------------------- enforcement

    @Test
    fun anAllowWithoutATermIsInForceForever() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, token)

        now = millis("2030-01-01T00:00:00.000Z")

        assertTrue(store.decide(sessionA, PolicyCapability.PHONE_USE, token).allowed)
        assertNull(store.readChanges().single().expiresAt)
    }

    @Test
    fun anAllowIsInForceUntilItsTermAndNotAtIt() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, token)
        store.policyOperator().setExpiryByUser(sessionA, PolicyCapability.PHONE_USE, token, end)

        now = millis(end) - 1L
        assertTrue(store.decide(sessionA, PolicyCapability.PHONE_USE, token).allowed)

        now = millis(end)
        val decision = store.decide(sessionA, PolicyCapability.PHONE_USE, token)
        assertFalse(decision.allowed)
        assertEquals(PolicyReason.EXPIRED, decision.reason)
        assertEquals(PolicySource.LOCAL_CHANGE, decision.source)
    }

    @Test
    fun anExpiredAllowNeverFallsBackToThePolicyOfTheControlPlane() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, token)
        store.policyOperator().setExpiryByUser(sessionA, PolicyCapability.PHONE_USE, token, end)
        now = millis(end) + 1L

        // The control plane of this store allows everything, and the scope lets a grant of this
        // device stand in for it. Neither of them carries a call past the term.
        val decision = store.decide(sessionA, PolicyCapability.PHONE_USE, token)
        assertFalse(decision.allowed)
        assertEquals(PolicyReason.EXPIRED, decision.reason)
    }

    @Test
    fun anExpiredAllowNeverFallsBackToAnOlderAllow() {
        val store = store()
        // The first allow has no term at all; the second one, which is the last word, has one.
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, token)
        store.policyOperator().setExpiryByUser(sessionA, PolicyCapability.PHONE_USE, token, end)
        now = millis(end) + 1L

        val decision = store.decide(sessionA, PolicyCapability.PHONE_USE, token)
        assertFalse(decision.allowed)
        assertEquals(PolicyReason.EXPIRED, decision.reason)
    }

    @Test
    fun theTermOfOneSessionNeverReachesAnotherOne() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, token)
        store.policyOperator().allowByUser(sessionB, PolicyCapability.PHONE_USE, token)
        store.policyOperator().setExpiryByUser(sessionA, PolicyCapability.PHONE_USE, token, end)
        now = millis(end) + 1L

        assertFalse(store.decide(sessionA, PolicyCapability.PHONE_USE, token).allowed)
        assertTrue(store.decide(sessionB, PolicyCapability.PHONE_USE, token).allowed)
    }

    @Test
    fun theTermOfOneResourceNeverReachesAnotherResourceOfTheSameCapability() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, token)
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, otherToken)
        store.policyOperator().setExpiryByUser(sessionA, PolicyCapability.PHONE_USE, token, end)
        now = millis(end) + 1L

        assertFalse(store.decide(sessionA, PolicyCapability.PHONE_USE, token).allowed)
        assertTrue(store.decide(sessionA, PolicyCapability.PHONE_USE, otherToken).allowed)
    }

    @Test
    fun theHardLimitHoldsAfterTheTermIsOverAndAcrossARestart() {
        val target = file()
        val first = store(log = FilePolicyChangeLog(target))
        first.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, token)
        first.policyOperator().setExpiryByUser(sessionA, PolicyCapability.PHONE_USE, token, end)

        // The store is opened again from the log, long after the term, so the limit comes from
        // the record and not from the memory of the process that wrote it.
        now = millis("2031-01-01T00:00:00.000Z")
        val reopened = store(log = FilePolicyChangeLog(target))

        assertEquals(PolicyReason.EXPIRED, reopened.decide(sessionA, PolicyCapability.PHONE_USE, token).reason)
        assertEquals(
            PolicyReason.EXPIRED,
            reopened.effectivePolicy(sessionA).decision(PolicyCapability.PHONE_USE, token).reason,
        )
    }

    @Test
    fun aTermThatIsTakenAwayMakesTheAllowPermanentAgain() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, token)
        store.policyOperator().setExpiryByUser(sessionA, PolicyCapability.PHONE_USE, token, end)
        now = millis(end) + 1L
        assertFalse(store.decide(sessionA, PolicyCapability.PHONE_USE, token).allowed)

        val recorded = store.policyOperator()
            .setExpiryByUser(sessionA, PolicyCapability.PHONE_USE, token, null) as PolicyWriteResult.Recorded

        // The absence of a term is the absence of the field, never a special date.
        assertNull(recorded.change.expiresAt)
        assertFalse(recorded.change.toJsonLine().contains("expiresAt"))
        assertTrue(store.decide(sessionA, PolicyCapability.PHONE_USE, token).allowed)
    }

    // ----------------------------------------------------------------- writes

    @Test
    fun aDenyNeverCarriesATerm() {
        val store = store()

        val result = store.operatorWriter().record(
            PolicyChangeRequest(
                session = sessionA,
                capability = PolicyCapability.PHONE_USE,
                subject = token,
                effect = PolicyEffect.DENY,
                expiresAt = end,
            ),
        )

        assertEquals(PolicyWriteRefusal.EXPIRY_ON_DENY_REFUSED, (result as PolicyWriteResult.Refused).reason)
        assertTrue(store.readChanges().isEmpty())
    }

    @Test
    fun aValueThatIsNotAnInstantIsNeverATerm() {
        val store = store()

        val madeUp = listOf("", "2030-01-01", "2030-01-01T00:00:00", "2030-02-30T00:00:00.000Z", "forever")
        for (value in madeUp) {
            val result = store.operatorWriter().record(
                PolicyChangeRequest(
                    session = sessionA,
                    capability = PolicyCapability.PHONE_USE,
                    subject = token,
                    effect = PolicyEffect.ALLOW,
                    expiresAt = value,
                ),
            )
            assertEquals(PolicyWriteRefusal.EXPIRY_REFUSED, (result as PolicyWriteResult.Refused).reason)
        }
        assertTrue(store.readChanges().isEmpty())
    }

    @Test
    fun aTermInThePastIsWrittenAndEndsTheAllowRightAway() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, token)

        val recorded = store.policyOperator()
            .setExpiryByUser(sessionA, PolicyCapability.PHONE_USE, token, "2020-01-01T00:00:00.000Z")

        assertTrue(recorded is PolicyWriteResult.Recorded)
        assertEquals(PolicyReason.EXPIRED, store.decide(sessionA, PolicyCapability.PHONE_USE, token).reason)
    }

    // -------------------------------------------------------------------- log

    @Test
    fun aChangeWithATermIsReadBackFromItsLine() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, token)
        val recorded = store.policyOperator()
            .setExpiryByUser(sessionA, PolicyCapability.PHONE_USE, token, end, syncBaseRevision = 7L)
                as PolicyWriteResult.Recorded

        val parsed = PolicyChange.parse(recorded.change.toJsonLine())

        assertEquals(recorded.change, parsed)
        assertEquals(end, parsed?.expiresAt)
        assertEquals(7L, parsed?.syncBaseRevision)
    }

    @Test
    fun theTermIsTheLastFieldOfTheLineAndTheOtherFieldsKeepTheirOrder() {
        val store = store()
        val recorded = store.policyOperator()
            .setExpiryByUser(sessionA, PolicyCapability.PHONE_USE, token, end, syncBaseRevision = 7L)
                as PolicyWriteResult.Recorded

        val keys = Regex("\"([A-Za-z]+)\":").findAll(recorded.change.toJsonLine())
            .map { it.groupValues[1] }
            .toList()

        assertEquals(
            listOf(
                "changeId", "revision", "namespace", "sessionId", "capability", "subject", "effect",
                "authority", "scopeDigest", "createdAt", "origin", "note", "syncBaseRevision", "expiresAt",
            ),
            keys,
        )
    }

    @Test
    fun aLineOfAnEarlierBuildKeepsItsIdentityAndItsMeaning() {
        val old = PolicyChange.create(
            scope = accountScope,
            request = PolicyChangeRequest(
                session = sessionA,
                capability = PolicyCapability.PHONE_USE,
                subject = token,
                effect = PolicyEffect.ALLOW,
                origin = PolicyChange.ORIGIN_TRUSTED_UI,
                syncBaseRevision = 3L,
            ),
            revision = 4,
            createdAt = start,
            origin = PolicyChange.ORIGIN_TRUSTED_UI,
        )

        val line = old.toJsonLine()
        val parsed = PolicyChange.parse(line)

        assertEquals(old.changeId, parsed?.changeId)
        assertNull(parsed?.expiresAt)
        assertFalse(line.contains("expiresAt"))
        // The identity of a change that carries no term is the identity the log has always
        // derived, so nothing of the past is redefined by the new field.
        assertEquals(
            old.changeId,
            PolicyChange.deriveId(
                scopeDigest = accountScope.digest,
                revision = 4,
                session = sessionA,
                capability = PolicyCapability.PHONE_USE,
                subject = token,
                effect = PolicyEffect.ALLOW,
                authority = PolicyAuthority.LOCAL,
                syncBaseRevision = 3L,
            ),
        )
    }

    @Test
    fun aTermThatWasChangedOnTheDiskIsNotAChange() {
        val store = store()
        val recorded = store.policyOperator()
            .setExpiryByUser(sessionA, PolicyCapability.PHONE_USE, token, end) as PolicyWriteResult.Recorded
        val line = recorded.change.toJsonLine()

        assertNull(PolicyChange.parse(line.replace(end, "2099-01-01T00:00:00.000Z")))
        // A value that is not an instant is not a change either.
        assertNull(PolicyChange.parse(line.replace(end, "2099-01-01")))
        // A field the log does not know is not a change either.
        assertNull(PolicyChange.parse(line.replace("\"expiresAt\"", "\"expires\"")))
    }

    @Test
    fun aStoreWhoseTermWasChangedOnTheDiskDeniesEverything() {
        val target = file()
        val first = store(log = FilePolicyChangeLog(target))
        val recorded = first.policyOperator()
            .setExpiryByUser(sessionA, PolicyCapability.PHONE_USE, token, end) as PolicyWriteResult.Recorded
        val tampered = recorded.change.toJsonLine().replace(end, "2099-01-01T00:00:00.000Z") + "\n"
        target.writeText(tampered, StandardCharsets.UTF_8)

        val reopened = store(log = FilePolicyChangeLog(target))

        val decision = reopened.decide(sessionA, PolicyCapability.PHONE_USE, token)
        assertFalse(decision.allowed)
        assertEquals(PolicyReason.STORE_UNREADABLE, decision.reason)
    }

    @Test
    fun inboundResourceExpiryIsDurableAtEqualityAndLeavesItsSiblingAvailable() {
        val changes = MemoryPolicyChangeLog()
        val logFile = java.io.File(folder.root, "synthetic-term.log")
        fun reopen(): PolicyStore {
            val limits = FilePolicyTermLimitLog(logFile)
            return PolicyStore(accountScope,changes, CanonicalPolicyProvider { _,_,_ ->
                PolicyDecision.allowed(PolicyReason.CANONICAL_POLICY, PolicySource.CANONICAL_POLICY)
            }, PolicyScopeConfiguration(localGrantConfersCanonicalAuthority = true),clock(),limits,limits)
        }
        val first = reopen()
        first.policyOperator().allowByUser(sessionA,PolicyCapability.PHONE_USE,token)
        first.policyOperator().allowByUser(sessionA,PolicyCapability.PHONE_USE,otherToken)
        assertEquals(PolicyTermLimitOutcome.Stricter,
            first.limitExpiryByControlPlane(sessionA,PolicyCapability.PHONE_USE,end,token))
        now = millis(end)
        val reopened = reopen()
        assertEquals(PolicyReason.EXPIRED,reopened.decide(sessionA,PolicyCapability.PHONE_USE,token).reason)
        assertTrue(reopened.decide(sessionA,PolicyCapability.PHONE_USE,otherToken).allowed)
        reopened.limitExpiryByControlPlane(sessionA,PolicyCapability.PHONE_USE,null,token)
        assertTrue(reopen().decide(sessionA,PolicyCapability.PHONE_USE,token).allowed)
    }

    @Test
    fun physicallyTornLegacyAppendGuardsOnlyTheNamedResourceThenRepairsAtomically() {
        val file = File(folder.root, "limit-journal")
        val first = FilePolicyTermLimitLog(file)
        first.put(sessionA, PolicyCapability.TOOL, end, start, "first")
        first.put(sessionA, PolicyCapability.TOOL, end, start, "second")
        file.appendText("""{"session":"canonical:worker-1","capability":"tool","subject":"first","expiresAt":"2026-01-0""")
        val reopened = FilePolicyTermLimitLog(file)
        assertEquals(PolicyTermLimit.Unknown, reopened.subjectLimitOf(sessionA, PolicyCapability.TOOL, "first"))
        assertEquals(PolicyTermLimit.Until(end), reopened.subjectLimitOf(sessionA, PolicyCapability.TOOL, "second"))
        assertEquals(PolicyTermLimit.Absent, reopened.subjectLimitOf(sessionB, PolicyCapability.TOOL, "first"))
        assertEquals(PolicyTermLimit.Absent, reopened.limitOf(sessionA, PolicyCapability.PHONE_USE))

        // Recover even though the authoritative deadline equals a previous committed value.
        assertEquals(PolicyTermLimitOutcome.Unchanged, reopened.put(sessionA, PolicyCapability.TOOL, end, start, "first"))
        assertTrue(file.readText().endsWith("\n"))
        assertFalse(file.readText().contains("uncertainLegacyAppend"))
        File(file.path + ".staging").writeText("a failed replacement must not be read")
        assertEquals(PolicyTermLimit.Until(end), FilePolicyTermLimitLog(file).subjectLimitOf(sessionA, PolicyCapability.TOOL, "first"))
        assertEquals(PolicyTermLimit.Until(end), FilePolicyTermLimitLog(file).subjectLimitOf(sessionA, PolicyCapability.TOOL, "second"))
    }

    @Test
    fun ambiguousPhysicalTailRemainsGuardedUntilEachCompatibleKeyIsObserved() {
        val file = File(folder.root, "unknown-resource-journal")
        file.writeText("""{"session":"canonical:worker-1","capability":"tool","subject":"folder/""")
        val log = FilePolicyTermLimitLog(file)
        assertEquals(PolicyTermLimit.Unknown, log.subjectLimitOf(sessionA, PolicyCapability.TOOL, "folder/a"))
        assertEquals(PolicyTermLimit.Absent, log.subjectLimitOf(sessionA, PolicyCapability.TOOL, "other"))
        log.put(sessionA, PolicyCapability.TOOL, null, start, "folder/a")
        val reopen = FilePolicyTermLimitLog(file)
        assertEquals(PolicyTermLimit.Absent, reopen.subjectLimitOf(sessionA, PolicyCapability.TOOL, "folder/a"))
        assertEquals(PolicyTermLimit.Unknown, reopen.subjectLimitOf(sessionA, PolicyCapability.TOOL, "folder/b"))
        assertEquals(PolicyTermLimit.Absent, reopen.subjectLimitOf(sessionB, PolicyCapability.TOOL, "folder/b"))
    }

    @Test
    fun fullyWrittenCorruptionIsNotDiscardedAsATornTailAndIoHasItsOwnReason() {
        val file = File(folder.root, "corrupt-journal")
        val good = FilePolicyTermLimitLog(file)
        good.put(sessionA, PolicyCapability.TOOL, end, start, "first")
        file.appendText("{broken}\n")
        val original = file.readText()
        assertEquals(PolicyTermLimit.Unknown, good.subjectLimitOf(sessionA, PolicyCapability.TOOL, "first"))
        assertEquals(PolicyTermLimitOutcome.Refused(PolicyTermLimitRefusal.STORE_CORRUPT),
            good.put(sessionA, PolicyCapability.TOOL, null, start, "first"))
        assertEquals(original, file.readText())
        val directory = FilePolicyTermLimitLog(folder.newFolder("not-a-file"))
        assertEquals(PolicyTermLimitOutcome.Refused(PolicyTermLimitRefusal.STORE_UNREADABLE),
            directory.put(sessionA, PolicyCapability.TOOL, end, start, "first"))
    }

    @Test
    fun sessionCapabilityAndResourceAreTypedAndRejectInjectedNulAtWriteAndRead() {
        val file = File(folder.root, "typed-journal")
        val log = FilePolicyTermLimitLog(file)
        log.put(sessionA, PolicyCapability.TOOL, end, start, "cols:status|draft")
        log.put(sessionA, PolicyCapability.PHONE_USE, end, start, "cols:status|draft")
        assertEquals(PolicyTermLimitOutcome.Refused(PolicyTermLimitRefusal.SUBJECT_INVALID),
            log.put(sessionA, PolicyCapability.TOOL, null, start, "cols:status\u0000draft"))
        assertEquals(PolicyTermLimit.Unknown, log.subjectLimitOf(sessionA, PolicyCapability.TOOL, "cols:status\u0000draft"))
        assertEquals(PolicyTermLimit.Until(end), log.subjectLimitOf(sessionA, PolicyCapability.TOOL, "cols:status|draft"))
        log.put(sessionA, PolicyCapability.TOOL, null, start, "cols:status|draft")
        assertEquals(PolicyTermLimit.Until(end), FilePolicyTermLimitLog(file).subjectLimitOf(sessionA, PolicyCapability.PHONE_USE, "cols:status|draft"))
        file.appendText("""{"session":"canonical:worker-1","capability":"tool","subject":"cols\u0000status","expiresAt":null,"at":"$start"}""" + "\n")
        assertEquals(PolicyTermLimitOutcome.Refused(PolicyTermLimitRefusal.STORE_CORRUPT),
            log.put(sessionA, PolicyCapability.TOOL, null, start, "cols:status|draft"))
    }

    @Test
    fun legacySyntheticEpochAndNewUnknownBothSurviveReopenAsRestrictionsNotPastDates() {
        val file = File(folder.root, "unknown-term-journal")
        file.writeText("""{"session":"canonical:worker-1","capability":"tool","subject":"first","expiresAt":"1970-01-01T00:00:00.000Z","at":"$start"}""" + "\n")
        val log = FilePolicyTermLimitLog(file)
        assertEquals(PolicyTermLimit.Unknown, log.subjectLimitOf(sessionA, PolicyCapability.TOOL, "first"))
        assertEquals(PolicyTermLimitOutcome.Stricter,
            log.putTerm(sessionA, PolicyCapability.TOOL, PolicyTermLimit.Unknown, start, "second"))
        assertEquals(PolicyTermLimit.Unknown, FilePolicyTermLimitLog(file).subjectLimitOf(sessionA, PolicyCapability.TOOL, "second"))
    }

    // --------------------------------------------------------------- the screen

    @Test
    fun aConfirmationRetimesTheVeryGrantTheUserSaw() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, token)
        val grant = grantOf(store, sessionA, token)

        val outcome = PolicyManagementMutations.setGrantExpiry(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            grant = grant,
            expiresAt = end,
            syncBaseRevision = { 7L },
        )

        val change = (outcome as PolicyMutationOutcome.Recorded).change
        assertEquals(end, change.expiresAt)
        assertEquals(PolicyChange.ORIGIN_TRUSTED_EXPIRY, change.origin)
        // The signed edit retains its causal base; the capture maps it to the exact resource operation.
        assertEquals(7L, change.syncBaseRevision)
        assertTrue(PolicyManagementModel.canSyncExpiryEdit(grant))
        now = millis(end) + 1L
        assertEquals(PolicyReason.EXPIRED, store.decide(sessionA, PolicyCapability.PHONE_USE, token).reason)
    }

    @Test
    fun anOldConfirmationCannotRetimeAGrantThatWasTakenBack() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, token)
        val grant = grantOf(store, sessionA, token)
        store.policyOperator().revokeResourceByUser(sessionA, PolicyCapability.PHONE_USE, token)

        val outcome = PolicyManagementMutations.setGrantExpiry(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            grant = grant,
            expiresAt = null,
        )

        assertEquals(PolicyManagementMutations.TARGET_CHANGED, (outcome as PolicyMutationOutcome.Refused).code)
        assertFalse(store.decide(sessionA, PolicyCapability.PHONE_USE, token).allowed)
    }

    @Test
    fun anOldConfirmationCannotRetimeAGrantANewerDecisionReplaced() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, token)
        val grant = grantOf(store, sessionA, token)
        // A newer decision of the user replaces the grant the confirmation was about.
        store.policyOperator().setExpiryByUser(sessionA, PolicyCapability.PHONE_USE, token, end)

        val outcome = PolicyManagementMutations.setGrantExpiry(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            grant = grant,
            expiresAt = null,
        )

        assertEquals(PolicyManagementMutations.TARGET_CHANGED, (outcome as PolicyMutationOutcome.Refused).code)
    }

    @Test
    fun aConfirmationOfAnotherScopeWritesNothing() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, token)
        val grant = grantOf(store, sessionA, token)

        val outcome = PolicyManagementMutations.setGrantExpiry(
            confirmed = accountScope,
            currentScope = { null },
            storeOf = { store },
            grant = grant,
            expiresAt = end,
        )

        assertEquals(PolicyManagementMutations.SCOPE_CHANGED, (outcome as PolicyMutationOutcome.Refused).code)
        assertEquals(1, store.readChanges().size)
    }

    @Test
    fun aTermThatIsNotAnInstantIsRefusedByTheConfirmation() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE, token)
        val grant = grantOf(store, sessionA, token)

        val outcome = PolicyManagementMutations.setGrantExpiry(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            grant = grant,
            expiresAt = "2030-01-01",
        )

        assertEquals(PolicyManagementMutations.EXPIRY_INVALID, (outcome as PolicyMutationOutcome.Refused).code)
        assertEquals(1, store.readChanges().size)
    }

    @Test
    fun theTermOfAWholeCapabilityCarriesTheBaseOfTheSync() {
        val store = store()
        store.policyOperator().allowByUser(sessionA, PolicyCapability.PHONE_USE)
        val grant = grantOf(store, sessionA, null)

        val outcome = PolicyManagementMutations.setGrantExpiry(
            confirmed = accountScope,
            currentScope = { accountScope },
            storeOf = { store },
            grant = grant,
            expiresAt = end,
            syncBaseRevision = { 7L },
        )

        val change = (outcome as PolicyMutationOutcome.Recorded).change
        assertEquals(7L, change.syncBaseRevision)
        assertTrue(PolicyManagementModel.canSyncExpiryEdit(grant))
    }

    // ---------------------------------------------------------------- helpers

    private fun grantOf(store: PolicyStore, session: PolicySessionKey, subject: String?): PolicyLocalGrant =
        PolicyManagementModel.localGrants(store.effectivePolicy(session))
            .first { it.capability == PolicyCapability.PHONE_USE && it.subject == subject }

    private fun file(): File = File(folder.root, "changes.log")
}
