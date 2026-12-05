package superagent.android.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import superagent.android.node.NodeConnectionConfig
import superagent.android.policy.PolicyAppScope
import superagent.android.policy.PolicyCapability
import superagent.android.policy.PolicyChange
import superagent.android.policy.PolicyChangeRequest
import superagent.android.policy.PolicyEffect
import superagent.android.policy.PolicySessionKey
import superagent.android.policy.PolicyTermLimit
import superagent.android.policy.PolicyTermLimitOutcome
import superagent.android.policy.PolicyTermLimitRefusal

/**
 * The client of the permission sync, driven with a script instead of a control plane.
 *
 * The checks walk the whole path of a change of the user: it is read from the durable log of
 * the policy, it is put in the queue, it is sent with its own identity and its own content,
 * and the answer of the control plane decides what happens to it. The checks of the failure
 * paths hold the line that the permissions of this device stay in force when the control
 * plane does not understand the change, and that they are taken away when the change cannot
 * be verified.
 */
class PermissionSyncClientTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    private val account = PolicyAppScope.account("https://node.example.test", "node-a")
    private val transport = ScriptedTransport()
    private val policy = FakePolicy()
    private val worker = FakeWorker()
    private val capture = PermissionSyncCapture("node-a")

    @Test
    fun theChangeOfTheUserIsSentWithItsOwnIdentityAndItsOwnContent() {
        val change = change(revision = 1)
        policy.changes += change
        val client = client()

        client.runRound()

        assertEquals(1, transport.pushes.size)
        val submission = transport.pushes.first().first()
        assertEquals(identityOf(change), submission.record.changeId)
        assertEquals("worker-1", (submission.record.scope as PermissionScope.Canonical).controlSessionId)
        assertEquals("tool", submission.record.capability)
        assertEquals(listOf("mcp__x__y"), submission.record.resourceScope)
        // The signature is made when the change is sent and it is never written down.
        assertTrue(submission.signature.isNotBlank())
        assertFalse(storeText().contains(submission.signature))
    }

    @Test
    fun aChangeThatIsRefusedForGoodLeavesTheQueue() {
        val change = change(revision = 1)
        policy.changes += change
        transport.pushAnswer = PermissionSyncAnswer.Ok(
            listOf(outcome(identityOf(change), PermissionSyncStatus.REJECTED, PermissionOutcomeCode.INVALID_RECORD)),
        )
        val client = client()

        client.runRound()

        assertTrue(store.pending().isEmpty())
        assertEquals(PermissionOutcomeCode.INVALID_RECORD.wire, client.state().code)
    }

    @Test
    fun aChangeThatWaitsForItsPredecessorKeepsItsIdentityAndItsContent() {
        val change = change(revision = 1)
        policy.changes += change
        transport.pushAnswer = PermissionSyncAnswer.Ok(
            listOf(
                outcome(
                    identityOf(change),
                    PermissionSyncStatus.PENDING_RETRY,
                    PermissionOutcomeCode.CAUSAL_DEPENDENCY_PENDING,
                ),
            ),
        )
        val client = client()

        client.runRound()
        val first = transport.pushes.first().first()

        // The change is sent again, with the very same identity and the very same content.
        client.runRound()
        val again = transport.pushes.last().first()

        assertEquals(1, store.pending().size)
        assertEquals(first.record.changeId, again.record.changeId)
        assertEquals(first.record, again.record)
        assertEquals(first.record.deviceSeq, again.record.deviceSeq)
    }

    @Test
    fun aBatchIsConfirmedPartByPart() {
        val first = change(revision = 1, subject = "mcp__x__y")
        val second = change(revision = 2, subject = "mcp__x__z")
        policy.changes += first
        policy.changes += second
        transport.pushAnswer = PermissionSyncAnswer.Ok(
            listOf(
                outcome(identityOf(first), PermissionSyncStatus.SYNCED, PermissionOutcomeCode.APPLIED),
                outcome(
                    identityOf(second),
                    PermissionSyncStatus.PENDING_RETRY,
                    PermissionOutcomeCode.CAUSAL_DEPENDENCY_PENDING,
                ),
            ),
        )
        val client = client()

        client.runRound()

        // The change that was accepted left the queue, the one that waits for its
        // predecessor stayed, and the independent entry did not hold the other one back.
        assertEquals(1, store.pending().size)
        assertEquals(0L, store.pullCursor())
    }

    @Test
    fun aVersionOfTheSchemaTheControlPlaneDoesNotSpeakBlocksTheSyncAndKeepsThePermissions() {
        val change = change(revision = 1)
        policy.changes += change
        transport.pushAnswer = PermissionSyncAnswer.Ok(
            listOf(
                outcome(
                    identityOf(change),
                    PermissionSyncStatus.SYNC_BLOCKED,
                    PermissionOutcomeCode.SCHEMA_INCOMPATIBLE,
                ),
            ),
        )
        val client = client()

        client.runRound()

        assertEquals(PermissionSyncPhase.BLOCKED, client.state().phase)
        assertEquals(PermissionOutcomeCode.SCHEMA_INCOMPATIBLE.wire, client.state().code)
        // The permissions of this device stay exactly as they are.
        assertTrue(policy.revocations.isEmpty())
        // The change keeps its place, so it is sent again after an upgrade.
        assertEquals(1, store.pending().size)
    }

    @Test
    fun aRefusalOfTheCredentialTakesTheExpansionsOfThisDeviceAway() {
        policy.changes += change(revision = 1, sessionId = "worker-1")
        policy.changes += change(revision = 2, sessionId = "worker-2")
        transport.pushAnswer = PermissionSyncAnswer.Refused(OkHttpPermissionSyncTransport.CODE_UNAUTHORIZED)
        val client = client()

        client.runRound()

        assertEquals(PermissionSyncPhase.BLOCKED, client.state().phase)
        assertEquals(OkHttpPermissionSyncTransport.CODE_UNAUTHORIZED, client.state().code)
        // The expansions of this device that cannot be verified are taken away, and only the
        // ones of the sessions they belong to.
        assertEquals(2, policy.revocations.size)
        assertEquals(
            setOf("worker-1", "worker-2"),
            policy.revocations.map { it.session.sessionId }.toSet(),
        )
        assertTrue(policy.revocations.all { it.capability == PolicyCapability.TOOL })
        assertTrue(policy.revocations.all { it.subject == "mcp__x__y" })
    }

    @Test
    fun aDecisionOfTheUserAfterTheExpansionIsNotTakenAway() {
        // The user granted the tool and then took it away again. The deciding change is the
        // decision of the user, so the expansion is not the change that decides the
        // permission any more and the withdrawal of the sync leaves it alone.
        policy.changes += change(revision = 1)
        policy.changes += change(revision = 2, effect = PolicyEffect.DENY)
        transport.pushAnswer = PermissionSyncAnswer.Refused(OkHttpPermissionSyncTransport.CODE_UNAUTHORIZED)
        val client = client()

        client.runRound()

        assertTrue(policy.revocations.isEmpty())
    }

    @Test
    fun aNarrowingOfTheControlPlaneIsAppliedToThisDevice() {
        policy.changes += change(revision = 1)
        worker.owned += "worker-1"
        transport.pullAnswer = PermissionSyncAnswer.Ok(
            pullResponse(
                revision = 9,
                changes = listOf(
                    PermissionPullChange(
                        revision = 9,
                        change = PermissionSyncFixture.RECORD.copy(
                            changeId = "psc-remote",
                            operation = PermissionOperation.REVOKE,
                            resourceScope = emptyList(),
                        ),
                    ),
                ),
            ),
        )
        val client = client()

        client.runRound()

        assertEquals(1, policy.revocations.size)
        assertEquals("worker-1", policy.revocations.first().session.sessionId)
        assertEquals(PolicyCapability.TOOL, policy.revocations.first().capability)
        // The work that depends on the permission is stopped.
        assertEquals(listOf("worker-1"), worker.interrupted)
    }

    @Test
    fun anExpansionOfTheControlPlaneIsNeverAppliedToThisDevice() {
        policy.changes += change(revision = 1)
        transport.pullAnswer = PermissionSyncAnswer.Ok(
            pullResponse(
                revision = 9,
                changes = listOf(
                    PermissionPullChange(
                        revision = 9,
                        change = PermissionSyncFixture.RECORD.copy(
                            changeId = "psc-remote",
                            operation = PermissionOperation.EXPAND,
                            resourceScope = listOf("mcp__other"),
                        ),
                    ),
                ),
            ),
        )
        val client = client()

        client.runRound()

        // A remote result may never grant a permission of a session of this device.
        assertEquals(0, policy.revocations.size)
    }

    @Test
    fun aConflictTakesTheWiderSideAway() {
        policy.changes += change(revision = 1)
        worker.owned += "worker-1"
        transport.pullAnswer = PermissionSyncAnswer.Ok(
            pullResponse(
                revision = 9,
                conflicts = listOf(
                    PermissionConflictView(
                        conflictId = "permission-conflict-1",
                        scopeKey = "canonical:worker-1",
                        revision = 9,
                        effective = emptyList(),
                        capability = PolicyCapability.TOOL.wire,
                    ),
                ),
            ),
        )
        val client = client()

        client.runRound()

        // The state that is in force while the fork waits for the user is the stricter one.
        assertEquals(1, policy.revocations.size)
        assertEquals("worker-1", policy.revocations.first().session.sessionId)
        assertEquals(PermissionSyncPhase.CONFLICT, client.state().phase)
    }

    @Test
    fun thePullCarriesTheEpochAndAsksForTheChangesThatWait() {
        val change = change(revision = 1)
        policy.changes += change
        val client = client()

        client.runRound()

        val pull = transport.pulls.first()
        assertEquals(store.installationEpoch(), pull.epoch)
        // A new installation starts with the whole state.
        assertEquals(0L, pull.after)
        // The identity of the change that waits is asked for, so a change that fell out of
        // the recent confirmations is confirmed as well.
        assertTrue(pull.known.contains(identityOf(change)))
    }

    @Test
    fun theControlPlaneThatCannotBeReachedChangesNothing() {
        policy.changes += change(revision = 1)
        transport.pullAnswer = PermissionSyncAnswer.Unreachable
        val client = client()

        client.runRound()

        // Nothing was sent, because the reconciliation comes first.
        assertTrue(transport.pushes.isEmpty())
        assertEquals(PermissionSyncClient.CODE_UNREACHABLE, client.state().code)
        // The change of the user keeps its place in the queue.
        assertEquals(1, store.pending().size)
        assertTrue(policy.revocations.isEmpty())
    }

    @Test
    fun anEpochTheControlPlaneDoesNotKnowBlocksTheSyncAndKeepsThePermissions() {
        policy.changes += change(revision = 1)
        transport.pullAnswer = PermissionSyncAnswer.Refused(PermissionOutcomeCode.STALE_INSTALLATION_EPOCH.wire)
        val client = client()
        val epoch = store.installationEpoch()

        client.runRound()

        assertEquals(PermissionSyncPhase.BLOCKED, client.state().phase)
        assertEquals(PermissionOutcomeCode.STALE_INSTALLATION_EPOCH.wire, client.state().code)
        // The epoch is not promoted behind the back of the user: the same epoch is asked for
        // again, and the facts of this device stay as they are.
        assertEquals(epoch, store.installationEpoch())
        assertEquals(epoch, transport.pulls.first().epoch)
        assertTrue(policy.revocations.isEmpty())
        assertEquals(1, store.pending().size)
    }

    @Test
    fun theStateOfTheSyncIsShortAndMachineReadable() {
        val client = client()

        client.runRound()

        val state = client.state()
        assertNotEquals("", state.epoch)
        assertTrue(state.pending >= 0)
        assertTrue(state.conflicts >= 0)
        assertEquals(PermissionSyncPhase.IDLE, state.phase)
    }

    @Test
    fun theStateOfOneAccountIsNeverWrittenByTwoClients() {
        val first = client()
        val second = client()

        assertTrue(first.start())
        // The second client of the same account does not write the state of that account.
        assertFalse(second.start())
        first.close()
        // The account is free again once the first client is released.
        assertTrue(second.start())
        second.close()
    }

    @Test
    fun twoExactRevokesOfOneObjectInOneBatchAreBothApplied() {
        policy.changes += change(revision = 1, subject = "mcp__x__y")
        policy.changes += change(revision = 2, subject = "mcp__x__z")
        worker.owned += "worker-1"
        transport.pullAnswer = PermissionSyncAnswer.Ok(
            pullResponse(
                revision = 9,
                changes = listOf(
                    PermissionPullChange(
                        revision = 8,
                        change = PermissionSyncFixture.RECORD.copy(
                            changeId = "psc-remote-a",
                            operation = PermissionOperation.REVOKE_RESOURCE,
                            resourceScope = listOf("mcp__x__y"),
                        ),
                    ),
                    PermissionPullChange(
                        revision = 9,
                        change = PermissionSyncFixture.RECORD.copy(
                            changeId = "psc-remote-b",
                            operation = PermissionOperation.REVOKE_RESOURCE,
                            resourceScope = listOf("mcp__x__z"),
                        ),
                    ),
                ),
                exactResourceRevoke = true,
            ),
        )
        val client = client()

        client.runRound()

        // Both resources of the one object are taken away: neither of the two facts is
        // swallowed by the other, and no third resource is touched.
        assertEquals(2, policy.revocations.size)
        assertEquals(
            setOf("mcp__x__y", "mcp__x__z"),
            policy.revocations.map { it.subject }.toSet(),
        )
        assertTrue(policy.revocations.all { it.session.sessionId == "worker-1" })
    }

    @Test
    fun anExpansionAlreadyInThePulledStateSupersedesAnEarlierExactRevoke() {
        policy.changes += change(revision = 1, subject = "mcp__x__y")
        policy.changes += change(revision = 2, subject = "mcp__x__z")
        worker.owned += "worker-1"
        transport.pullAnswer = PermissionSyncAnswer.Ok(
            pullResponse(
                revision = 9,
                changes = listOf(
                    PermissionPullChange(
                        revision = 8,
                        change = PermissionSyncFixture.RECORD.copy(
                            changeId = "psc-remote-a",
                            operation = PermissionOperation.REVOKE_RESOURCE,
                            resourceScope = listOf("mcp__x__y"),
                        ),
                    ),
                    PermissionPullChange(
                        revision = 9,
                        change = PermissionSyncFixture.RECORD.copy(
                            changeId = "psc-remote-b",
                            operation = PermissionOperation.EXPAND,
                            resourceScope = listOf("mcp__x__y"),
                        ),
                    ),
                ),
                scopes = listOf(PermissionScopeView(
                    scopeKey = "canonical:worker-1",
                    scope = PermissionScope.Canonical("worker-1"),
                    revision = 9,
                    effective = listOf(PermissionGrant("tool", resourceScope = listOf("mcp__x__y", "mcp__x__z"))),
                )),
                exactResourceRevoke = true,
            ),
        )
        val client = client()

        client.runRound()

        assertTrue(policy.revocations.isEmpty())
    }

    @Test
    fun resourceDeadlineWaitsAcrossReopenAndIsNeverRetriedAsAWholeRuleOnAnOldServer() {
        val subject = "mcp__x__y"
        val until = "2030-01-01T00:00:00.000Z"
        policy.changes += PolicyChange.create(scope=account, request=PolicyChangeRequest(
            session=PolicySessionKey.canonical("worker-1"), capability=PolicyCapability.TOOL, subject=subject,
            effect=PolicyEffect.ALLOW, note="", origin=PolicyChange.ORIGIN_TRUSTED_EXPIRY, expiresAt=until, syncBaseRevision=0),
            revision=1,createdAt="2026-01-01T00:00:00.000Z",origin=PolicyChange.ORIGIN_TRUSTED_EXPIRY)
        client().runRound()
        assertTrue(transport.pushes.isEmpty())
        val held=store.pending().single().record
        assertEquals(PermissionOperation.CHANGE_RESOURCE_EXPIRY,held.operation)
        transport.pullAnswer=PermissionSyncAnswer.Ok(pullResponse(revision=0).copy(exactResourceExpiry=true))
        client().runRound()
        assertEquals(held,transport.pushes.single().single().record)
        assertEquals(listOf(subject),held.resourceScope)
        assertEquals(until,held.expiry)
    }

    @Test
    fun blockedTermWriteDoesNotAckPullAndStillSendsCausalRestrictivePrefix() {
        val unverifiedSubject = "mcp__a__blocked"
        val pendingExpansion = change(revision = 2, subject = "mcp__x__allowed")
        worker.owned += "worker-1"
        policy.changes += exactRevoke(revision = 1, subject = "mcp__x__revoked")
        policy.changes += pendingExpansion
        policy.termWriteBlocked = unverifiedSubject
        val revision = 8L
        val response = pullResponse(revision = revision, exactResourceRevoke = true, scopes = listOf(
            PermissionScopeView(
                scopeKey = "canonical:worker-1",
                scope = PermissionScope.Canonical("worker-1"),
                revision = revision,
                effective = listOf(PermissionGrant("tool", resourceScope = listOf(unverifiedSubject),
                    resourceExpiries = mapOf(unverifiedSubject to PolicyTermLimit.Unknown))),
            ),
        )).copy(exactResourceExpiry = true)
        transport.pullAnswer = PermissionSyncAnswer.Ok(response)
        val client = client()
        client.runRound()

        assertEquals(0L, store.pullCursor())
        assertEquals("term-limit:store-unwritable", client.state().code)
        assertTrue(store.scopeViews().isEmpty())
        assertEquals(listOf(PermissionOperation.REVOKE_RESOURCE), transport.pushes.single().map { it.record.operation })
        assertTrue(store.pending().any { it.record.operation == PermissionOperation.EXPAND })

        policy.termWriteBlocked = null
        client.runRound()
        assertEquals(revision, store.pullCursor())
        assertEquals(response.scopes, store.scopeViews())
        // This round retries the unsettled restrictive operation; only a real server
        // receipt allows a later sequence through, not a partial pull's local cursor.
        assertEquals(listOf(PermissionOperation.REVOKE_RESOURCE), transport.pushes.last().map { it.record.operation })
    }

    @Test
    fun anExactRevokeOfTheUserIsSentToAControlPlaneThatDeclaredTheOperation() {
        val change = exactRevoke(revision = 1, subject = "mcp__x__y")
        policy.changes += change
        transport.pullAnswer = PermissionSyncAnswer.Ok(pullResponse(revision = 0, exactResourceRevoke = true))
        val client = client()

        client.runRound()

        assertEquals(1, transport.pushes.size)
        val submission = transport.pushes.first().first()
        assertEquals(PermissionOperation.REVOKE_RESOURCE, submission.record.operation)
        assertEquals(listOf("mcp__x__y"), submission.record.resourceScope)
        assertEquals(identityOfExact(change), submission.record.changeId)
    }

    @Test
    fun anExactRevokeIsNeverSentToAControlPlaneThatDidNotDeclareTheOperation() {
        policy.changes += exactRevoke(revision = 1, subject = "mcp__x__y")
        val client = client()

        client.runRound()

        // A control plane of an earlier build ignores the query and declares nothing: the
        // change waits in the durable queue of this device and is not lost.
        assertTrue(transport.pushes.isEmpty())
        assertEquals(1, store.pending().size)
        assertEquals(PermissionSyncClient.CODE_EXACT_REVOKE_UNSUPPORTED, client.state().code)
        assertFalse(store.exactResourceRevokeSupported())
    }

    @Test
    fun anExactRevokeTheControlPlaneCannotReadStaysInTheQueue() {
        val change = exactRevoke(revision = 1, subject = "mcp__x__y")
        policy.changes += change
        transport.pullAnswer = PermissionSyncAnswer.Ok(pullResponse(revision = 0, exactResourceRevoke = true))
        transport.pushAnswer = PermissionSyncAnswer.Ok(
            listOf(outcome(identityOfExact(change), PermissionSyncStatus.REJECTED, PermissionOutcomeCode.INVALID_RECORD)),
        )
        val client = client()

        client.runRound()

        assertEquals(1, store.pending().size)
        assertEquals(PermissionSyncClient.CODE_EXACT_REVOKE_UNSUPPORTED, client.state().code)
        assertFalse(store.exactResourceRevokeSupported())
    }

    @Test
    fun thePrefixBeforeAnExactRevokeIsStillSentToAControlPlaneThatDoesNotDeclareIt() {
        policy.changes += change(revision = 1, subject = "mcp__x__y")
        policy.changes += exactRevoke(revision = 2, subject = "mcp__x__y")
        val client = client()

        client.runRound()

        // The numbering of this device never gets a hole: the change before the exact revoke
        // goes out, and the exact revoke itself waits.
        assertEquals(1, transport.pushes.size)
        assertEquals(1, transport.pushes.first().size)
        assertEquals(PermissionOperation.EXPAND, transport.pushes.first().first().record.operation)
        assertEquals(1, store.pending().count { it.record.operation == PermissionOperation.REVOKE_RESOURCE })
    }

    // ---------------------------------------------------------------- helpers

    /** The store of the sync, in a directory of the test. */
    private val store: PermissionSyncStore by lazy {
        PermissionSyncStore(folder.newFolder("partition-${counter++}"))
    }

    /** The client of the sync, with the script of the test. */
    private fun client(): PermissionSyncClient = PermissionSyncClient(
        config = NodeConnectionConfig(
            endpoint = "https://node.example.test",
            nodeId = "node-a",
            credential = "phone-credential",
        ),
        store = store,
        transport = transport,
        policy = policy,
        worker = worker,
        partition = PermissionSyncStore.partition("https://node.example.test", "node-a"),
    )

    /** One change of the policy of the account of this device. */
    private fun change(
        revision: Long,
        sessionId: String = "worker-1",
        subject: String? = "mcp__x__y",
        effect: PolicyEffect = PolicyEffect.ALLOW,
    ): PolicyChange = PolicyChange.create(
        scope = account,
        request = PolicyChangeRequest(
            session = PolicySessionKey.canonical(sessionId),
            capability = PolicyCapability.TOOL,
            subject = subject,
            effect = effect,
            note = "",
            origin = PolicyChange.ORIGIN_TRUSTED_UI,
            syncBaseRevision = 0L,
        ),
        revision = revision,
        createdAt = "2026-01-01T00:00:00.000Z",
        origin = PolicyChange.ORIGIN_TRUSTED_UI,
    )

    /** One change of the user who took one exact resource back on the private screen. */
    private fun exactRevoke(
        revision: Long,
        sessionId: String = "worker-1",
        subject: String,
    ): PolicyChange = PolicyChange.create(
        scope = account,
        request = PolicyChangeRequest(
            session = PolicySessionKey.canonical(sessionId),
            capability = PolicyCapability.TOOL,
            subject = subject,
            effect = PolicyEffect.DENY,
            note = "",
            origin = PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE,
            syncBaseRevision = 0L,
        ),
        revision = revision,
        createdAt = "2026-01-01T00:00:00.000Z",
        origin = PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE,
    )

    /**
     * The identity the capture gives to a change of the policy.
     *
     * The identity is derived, so the check knows it before the round runs.
     */
    private fun identityOf(change: PolicyChange): String = capture.identityOf(
        policyChangeId = change.changeId,
        chainKey = "canonical:${change.sessionId}|tool",
        operation = PermissionOperation.EXPAND,
        resourceScope = listOf(change.subject.orEmpty()),
    )

    /** The identity the capture gives to the subtraction of one exact resource. */
    private fun identityOfExact(change: PolicyChange): String = capture.identityOf(
        policyChangeId = change.changeId,
        chainKey = "canonical:${change.sessionId}|tool",
        operation = PermissionOperation.REVOKE_RESOURCE,
        resourceScope = listOf(change.subject.orEmpty()),
    )

    /** The answer of the control plane to one change. */
    private fun outcome(
        changeId: String,
        status: PermissionSyncStatus,
        code: PermissionOutcomeCode,
    ): PermissionChangeOutcome = PermissionChangeOutcome(
        changeId = changeId,
        status = status,
        code = code,
        retryable = status == PermissionSyncStatus.PENDING_RETRY,
        revision = if (code == PermissionOutcomeCode.APPLIED) 11L else null,
    )

    /** The answer of a pull, with the parts a check cares about. */
    private fun pullResponse(
        revision: Long,
        changes: List<PermissionPullChange> = emptyList(),
        conflicts: List<PermissionConflictView> = emptyList(),
        confirmed: List<String> = emptyList(),
        exactResourceRevoke: Boolean = false,
        scopes: List<PermissionScopeView> = emptyList(),
    ): PermissionPullResponse = PermissionPullResponse(
        installationEpoch = "install-one",
        lastDeviceSeq = 0L,
        revision = revision,
        after = 0L,
        scopes = scopes,
        changes = changes,
        conflicts = conflicts,
        confirmedChangeIds = confirmed,
        gap = false,
        exactResourceRevoke = exactResourceRevoke,
    )

    /** The whole state of the store, so the absence of a secret can be checked. */
    private fun storeText(): String {
        val text = StringBuilder()
        for (file in folder.root.walkTopDown()) {
            if (!file.isFile) continue
            text.append(file.readText())
        }
        return text.toString()
    }

    /** The transport of the test: it answers what the check scripts. */
    private class ScriptedTransport : PermissionSyncTransport {
        /** The pulls the client made. */
        val pulls = ArrayList<PullCall>()

        /** The batches the client sent. */
        val pushes = ArrayList<List<PermissionSyncSubmission>>()

        /** The answer of the next pull. */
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

        /** The answer of the next push. */
        var pushAnswer: PermissionSyncAnswer<List<PermissionChangeOutcome>> = PermissionSyncAnswer.Ok(emptyList())

        override fun pull(
            nodeId: String,
            epoch: String,
            after: Long,
            knownChangeIds: List<String>,
        ): PermissionSyncAnswer<PermissionPullResponse> {
            pulls += PullCall(nodeId, epoch, after, knownChangeIds)
            val answer = pullAnswer
            return if (answer is PermissionSyncAnswer.Ok) {
                PermissionSyncAnswer.Ok(answer.value.copy(installationEpoch = epoch, after = after))
            } else answer
        }

        override fun push(
            nodeId: String,
            submissions: List<PermissionSyncSubmission>,
        ): PermissionSyncAnswer<List<PermissionChangeOutcome>> {
            pushes += submissions
            return pushAnswer
        }

        /** One pull the client made. */
        data class PullCall(
            val nodeId: String,
            val epoch: String,
            val after: Long,
            val known: List<String>,
        )
    }

    /** The policy of the test: it holds the changes of the user and the revocations. */
    private class FakePolicy : PermissionSyncPolicy {
        /** The changes of the user. */
        val changes = ArrayList<PolicyChange>()

        /** The revocations the control plane caused. */
        val revocations = ArrayList<Revocation>()

        override fun changes(): List<PolicyChange> = changes.toList()

        override fun decidingChange(
            session: PolicySessionKey,
            capability: PolicyCapability,
            subject: String?,
        ): PolicyChange? {
            val candidates = changes.filter {
                it.sessionId == session.sessionId &&
                    it.capability == capability &&
                    (it.subject == null || it.subject == subject)
            }
            return candidates.maxWithOrNull(compareBy({ it.revision }, { it.changeId }))
        }

        override fun allowedSubjects(session: PolicySessionKey, capability: PolicyCapability): List<String> {
            val subjects = LinkedHashSet<String>()
            for (change in changes) {
                if (change.sessionId != session.sessionId) continue
                if (change.capability != capability) continue
                val subject = change.subject ?: continue
                val deciding = decidingChange(session, capability, subject)
                if (deciding != null && deciding.effect == PolicyEffect.ALLOW) subjects += subject
            }
            return subjects.toList()
        }

        var termWriteBlocked: String? = null

        override fun limitExpiryByControlPlane(session: PolicySessionKey, capability: PolicyCapability,
            term: PolicyTermLimit, subject: String?): PolicyTermLimitOutcome =
            if (subject != null && subject == termWriteBlocked) {
                PolicyTermLimitOutcome.Refused(PolicyTermLimitRefusal.STORE_UNWRITABLE)
            } else PolicyTermLimitOutcome.Unchanged

        override fun revokeByControlPlane(
            session: PolicySessionKey,
            capability: PolicyCapability,
            subject: String?,
        ): Boolean {
            revocations += Revocation(session, capability, subject)
            return true
        }

        /** One revocation of the control plane. */
        data class Revocation(
            val session: PolicySessionKey,
            val capability: PolicyCapability,
            val subject: String?,
        )
    }

    /** The work of the test: it holds the sessions of this device. */
    private class FakeWorker : PermissionSyncWorker {
        /** The sessions this device really runs. */
        val owned = LinkedHashSet<String>()

        /** The sessions whose turn was interrupted. */
        val interrupted = ArrayList<String>()

        override fun owns(sessionId: String): Boolean = owned.contains(sessionId)

        override fun interrupt(sessionId: String): Boolean {
            interrupted += sessionId
            return true
        }
    }

    companion object {
        /** The number of the directories of the test. */
        private var counter = 0
    }
}
