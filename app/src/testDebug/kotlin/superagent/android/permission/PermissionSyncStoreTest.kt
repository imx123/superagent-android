package superagent.android.permission

import java.io.File
import java.nio.charset.StandardCharsets
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * The durable state of the permission sync, checked on the disk.
 *
 * The checks read the real files of the store, so the durability of a change that waits to be
 * sent, the epoch of the installation and the absence of a secret in the state are checked on
 * the disk and not in a variable.
 */
class PermissionSyncStoreTest {

    @get:Rule
    val folder: TemporaryFolder = TemporaryFolder()

    @Test
    fun theEpochOfTheInstallationIsCreatedOnceAndNeverChanges() {
        val directory = folder.newFolder("partition")
        val store = PermissionSyncStore(directory)

        val epoch = store.installationEpoch()

        assertTrue(epoch.isNotBlank())
        // The store is opened again, so the epoch comes from the disk.
        val reopened = PermissionSyncStore(directory)
        assertEquals(epoch, reopened.installationEpoch())
        assertNotEquals(epoch, PermissionSyncStore(folder.newFolder("other")).installationEpoch())
    }

    @Test
    fun aChangeThatWaitsToBeSentSurvivesTheRestartOfTheApp() {
        val directory = folder.newFolder("partition")
        val store = PermissionSyncStore(directory)

        store.enqueue(pending(changeId = "psc-one", deviceSeq = 1))

        val reopened = PermissionSyncStore(directory)
        val pending = reopened.pending()
        assertEquals(1, pending.size)
        assertEquals("psc-one", pending.first().changeId)
        assertEquals(1L, pending.first().deviceSeq)
        assertEquals("canonical:worker-1|tool", pending.first().chainKey)
        assertEquals("psc-one", pending.first().record.changeId)
    }

    @Test
    fun aChangeIsNeverWrittenTwice() {
        val store = PermissionSyncStore(folder.newFolder("partition"))

        assertTrue(store.enqueue(pending(changeId = "psc-one", deviceSeq = 1)))
        assertFalse(store.enqueue(pending(changeId = "psc-one", deviceSeq = 2)))

        assertEquals(1, store.pending().size)
        // The number of the change that is in the queue does not change.
        assertEquals(1L, store.pending().first().deviceSeq)
    }

    @Test
    fun theNumberOfTheDeviceOnlyMovesForward() {
        val store = PermissionSyncStore(folder.newFolder("partition"))

        store.enqueue(pending(changeId = "psc-one", deviceSeq = 4))

        assertEquals(4L, store.lastDeviceSeq())
        // A change that leaves the queue does not make the number go back.
        store.remove("psc-one")
        assertEquals(4L, store.lastDeviceSeq())
        // The number the control plane knows may be higher, and then the number of this
        // device moves above it.
        store.observeDeviceSeq(9)
        assertEquals(9L, store.lastDeviceSeq())
    }

    @Test
    fun theCursorsOnlyMoveForward() {
        val store = PermissionSyncStore(folder.newFolder("partition"))

        store.advancePullCursor(7)
        store.advancePolicyCursor(3)

        assertEquals(7L, store.pullCursor())
        assertEquals(3L, store.policyCursor())
        // An answer that is older than what this device knows never rolls a cursor back.
        store.advancePullCursor(2)
        store.advancePolicyCursor(1)
        assertEquals(7L, store.pullCursor())
        assertEquals(3L, store.policyCursor())
    }

    @Test
    fun theStateHoldsNoSecretAndNoTextOfTheUser() {
        val directory = folder.newFolder("partition")
        val store = PermissionSyncStore(directory)
        store.enqueue(pending(changeId = "psc-one", deviceSeq = 1))

        val texts = ArrayList<String>()
        for (file in filesOf(directory)) {
            texts += file.readText(StandardCharsets.UTF_8)
        }
        val state = texts.joinToString(separator = "\n")

        assertFalse(state.contains("phone-credential"))
        assertFalse(state.contains("signature"))
        assertFalse(state.contains("the user wrote something"))
        // The change itself is on the disk, because the change is the fact that waits.
        assertTrue(state.contains("psc-one"))
    }

    @Test
    fun theStateOfAnEarlierBuildOpensSafely() {
        val directory = folder.newFolder("partition")
        // A file of an earlier build: the epoch is there, the cursors are not.
        File(directory, PermissionSyncStore.STATE_FILE_NAME).writeText(
            "{\"epoch\":\"install-one\"}",
            StandardCharsets.UTF_8,
        )

        val store = PermissionSyncStore(directory)

        assertEquals("install-one", store.installationEpoch())
        assertEquals(0L, store.pullCursor())
        assertEquals(0L, store.policyCursor())
        assertEquals(0L, store.lastDeviceSeq())
        assertTrue(store.pending().isEmpty())
        assertTrue(store.scopeViews().isEmpty())
        assertTrue(store.conflicts().isEmpty())
        assertTrue(store.chains().isEmpty())
    }

    @Test
    fun theChainOfAnObjectRemembersTheChangeThatWasMadeLast() {
        val store = PermissionSyncStore(folder.newFolder("partition"))

        store.enqueue(pending(changeId = "psc-one", deviceSeq = 1, chainKey = "canonical:worker-1|tool"))
        store.remove("psc-one")

        // The chain outlives the change that left the queue, so the next change of the same
        // object names it as the change it follows.
        assertEquals(mapOf("canonical:worker-1|tool" to "psc-one"), store.chains())
    }

    @Test
    fun theStateOfThePermissionObjectsAndTheConflictsAreRemembered() {
        val directory = folder.newFolder("partition")
        val store = PermissionSyncStore(directory)

        store.putScopeViews(
            listOf(
                PermissionScopeView(
                    scopeKey = "canonical:worker-1",
                    scope = PermissionScope.Canonical("worker-1"),
                    revision = 9,
                    effective = listOf(PermissionGrant(capability = "tool", resourceScope = listOf("mcp__x__y"))),
                ),
            ),
        )
        store.putConflicts(
            listOf(
                PermissionConflictView(
                    conflictId = "permission-conflict-1",
                    scopeKey = "canonical:worker-1",
                    revision = 9,
                    effective = emptyList(),
                ),
            ),
        )

        val reopened = PermissionSyncStore(directory)
        assertEquals(1, reopened.scopeViews().size)
        assertEquals("canonical:worker-1", reopened.scopeViews().first().scopeKey)
        assertEquals(listOf("mcp__x__y"), reopened.scopeViews().first().effective.first().resourceScope)
        assertEquals(1, reopened.conflicts().size)
        assertEquals("permission-conflict-1", reopened.conflicts().first().conflictId)
    }

    @Test
    fun twoAccountsOfTwoDeploymentsNeverShareAState() {
        val first = PermissionSyncStore.partition("https://one.example.test", "node-a")
        val second = PermissionSyncStore.partition("https://one.example.test", "node-b")
        val third = PermissionSyncStore.partition("https://two.example.test", "node-a")

        assertNotEquals(first, second)
        assertNotEquals(first, third)
        assertEquals(first, PermissionSyncStore.partition("https://one.example.test", "node-a"))
    }

    // ---------------------------------------------------------------- helpers

    /** One change that waits to be sent. */
    private fun pending(
        changeId: String,
        deviceSeq: Long,
        chainKey: String = "canonical:worker-1|tool",
    ): PermissionSyncPending = PermissionSyncPending(
        record = PermissionSyncFixture.RECORD.copy(changeId = changeId, deviceSeq = deviceSeq),
        deviceSeq = deviceSeq,
        chainKey = chainKey,
        policyChangeId = "chg-00000000000000000000000000000001",
        policyRevision = 12L,
    )

    /** Every file of the store, so the whole state can be read at once. */
    private fun filesOf(directory: File): List<File> {
        val files = ArrayList<File>()
        for (file in directory.listFiles() ?: emptyArray()) {
            if (file.isDirectory) {
                files += filesOf(file)
            } else if (file.isFile) {
                files += file
            }
        }
        return files
    }
}
