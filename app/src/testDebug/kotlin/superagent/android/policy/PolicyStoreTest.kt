package superagent.android.policy

import java.io.File
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The policy store of this device, checked without a device.
 *
 * The store keeps the changes of one scope on the disk of the app, it decides by the rules and
 * it fails closed. The checks read the real file of the store, so the durability of a revoke
 * and the isolation of two scopes are checked on the disk and not in a variable.
 */
class PolicyStoreTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    private val localScope = PolicyAppScope.local()
    private val accountScope = PolicyAppScope.account("https://node.example.ts.net", "node-a")
    private val otherAccountScope = PolicyAppScope.account("https://node.example.ts.net", "node-b")

    @Test
    fun nothingIsGrantedByDefault() {
        val store = openStore(localScope)

        val decision = store.decide(PolicySessionKey.local("task-a"), PolicyCapability.LOCAL_TOOL, "mcp__x__y")

        assertFalse(decision.allowed)
        assertEquals(PolicyReason.DENY_BY_DEFAULT, decision.reason)
    }

    @Test
    fun aGrantReachesOnlyTheSessionItNames() {
        val store = openStore(localScope)
        val granted = PolicySessionKey.local("task-a")
        val other = PolicySessionKey.local("task-b")

        store.policyOperator().allow(granted, PolicyCapability.LOCAL_TOOL, "mcp__x__y")

        assertTrue(store.decide(granted, PolicyCapability.LOCAL_TOOL, "mcp__x__y").allowed)
        assertFalse(store.decide(other, PolicyCapability.LOCAL_TOOL, "mcp__x__y").allowed)
    }

    @Test
    fun aGrantReachesOnlyTheToolItNames() {
        val store = openStore(localScope)
        val session = PolicySessionKey.local("task-a")

        store.policyOperator().allow(session, PolicyCapability.LOCAL_TOOL, "mcp__one__tool")

        assertTrue(store.decide(session, PolicyCapability.LOCAL_TOOL, "mcp__one__tool").allowed)
        assertFalse(store.decide(session, PolicyCapability.LOCAL_TOOL, "mcp__two__tool").allowed)
    }

    @Test
    fun aRevokeStopsTheNextCallRightAway() {
        val store = openStore(localScope)
        val session = PolicySessionKey.local("task-a")
        store.policyOperator().allow(session, PolicyCapability.LOCAL_TOOL, "mcp__x__y")
        assertTrue(store.decide(session, PolicyCapability.LOCAL_TOOL, "mcp__x__y").allowed)

        store.policyOperator().revoke(session, PolicyCapability.LOCAL_TOOL, "mcp__x__y")

        assertFalse(store.decide(session, PolicyCapability.LOCAL_TOOL, "mcp__x__y").allowed)
    }

    @Test
    fun aRevokeOfTheUserBeatsThePolicyOfTheControlPlane() {
        val store = PolicyStore(
            scope = accountScope,
            log = FilePolicyChangeLog(fileOf(accountScope)),
            canonical = CanonicalPolicyProvider { _, _, _ ->
                PolicyDecision.allowed(PolicyReason.CANONICAL_POLICY, PolicySource.CANONICAL_POLICY)
            },
        )
        val session = PolicySessionKey.canonical("session-a")

        assertTrue(store.decide(session, PolicyCapability.PHONE_USE, "token").allowed)

        store.policyOperator().revoke(session, PolicyCapability.SESSION)

        val decision = store.decide(session, PolicyCapability.PHONE_USE, "token")
        assertFalse(decision.allowed)
        assertEquals(PolicyReason.LOCAL_REVOKE, decision.reason)
    }

    @Test
    fun aRevokeSurvivesTheRestartOfTheApp() {
        val file = fileOf(localScope)
        val session = PolicySessionKey.local("task-a")

        val first = PolicyStore(localScope, FilePolicyChangeLog(file))
        first.policyOperator().allow(session, PolicyCapability.LOCAL_TOOL, "mcp__x__y")
        first.policyOperator().revoke(session, PolicyCapability.LOCAL_TOOL, "mcp__x__y")

        // The store is opened again, so the truth comes from the disk and not from the memory
        // of the process that wrote it.
        val second = PolicyStore(localScope, FilePolicyChangeLog(file))

        assertFalse(second.decide(session, PolicyCapability.LOCAL_TOOL, "mcp__x__y").allowed)
    }

    @Test
    fun theChangesOfTwoScopesNeverMeet() {
        val session = PolicySessionKey.canonical("session-a")
        val mine = PolicyStore(accountScope, FilePolicyChangeLog(fileOf(accountScope)))
        val foreign = PolicyStore(otherAccountScope, FilePolicyChangeLog(fileOf(otherAccountScope)))

        mine.policyOperator().revoke(session, PolicyCapability.SESSION)

        assertFalse(mine.decide(session, PolicyCapability.PHONE_USE, "token").allowed)
        // The other account has a store of its own, so the revoke of this one is not in it.
        val foreignDecision = foreign.decide(session, PolicyCapability.PHONE_USE, "token")
        assertFalse(foreignDecision.allowed)
        assertEquals(PolicyReason.DENY_BY_DEFAULT, foreignDecision.reason)
    }

    @Test
    fun theChangesCarryAStableIdentityAndARisingRevision() {
        val store = openStore(localScope)
        val session = PolicySessionKey.local("task-a")

        val first = store.policyOperator().allow(session, PolicyCapability.LOCAL_TOOL, "mcp__x__y")
        val second = store.policyOperator().revoke(session, PolicyCapability.LOCAL_TOOL, "mcp__x__y")

        assertTrue(first is PolicyWriteResult.Recorded)
        assertTrue(second is PolicyWriteResult.Recorded)
        val one = (first as PolicyWriteResult.Recorded).change
        val two = (second as PolicyWriteResult.Recorded).change

        assertEquals(1L, one.revision)
        assertEquals(2L, two.revision)
        assertNotEquals(one.changeId, two.changeId)
        assertTrue(PolicyChange.isIdentity(one.changeId))

        // The identity of a change is derived from its values, so the change that was written
        // keeps its identity when it is read back from the disk.
        val stored = store.readChanges()
        assertEquals(2, stored.size)
        assertEquals(one.changeId, stored[0].changeId)
        assertEquals(two.changeId, stored[1].changeId)
        assertEquals(one, stored[0])
    }

    @Test
    fun thePendingChangesAreTheChangesThatWaitForTheControlPlane() {
        val store = openStore(localScope)
        val session = PolicySessionKey.local("task-a")

        store.policyOperator().allow(session, PolicyCapability.LOCAL_TOOL, "mcp__x__y")
        store.policyOperator().revoke(session, PolicyCapability.LOCAL_TOOL, "mcp__x__y")

        val pending = store.pendingChanges()

        assertEquals(2, pending.size)
        assertEquals(1L, pending[0].revision)
        assertEquals(2L, pending[1].revision)
        // A change carries no secret: it names a session, a capability and an effect.
        assertTrue(pending.all { it.note.length <= PolicyChange.MAX_NOTE_LENGTH })
    }

    @Test
    fun theBlanketOfASessionIsNeverGranted() {
        val store = openStore(localScope)
        val session = PolicySessionKey.local("task-a")

        val result = store.policyOperator().allow(session, PolicyCapability.SESSION)

        assertTrue(result is PolicyWriteResult.Refused)
        assertEquals(PolicyWriteRefusal.BLANKET_ALLOW_REFUSED, (result as PolicyWriteResult.Refused).reason)
        assertTrue(store.pendingChanges().isEmpty())
    }

    @Test
    fun aDamagedStoreDeniesEverything() {
        val file = fileOf(localScope)
        file.parentFile?.mkdirs()
        file.writeText("{\"changeId\":\"broken\"}\n", StandardCharsets.UTF_8)
        val store = PolicyStore(localScope, FilePolicyChangeLog(file))

        val decision = store.decide(PolicySessionKey.local("task-a"), PolicyCapability.LOCAL_TOOL, "mcp__x__y")

        assertFalse(decision.allowed)
        assertEquals(PolicyReason.STORE_UNREADABLE, decision.reason)
    }

    @Test
    fun aChangeOfAnotherScopeIsNeverReadAsAChangeOfThisOne() {
        val file = fileOf(localScope)
        file.parentFile?.mkdirs()
        val foreign = PolicyChange.create(
            scope = otherAccountScope,
            request = PolicyChangeRequest(
                session = PolicySessionKey.local("task-a"),
                capability = PolicyCapability.LOCAL_TOOL,
                subject = "mcp__x__y",
                effect = PolicyEffect.DENY,
            ),
            revision = 1L,
            createdAt = "2026-01-01T00:00:00.000Z",
        )
        file.writeText(foreign.toJsonLine() + "\n", StandardCharsets.UTF_8)
        val store = PolicyStore(localScope, FilePolicyChangeLog(file))

        val decision = store.decide(PolicySessionKey.local("task-a"), PolicyCapability.LOCAL_TOOL, "mcp__x__y")

        assertFalse(decision.allowed)
        assertEquals(PolicyReason.STORE_UNREADABLE, decision.reason)
    }

    @Test
    fun aWriteThatWasCutOffIsNeverReadAsADecision() {
        val file = fileOf(localScope)
        val store = PolicyStore(localScope, FilePolicyChangeLog(file))
        val session = PolicySessionKey.local("task-a")
        store.policyOperator().revoke(session, PolicyCapability.LOCAL_TOOL, "mcp__x__y")
        assertFalse(store.decide(session, PolicyCapability.LOCAL_TOOL, "mcp__x__y").allowed)

        // The process died while the next change was written. The half written line is not a
        // change, so it is dropped and the change that was written before it still holds.
        val text = file.readText(StandardCharsets.UTF_8)
        file.writeText(text + "{\"changeId\":\"chg-half", StandardCharsets.UTF_8)

        val reopened = PolicyStore(localScope, FilePolicyChangeLog(file))

        assertFalse(reopened.decide(session, PolicyCapability.LOCAL_TOOL, "mcp__x__y").allowed)
        assertEquals(1, reopened.pendingChanges().size)
    }

    @Test
    fun theEffectivePolicyNamesEveryCapabilityOfTheSession() {
        val store = openStore(localScope)
        val session = PolicySessionKey.local("task-a")
        store.policyOperator().allow(session, PolicyCapability.LOCAL_TOOL, "mcp__x__y")

        val snapshot = store.effectivePolicy(session)

        assertEquals(session, snapshot.session)
        assertEquals(localScope, snapshot.scope)
        assertTrue(snapshot.entries.any { it.capability == PolicyCapability.LOCAL_TOOL && it.subject == "mcp__x__y" })
        assertTrue(snapshot.entries.any { it.capability == PolicyCapability.PHONE_USE && it.subject == null })
        assertTrue(snapshot.decision(PolicyCapability.LOCAL_TOOL, "mcp__x__y").allowed)
        assertFalse(snapshot.decision(PolicyCapability.PHONE_USE).allowed)
    }

    @Test
    fun theStoreKnowsTheSessionsItHasChangesOf() {
        val store = openStore(localScope)
        store.policyOperator().allow(PolicySessionKey.local("task-a"), PolicyCapability.LOCAL_TOOL, "mcp__x__y")
        store.policyOperator().allow(PolicySessionKey.local("task-b"), PolicyCapability.LOCAL_TOOL, "mcp__x__y")

        val sessions = store.knownSessions()

        assertEquals(2, sessions.size)
        assertTrue(sessions.contains(PolicySessionKey.local("task-a")))
        assertTrue(sessions.contains(PolicySessionKey.local("task-b")))
    }

    @Test
    fun theLocalRevokeOfTheSessionIsVisibleToTheRuntime() {
        val store = openStore(accountScope)
        val session = PolicySessionKey.canonical("session-a")

        // A session that was never touched holds no override of this device.
        assertNull(store.localOverride(session))

        store.policyOperator().revoke(session, PolicyCapability.SESSION)

        val override = store.localOverride(session)
        assertNotNull(override)
        assertEquals(PolicyEffect.DENY, override?.effect)
        assertEquals(PolicyAuthority.LOCAL, override?.authority)
    }

    @Test
    fun theLocalOverrideOfOneSessionIsNeverTheOverrideOfAnotherOne() {
        val store = openStore(accountScope)
        store.policyOperator().revoke(PolicySessionKey.canonical("session-a"), PolicyCapability.SESSION)

        assertNotNull(store.localOverride(PolicySessionKey.canonical("session-a")))
        assertNull(store.localOverride(PolicySessionKey.canonical("session-b")))
    }

    // ---------------------------------------------------------------- helpers

    /** A store of one scope that lives on the disk. */
    private fun openStore(scope: PolicyAppScope): PolicyStore = PolicyStore(scope, FilePolicyChangeLog(fileOf(scope)))

    /** The file of the changes of one scope. */
    private fun fileOf(scope: PolicyAppScope): File =
        folder.root.toPath().resolve(scope.digest).resolve(PolicyStore.CHANGES_FILE_NAME).toFile()
}
