package superagent.android.permission

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import superagent.android.node.NodeConnectionConfig
import superagent.android.policy.FilePolicyTermLimitLog
import superagent.android.policy.MemoryPolicyChangeLog
import superagent.android.policy.PolicyAppScope
import superagent.android.policy.PolicyAuthority
import superagent.android.policy.PolicyCapability
import superagent.android.policy.PolicyChange
import superagent.android.policy.PolicyClock
import superagent.android.policy.PolicyEffect
import superagent.android.policy.PolicyEvaluation
import superagent.android.policy.PolicyExpiry
import superagent.android.policy.PolicyReason
import superagent.android.policy.PolicyScopeConfiguration
import superagent.android.policy.PolicySessionKey
import superagent.android.policy.PolicyStore

/**
 * The closed loop of a conflict and the terms the control plane publishes, on the real store of the policy.
 *
 * The checks use the real rules of the policy — not a stand-in — so what they hold to is what a call of a session
 * would really get:
 *
 * - while a conflict waits, the stricter state is in force and every entry it takes away is remembered as an overlay
 *   of that one conflict;
 * - when the person decided and the control plane publishes a state that holds an entry again, only the entries of
 *   that conflict are written back, with the authority they had and with the stricter of the two terms;
 * - a later deny of the person is a decision of its own: the overlay never touches it;
 * - a term the control plane published is a ceiling: it denies from the instant it names, a later local allow does not
 *   open it again, a longer term or a term that is taken away opens nothing, and a stricter local term still decides.
 */
class PermissionConflictResolutionTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    private val account = PolicyAppScope.account("https://node.example.test", "node-a")
    private val session = PolicySessionKey.canonical("worker-1")
    private val subject = "mcp__x__y"
    private val far = "2030-01-01T00:00:00.000Z"
    private val soon = "2027-01-01T00:00:00.000Z"

    private var now: Long = PolicyExpiry.millisOf("2026-01-01T00:00:00.000Z")!!

    // The directory of the rule is only there once the rule ran, so everything that touches the disk is lazy.
    private val limits: FilePolicyTermLimitLog by lazy {
        FilePolicyTermLimitLog(File(folder.newFolder("limits"), FilePolicyTermLimitLog.FILE_NAME))
    }

    private val policyStore: PolicyStore by lazy {
        PolicyStore(
            scope = account,
            log = MemoryPolicyChangeLog(),
            configuration = PolicyScopeConfiguration(localGrantConfersCanonicalAuthority = true),
            clock = PolicyClock { now },
            limits = limits,
            limitLog = limits,
        )
    }
    private val policy: PolicyStoreSyncBridge by lazy { PolicyStoreSyncBridge(policyStore) }
    private val transport = ScriptedTransport()
    private val worker = FakeWorker().apply { owned += "worker-1" }
    private val sync: PermissionSyncStore by lazy { PermissionSyncStore(folder.newFolder("partition")) }

    @Test
    fun theStricterStateIsInForceWhileTheConflictWaitsAndTheEntryIsRemembered() {
        policyStore.policyOperator().allowByUser(session, PolicyCapability.TOOL, subject, syncBaseRevision = 0L)
        transport.pullAnswer = PermissionSyncAnswer.Ok(pull(conflicts = listOf(conflict()), scopes = listOf(scopeView())))

        client().runRound()

        assertFalse(policyStore.decide(session, PolicyCapability.TOOL, subject).allowed)
        // The denial carries the authority of the control plane, not the authority of the person.
        val deciding = PolicyEvaluation.decidingChange(session, PolicyCapability.TOOL, subject, policyStore.readChanges())
        assertEquals(PolicyEffect.DENY, deciding?.effect)
        assertEquals(PolicyAuthority.CANONICAL, deciding?.authority)
        assertEquals(PolicyChange.ORIGIN_CONTROL_PLANE, deciding?.origin)
        val overlay = sync.conflictOverlay()
        assertEquals(1, overlay.size)
        assertEquals("permission-conflict-1", overlay.single().conflictId)
        assertEquals(deciding?.changeId, overlay.single().denyChangeId)
        assertEquals(PolicyAuthority.LOCAL.wire, overlay.single().priorAuthority)
        // The work that depends on the entry is stopped as soon as the fact arrives.
        assertEquals(listOf("worker-1"), worker.interrupted)
    }

    @Test
    fun theEntryTheChosenSideHoldsAgainIsWrittenBackWithItsOwnAuthorityAndTheStricterTerm() {
        policyStore.policyOperator().allowByUser(session, PolicyCapability.TOOL, subject, syncBaseRevision = 0L)
        policyStore.policyOperator().setExpiryByUser(session, PolicyCapability.TOOL, subject, expiresAt = far)
        transport.pullAnswer = PermissionSyncAnswer.Ok(pull(conflicts = listOf(conflict()), scopes = listOf(scopeView())))
        client().runRound()
        assertFalse(policyStore.decide(session, PolicyCapability.TOOL, subject).allowed)

        // The person decided: the conflict is not open any more and the state of the control plane holds the entry
        // again, with a term that is earlier than the one the entry had.
        transport.pullAnswer = PermissionSyncAnswer.Ok(pull(
            revision = 7,
            conflicts = emptyList(),
            scopes = listOf(scopeView(revision = 7, grants = listOf(grant(listOf(subject), soon)))),
        ))
        client().runRound()

        val decision = policyStore.decide(session, PolicyCapability.TOOL, subject)
        assertTrue(decision.allowed)
        val deciding = PolicyEvaluation.decidingChange(session, PolicyCapability.TOOL, subject, policyStore.readChanges())
        assertEquals(PolicyChange.ORIGIN_CONFLICT_RESOLUTION, deciding?.origin)
        // The restore carries the authority the entry had before the conflict, and never a wider one.
        assertEquals(PolicyAuthority.LOCAL, deciding?.authority)
        // And the stricter of the two terms: the control plane may shorten what the person has, never lengthen it.
        assertEquals(soon, deciding?.expiresAt)
        assertTrue(sync.conflictOverlay().isEmpty())
        // The restore is not a decision of the person, so it is never captured and never sent.
        assertTrue(sync.pending().none { it.policyChangeId == deciding?.changeId })
    }

    @Test
    fun aLaterDenyOfThePersonIsNeverLifted() {
        policyStore.policyOperator().allowByUser(session, PolicyCapability.TOOL, subject, syncBaseRevision = 0L)
        transport.pullAnswer = PermissionSyncAnswer.Ok(pull(conflicts = listOf(conflict()), scopes = listOf(scopeView())))
        client().runRound()

        // The person denies the very same resource on this device after the conflict took it away.
        policyStore.policyOperator().revokeByUser(session, PolicyCapability.TOOL, subject)
        transport.pullAnswer = PermissionSyncAnswer.Ok(pull(
            revision = 7,
            conflicts = emptyList(),
            scopes = listOf(scopeView(revision = 7, grants = listOf(grant(listOf(subject), null)))),
        ))
        client().runRound()

        val decision = policyStore.decide(session, PolicyCapability.TOOL, subject)
        assertFalse(decision.allowed)
        assertEquals(PolicyReason.LOCAL_REVOKE, decision.reason)
        assertTrue(sync.conflictOverlay().isEmpty())
    }

    @Test
    fun anEntryTheChosenSideDoesNotHoldStaysDenied() {
        policyStore.policyOperator().allowByUser(session, PolicyCapability.TOOL, subject, syncBaseRevision = 0L)
        transport.pullAnswer = PermissionSyncAnswer.Ok(pull(conflicts = listOf(conflict()), scopes = listOf(scopeView())))
        client().runRound()

        // The person chose the other side: the state of the control plane holds another resource and not this one.
        transport.pullAnswer = PermissionSyncAnswer.Ok(pull(
            revision = 7,
            conflicts = emptyList(),
            scopes = listOf(scopeView(revision = 7, grants = listOf(grant(listOf("mcp__x__z"), null)))),
        ))
        client().runRound()

        assertFalse(policyStore.decide(session, PolicyCapability.TOOL, subject).allowed)
        assertTrue(sync.conflictOverlay().isEmpty())
    }

    @Test
    fun anEntryThatAlreadyRanOutIsNotWrittenBack() {
        policyStore.policyOperator().allowByUser(session, PolicyCapability.TOOL, subject, syncBaseRevision = 0L)
        policyStore.policyOperator().setExpiryByUser(session, PolicyCapability.TOOL, subject, expiresAt = soon)
        transport.pullAnswer = PermissionSyncAnswer.Ok(pull(conflicts = listOf(conflict()), scopes = listOf(scopeView())))
        client().runRound()

        // The term of the entry ran out while the conflict waited. Writing it back would open a grant that is over.
        now = PolicyExpiry.millisOf(soon)!! + 1L
        transport.pullAnswer = PermissionSyncAnswer.Ok(pull(
            revision = 7,
            conflicts = emptyList(),
            scopes = listOf(scopeView(revision = 7, grants = listOf(grant(listOf(subject), null)))),
        ))
        client().runRound()

        assertFalse(policyStore.decide(session, PolicyCapability.TOOL, subject).allowed)
        assertTrue(sync.conflictOverlay().isEmpty())
    }

    @Test
    fun aTermOfTheControlPlaneDeniesFromItsInstantAndALaterLocalAllowDoesNotOpenIt() {
        policyStore.policyOperator().allowByUser(session, PolicyCapability.TOOL, subject, syncBaseRevision = 0L)
        transport.pullAnswer = PermissionSyncAnswer.Ok(pull(
            scopes = listOf(scopeView(grants = listOf(grant(listOf(subject), soon)))),
        ))

        client().runRound()

        // Before the instant the entry is allowed, and the work that depends on it was stopped when the term arrived.
        assertTrue(policyStore.decide(session, PolicyCapability.TOOL, subject).allowed)
        assertEquals(listOf("worker-1"), worker.interrupted)

        // A later allow of the person does not open what the term closed.
        now = PolicyExpiry.millisOf(soon)!! + 1L
        policyStore.policyOperator().allowByUser(session, PolicyCapability.TOOL, subject, syncBaseRevision = 0L)
        val decision = policyStore.decide(session, PolicyCapability.TOOL, subject)
        assertFalse(decision.allowed)
        assertEquals(PolicyReason.EXPIRED, decision.reason)
    }

    @Test
    fun aTermThatIsTakenAwayOpensNothingAndAStricterLocalTermStillDecides() {
        policyStore.policyOperator().allowByUser(session, PolicyCapability.TOOL, subject, syncBaseRevision = 0L)
        policyStore.policyOperator().setExpiryByUser(session, PolicyCapability.TOOL, subject, expiresAt = soon)
        transport.pullAnswer = PermissionSyncAnswer.Ok(pull(
            scopes = listOf(scopeView(grants = listOf(grant(listOf(subject), far)))),
        ))
        client().runRound()

        // The control plane holds a longer term. It may not lengthen the term the person set on this device.
        now = PolicyExpiry.millisOf(soon)!! + 1L
        assertFalse(policyStore.decide(session, PolicyCapability.TOOL, subject).allowed)

        // A term that is taken away again opens nothing either: the term of the person is still over.
        transport.pullAnswer = PermissionSyncAnswer.Ok(pull(revision = 6, scopes = listOf(scopeView(revision = 6))))
        client().runRound()
        assertFalse(policyStore.decide(session, PolicyCapability.TOOL, subject).allowed)
    }

    // ---------------------------------------------------------------- helpers

    private fun client(): PermissionSyncClient = PermissionSyncClient(
        config = NodeConnectionConfig(
            endpoint = "https://node.example.test",
            nodeId = "node-a",
            credential = "phone-credential",
        ),
        store = sync,
        transport = transport,
        policy = policy,
        worker = worker,
        partition = PermissionSyncStore.partition("https://node.example.test", "node-a"),
    )

    private fun grant(resources: List<String>, expiry: String?): PermissionGrant =
        PermissionGrant(capability = "tool", resourceScope = resources, expiry = expiry)

    private fun scopeView(revision: Long = 5L, grants: List<PermissionGrant> = emptyList()): PermissionScopeView =
        PermissionScopeView(
            scopeKey = "canonical:worker-1",
            scope = PermissionScope.Canonical("worker-1"),
            revision = revision,
            effective = grants,
            conflictId = if (grants.isEmpty()) "permission-conflict-1" else null,
        )

    private fun conflict(): PermissionConflictView = PermissionConflictView(
        conflictId = "permission-conflict-1",
        scopeKey = "canonical:worker-1",
        revision = 5L,
        // The stricter of the two sides holds nothing of this capability while the conflict waits.
        effective = emptyList(),
        capability = "tool",
        branches = listOf(
            branch("phone-change", "expand", listOf(subject), listOf(grant(listOf(subject), null))),
            branch("desktop-change", "revoke", emptyList(), emptyList()),
        ),
    )

    private fun branch(
        changeId: String,
        operation: String,
        operand: List<String>,
        state: List<PermissionGrant>,
    ): PermissionConflictBranchView = PermissionConflictBranchView(
        changeId = changeId,
        deviceId = if (changeId.startsWith("phone")) "node-a" else "desktop",
        operation = PermissionOperation.of(operation)!!,
        capability = "tool",
        resourceScope = operand,
        createdAt = "2026-01-01T00:00:00.000Z",
        effectiveAfter = state,
        selectable = true,
    )

    private fun pull(
        revision: Long = 5L,
        conflicts: List<PermissionConflictView> = emptyList(),
        scopes: List<PermissionScopeView> = emptyList(),
    ): PermissionPullResponse = PermissionPullResponse(
        installationEpoch = "install-one",
        lastDeviceSeq = 0L,
        revision = revision,
        after = 0L,
        scopes = scopes,
        changes = emptyList(),
        conflicts = conflicts,
        confirmedChangeIds = emptyList(),
        gap = false,
    )

    /** The transport of the test: it answers what the check scripts. */
    private class ScriptedTransport : PermissionSyncTransport {
        var pullAnswer: PermissionSyncAnswer<PermissionPullResponse> = PermissionSyncAnswer.Ok(
            PermissionPullResponse(
                installationEpoch = "install-one",
                lastDeviceSeq = 0L,
                revision = 0L,
                after = 0L,
                scopes = emptyList(),
                changes = emptyList(),
                conflicts = emptyList(),
                confirmedChangeIds = emptyList(),
                gap = false,
            ),
        )

        override fun pull(
            nodeId: String,
            epoch: String,
            after: Long,
            knownChangeIds: List<String>,
        ): PermissionSyncAnswer<PermissionPullResponse> {
            val answer = pullAnswer
            return if (answer is PermissionSyncAnswer.Ok) {
                PermissionSyncAnswer.Ok(answer.value.copy(installationEpoch = epoch, after = after))
            } else {
                answer
            }
        }

        override fun push(
            nodeId: String,
            submissions: List<PermissionSyncSubmission>,
        ): PermissionSyncAnswer<List<PermissionChangeOutcome>> = PermissionSyncAnswer.Ok(emptyList())
    }

    /** The work of the test: it holds the sessions of this device. */
    private class FakeWorker : PermissionSyncWorker {
        val owned = LinkedHashSet<String>()
        val interrupted = ArrayList<String>()

        override fun owns(sessionId: String): Boolean = owned.contains(sessionId)

        override fun interrupt(sessionId: String): Boolean {
            interrupted += sessionId
            return true
        }
    }
}
