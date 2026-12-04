package superagent.android.policy

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import superagent.android.permission.PermissionChangeRecord
import superagent.android.permission.PermissionClaimedStatus
import superagent.android.permission.PermissionConflictView
import superagent.android.permission.PermissionEvidenceType
import superagent.android.permission.PermissionGrant
import superagent.android.permission.PermissionOperation
import superagent.android.permission.PermissionScope
import superagent.android.permission.PermissionScopeView
import superagent.android.permission.PermissionSyncPending
import superagent.android.permission.PermissionSyncStore

/**
 * The read only view of the sync of an account, checked on the real durable state.
 *
 * The checks read the real files of the permission sync, so what the screen shows is what the
 * device really holds. The view is allowed to say what it knows and has to say that it does not
 * know the rest: nothing here may turn a change that was never read, never queued, blocked or
 * left the queue into a change that was synced.
 */
class PolicyManagementSyncTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    private val accountScope = PolicyAppScope.account("https://node.example.ts.net", "node-a")
    private val session = PolicySessionKey.canonical("worker-1")

    private fun change(
        revision: Long,
        effect: PolicyEffect = PolicyEffect.ALLOW,
        capability: PolicyCapability = PolicyCapability.PHONE_USE,
        subject: String? = "com.example.one",
        origin: String = PolicyChange.ORIGIN_TRUSTED_UI,
        syncBaseRevision: Long? = 4L,
    ): PolicyChange = PolicyChange.create(
        scope = accountScope,
        request = PolicyChangeRequest(
            session = session,
            capability = capability,
            subject = subject,
            effect = effect,
            authority = PolicyAuthority.LOCAL,
            note = "",
            origin = origin,
            syncBaseRevision = syncBaseRevision,
        ),
        revision = revision,
        createdAt = "2026-01-01T00:00:00.000Z",
        origin = origin,
    )

    private fun pending(
        changeId: String,
        deviceSeq: Long,
        policyChangeId: String,
        policyRevision: Long,
        operation: PermissionOperation = PermissionOperation.NARROW,
        resourceScope: List<String> = listOf("com.example.two"),
    ) =
        PermissionSyncPending(
            record = PermissionChangeRecord(
                schemaVersion = 1,
                changeId = changeId,
                originDeviceId = "phone",
                installationEpoch = "install-one",
                deviceSeq = deviceSeq,
                baseRevision = 4L,
                previousChangeId = null,
                operation = operation,
                scope = PermissionScope.Canonical(session.sessionId),
                capability = PolicyCapability.PHONE_USE.wire,
                resourceScope = resourceScope,
                userActionEvidence = PermissionEvidenceType.UI_INTERACTION_SESSION,
                createdAt = "2026-01-01T00:00:00.000Z",
                syncStatus = PermissionClaimedStatus.APPLIED_LOCAL_PENDING_SYNC,
            ),
            deviceSeq = deviceSeq,
            chainKey = "canonical:" + session.sessionId + "|" + PolicyCapability.PHONE_USE.wire,
            policyChangeId = policyChangeId,
            policyRevision = policyRevision,
        )

    @Test
    fun anAccountThatNeverSyncedShowsNothingAndNoPretence() {
        val store = PermissionSyncStore(folder.newFolder("partition"))

        val view = PolicyManagementSync.view(emptyList(), store.readOnlySnapshot())

        assertTrue(view.readable)
        assertEquals(0, view.unprocessedTotal)
        assertEquals(0, view.outboxTotal)
        assertEquals(0, view.settledTotal)
        assertEquals(0, view.scopesTotal)
        assertEquals(0, view.conflictsTotal)
    }

    @Test
    fun aChangeAboveTheCursorIsNotReadYetAndIsNeverCalledSynced() {
        val store = PermissionSyncStore(folder.newFolder("partition"))
        store.advancePolicyCursor(5L)

        val view = PolicyManagementSync.view(listOf(change(revision = 7L)), store.readOnlySnapshot())

        assertEquals(1, view.unprocessedTotal)
        assertEquals(PolicySyncStanding.UNPROCESSED, view.unprocessed.single().standing)
        assertEquals(0, view.outboxTotal)
        assertEquals(0, view.settledTotal)
    }

    @Test
    fun aChangeInTheDurableQueueWaitsForTheControlPlane() {
        val store = PermissionSyncStore(folder.newFolder("partition"))
        val local = change(revision = 7L)
        store.advancePolicyCursor(9L)
        store.enqueue(pending("psc-one", 1L, local.changeId, local.revision))

        val view = PolicyManagementSync.view(listOf(local), store.readOnlySnapshot())

        assertEquals(1, view.outboxTotal)
        val line = view.outbox.single()
        assertEquals(PolicySyncStanding.OUTBOX, line.standing)
        assertEquals("psc-one", line.outboxChangeId)
        assertEquals(session.sessionId, line.sessionId)
        assertEquals(PolicyCapability.PHONE_USE.wire, line.capability)
        assertEquals(PermissionOperation.NARROW.wire, line.effect)
        // The change is in the queue, so it is not counted a second time as unread or as left.
        assertEquals(0, view.unprocessedTotal)
        assertEquals(0, view.settledTotal)
    }

    @Test
    fun aChangeThatTheSyncNeverCarriesIsNotCalledSyncedEither() {
        val store = PermissionSyncStore(folder.newFolder("partition"))
        store.advancePolicyCursor(9L)
        val noBase = change(revision = 10L, syncBaseRevision = null)
        val otherOrigin = change(revision = 4L, origin = PolicyChange.ORIGIN_LOCAL_OPERATOR)
        val blanket = change(revision = 5L, effect = PolicyEffect.ALLOW, capability = PolicyCapability.SESSION, subject = null)

        val view = PolicyManagementSync.view(listOf(noBase, otherOrigin, blanket), store.readOnlySnapshot())

        assertEquals(2, view.settledTotal)
        val details = view.settled.map { it.detail }.toSet()
        assertTrue(details.contains("no-causal-base"))
        assertTrue(details.contains("not-a-revoke"))
        for (line in view.settled) {
            assertEquals(PolicySyncStanding.NOT_CARRIED, line.standing)
        }
        // A change of another origin is history and is not read as a decision of the user.
        assertEquals(1, view.historyTotal)
    }

    @Test
    fun aChangeThatLeftTheQueueIsShownAsUnknownAndNotAsSynced() {
        val store = PermissionSyncStore(folder.newFolder("partition"))
        store.advancePolicyCursor(9L)

        val view = PolicyManagementSync.view(listOf(change(revision = 3L)), store.readOnlySnapshot())

        assertEquals(1, view.settledTotal)
        assertEquals(PolicySyncStanding.LEFT_THE_QUEUE, view.settled.single().standing)
    }

    @Test
    fun thePermissionObjectsOfTheControlPlaneShowTheExactSessionResourcesAndRevision() {
        val store = PermissionSyncStore(folder.newFolder("partition"))
        store.putScopeViews(
            listOf(
                PermissionScopeView(
                    scopeKey = "canonical:worker-1",
                    scope = PermissionScope.Canonical("worker-1"),
                    revision = 12L,
                    effective = listOf(
                        PermissionGrant(
                            capability = PolicyCapability.PHONE_USE.wire,
                            resourceScope = listOf("com.example.one", "com.example.two"),
                            expiry = "2026-02-01T00:00:00.000Z",
                        ),
                    ),
                    conflictId = null,
                ),
            ),
        )
        store.putConflicts(
            listOf(
                PermissionConflictView(
                    conflictId = "conflict-1",
                    scopeKey = "canonical:worker-1",
                    revision = 13L,
                    effective = listOf(
                        PermissionGrant(
                            capability = PolicyCapability.PHONE_USE.wire,
                            resourceScope = listOf("com.example.one"),
                        ),
                    ),
                    capability = null,
                ),
            ),
        )

        val view = PolicyManagementSync.view(emptyList(), store.readOnlySnapshot())

        assertEquals(1, view.scopesTotal)
        val scope = view.scopes.single()
        assertEquals("worker-1", scope.sessionId)
        assertEquals(12L, scope.revision)
        assertEquals(listOf("com.example.one", "com.example.two"), scope.grants.single().resources)
        assertEquals("2026-02-01T00:00:00.000Z", scope.grants.single().expiry)
        assertEquals(1, view.conflictsTotal)
        val conflict = view.conflicts.single()
        assertEquals("conflict-1", conflict.conflictId)
        assertEquals(13L, conflict.revision)
        // The conflict of this device names no branch and no capability, and none is invented.
        assertNull(conflict.capability)
    }

    @Test
    fun anExactRevokeInTheQueueShowsTheResourceToRemoveAndSaysItIsNotSynced() {
        val store = PermissionSyncStore(folder.newFolder("partition"))
        val local = change(
            revision = 7L,
            effect = PolicyEffect.DENY,
            origin = PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE,
        )
        store.advancePolicyCursor(9L)
        store.enqueue(
            pending(
                "psc-exact",
                1L,
                local.changeId,
                local.revision,
                operation = PermissionOperation.REVOKE_RESOURCE,
                resourceScope = listOf("com.example.one"),
            ),
        )

        // The control plane has not declared the operation: the line says that the change is
        // kept in the queue of this device and is not synced.
        val waiting = PolicyManagementSync.view(listOf(local), store.readOnlySnapshot()).outbox.single()
        assertEquals(PolicySyncStanding.OUTBOX, waiting.standing)
        assertTrue(waiting.removesResource)
        assertEquals(listOf("com.example.one"), waiting.resources)
        assertTrue(waiting.detail.contains("尚未声明支持精确撤销"))

        // A control plane that declared it still only means the change is waiting for a receipt.
        store.observeExactResourceRevoke(true)
        val sent = PolicyManagementSync.view(listOf(local), store.readOnlySnapshot()).outbox.single()
        assertTrue(sent.detail.contains("等待控制面签收"))
    }

    @Test
    fun anExactRevokeWithoutABaseOrOfTheWholeCapabilityIsShownAsLocalOnly() {
        val store = PermissionSyncStore(folder.newFolder("partition"))
        store.advancePolicyCursor(9L)
        val noBase = change(
            revision = 7L,
            effect = PolicyEffect.DENY,
            origin = PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE,
            syncBaseRevision = null,
        )
        val blanket = change(
            revision = 8L,
            effect = PolicyEffect.DENY,
            origin = PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE,
            subject = null,
        )

        val view = PolicyManagementSync.view(listOf(noBase, blanket), store.readOnlySnapshot())

        assertEquals(2, view.settledTotal)
        assertEquals(setOf("no-causal-base", "no-explicit-subject"), view.settled.map { it.detail }.toSet())
        for (line in view.settled) {
            assertEquals(PolicySyncStanding.NOT_CARRIED, line.standing)
            assertTrue(line.removesResource)
        }
    }

    @Test
    fun theListsAreCutAndTheTotalsAreTheRealOnes() {
        val store = PermissionSyncStore(folder.newFolder("partition"))
        val changes = (1..25).map { change(revision = it.toLong()) }

        val view = PolicyManagementSync.view(changes, store.readOnlySnapshot(), limit = 5)

        assertEquals(5, view.unprocessed.size)
        assertEquals(25, view.unprocessedTotal)
    }

    @Test
    fun aStateThatCannotBeReadIsUnknownAndNotEmpty() {
        val directory = folder.newFolder("partition")
        val store = PermissionSyncStore(directory)
        store.advancePolicyCursor(3L)
        File(directory, PermissionSyncStore.STATE_FILE_NAME).writeText("{")

        val view = PolicyManagementSync.view(listOf(change(revision = 7L)), store.readOnlySnapshot())

        assertFalse(view.readable)
        assertEquals(0, view.unprocessedTotal)
        assertEquals(0, view.outboxTotal)
        assertEquals(0, view.settledTotal)
    }

    @Test
    fun aQueueEntryThatCannotBeReadMakesTheWholeQueueUnknown() {
        val directory = folder.newFolder("partition")
        val store = PermissionSyncStore(directory)
        store.enqueue(pending("psc-one", 1L, "chg-x", 1L))
        File(directory, PermissionSyncStore.PENDING_DIRECTORY_NAME).resolve("psc-two.json").writeText("{")

        val snapshot = store.readOnlySnapshot()

        assertFalse(snapshot.readable)
        assertFalse(PolicyManagementSync.view(emptyList(), snapshot).readable)
        assertEquals(listOf("psc-one"), store.pending().map { it.changeId })
    }

    @Test
    fun aStateOfThePermissionObjectsThatCannotBeReadIsUnknown() {
        val directory = folder.newFolder("partition")
        val store = PermissionSyncStore(directory)
        File(directory, PermissionSyncStore.SCOPES_FILE_NAME).writeText("{\"scopes\":[")

        val snapshot = store.readOnlySnapshot()

        assertFalse(snapshot.readable)
    }
}
