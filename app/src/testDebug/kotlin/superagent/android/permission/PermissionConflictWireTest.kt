package superagent.android.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The sides of a conflict on the wire, checked without a device.
 *
 * The checks hold the wire to the rules the control plane writes with: both sides travel with every conflict, a side
 * that carries no real state is a side that may not be chosen, an answer whose sides cannot be read is refused as a
 * whole, and a file of an earlier build is read exactly as it was written.
 */
class PermissionConflictWireTest {

    @Test
    fun bothSidesTravelWithTheConflictAndTheirStateIsNotTheirOperand() {
        val answer = PermissionSyncWire.decodePull(pull(conflicts = conflictJson()))

        val conflict = answer?.conflicts?.single()
        assertEquals(2, conflict?.branches?.size)
        val desktop = conflict?.branches?.first { it.changeId == "desktop-change" }!!
        val phone = conflict?.branches?.first { it.changeId == "phone-change" }!!
        assertEquals(PermissionOperation.NARROW, desktop.operation)
        // The operand of the narrow is what it was given; the state of the side is the whole reach.
        assertEquals(listOf("mcp__x__y"), desktop.resourceScope)
        assertEquals(listOf("mcp__x__y"), desktop.effectiveAfter?.single()?.resourceScope)
        assertEquals(PermissionOperation.EXPAND, phone.operation)
        assertEquals(listOf("mcp__x__z"), phone.resourceScope)
        assertEquals(listOf("mcp__x__y", "mcp__x__z"), phone.effectiveAfter?.single()?.resourceScope)
        assertTrue(desktop.selectable)
        assertTrue(phone.selectable)
        assertEquals(listOf("desktop-change", "phone-change"), conflict.sortedBranchIds())
    }

    @Test
    fun aSideWithoutAStateIsNotSelectable() {
        val answer = PermissionSyncWire.decodePull(pull(conflicts = conflictJson(secondState = "null")))

        val phone = answer?.conflicts?.single()?.branches?.first { it.changeId == "phone-change" }!!
        assertNull(phone.effectiveAfter)
        assertFalse(phone.selectable)
        assertEquals("base-state-unknown", phone.unselectableReason)
    }

    @Test
    fun anAnswerWhoseSidesCannotBeReadIsRefusedAsAWhole() {
        // A side without an operation is not a side: an answer with one side less would look like a conflict with one
        // side, so the whole answer is refused instead.
        assertNull(PermissionSyncWire.decodePull(pull(conflicts =
            """{"conflicts":[{"conflictId":"c","scopeKey":"canonical:worker-1","revision":5,"effective":[],
              "branches":[{"changeId":"desktop-change","deviceId":"desktop","capability":"tool","resourceScope":[],
              "createdAt":"2026-01-01T00:00:00.000Z"}]}]}""")))
        // A conflict without sides at all is not an answer of the contract either.
        assertNull(PermissionSyncWire.decodePull(pull(conflicts =
            """{"conflicts":[{"conflictId":"c","scopeKey":"canonical:worker-1","revision":5,"effective":[]}]}""")))
    }

    @Test
    fun theReceiptsOfTheDecisionsAreReadWhenTheyAreThereAndAbsentWhenTheyAreNot() {
        val without = PermissionSyncWire.decodePull(pull(conflicts = conflictJson()))
        assertEquals(emptyList<PermissionResolutionView>(), without?.resolutions)

        val with = PermissionSyncWire.decodePull(pull(conflicts = conflictJson()).replace(
            "\"confirmedChangeIds\":[]",
            "\"confirmedChangeIds\":[],\"resolutions\":[{\"resolutionId\":\"pcr-1\",\"conflictId\":\"c\"," +
                "\"scopeKey\":\"canonical:worker-1\",\"choice\":\"branch_b\",\"revision\":6}]",
        ))
        assertEquals(
            listOf(PermissionResolutionView("pcr-1", "c", "canonical:worker-1", PermissionConflictChoice.BRANCH_B, 6L)),
            with?.resolutions,
        )
    }

    @Test
    fun aConflictOfThisDeviceSurvivesTheDiskAndAFileOfAnEarlierBuildIsReadAsItWasWritten() {
        val view = PermissionConflictView(
            conflictId = "permission-conflict-1",
            scopeKey = "canonical:worker-1",
            revision = 5L,
            effective = listOf(PermissionGrant("tool", resourceScope = listOf("mcp__x__y"))),
            capability = "tool",
            branches = listOf(
                PermissionConflictBranchView(
                    changeId = "phone-change",
                    deviceId = "node-a",
                    operation = PermissionOperation.EXPAND,
                    capability = "tool",
                    resourceScope = listOf("mcp__x__z"),
                    createdAt = "2026-01-01T00:00:00.000Z",
                    effectiveAfter = listOf(PermissionGrant("tool", resourceScope = listOf("mcp__x__y", "mcp__x__z"))),
                    selectable = true,
                ),
                PermissionConflictBranchView(
                    changeId = "desktop-change",
                    deviceId = "desktop",
                    operation = PermissionOperation.NARROW,
                    capability = "tool",
                    resourceScope = listOf("mcp__x__y"),
                    createdAt = "2026-01-01T00:00:00.000Z",
                    effectiveAfter = null,
                    selectable = false,
                    unselectableReason = "state-too-large",
                ),
            ),
        )
        val body = "{\"conflicts\":[" + PermissionSyncWire.encodeConflictView(view) + "]}"
        val read = PermissionSyncWire.decodeConflictViews(body)?.single()
        assertEquals(view.branches, read?.branches)
        assertEquals(view, read)

        // A file of an earlier build carries no side. It is read as a conflict whose sides are not known.
        val old = PermissionSyncWire.decodeConflictViews(
            "{\"conflicts\":[{\"conflictId\":\"permission-conflict-1\",\"scopeKey\":\"canonical:worker-1\"," +
                "\"revision\":5,\"effective\":[],\"capability\":\"tool\"}]}",
        )?.single()
        assertEquals(emptyList<PermissionConflictBranchView>(), old?.branches)
        assertEquals("tool", old?.capability)
    }

    // ---------------------------------------------------------------- helpers

    private fun pull(conflicts: String): String = """{"installationEpoch":"install-one","lastDeviceSeq":0,"revision":5,
        "after":0,"scopes":[],"changes":[],"conflicts":[$conflicts],"confirmedChangeIds":[],"gap":false,
        "exactResourceRevoke":true}"""

    private fun conflictJson(secondState: String = """[{"capability":"tool","resourceScope":["mcp__x__y","mcp__x__z"]}]"""): String =
        """{"conflictId":"permission-conflict-1","scopeKey":"canonical:worker-1","revision":5,
          "effective":[{"capability":"tool","resourceScope":["mcp__x__y"]}],
          "branches":[
            {"changeId":"desktop-change","deviceId":"desktop","operation":"narrow","capability":"tool",
             "resourceScope":["mcp__x__y"],"createdAt":"2026-01-01T00:00:00.000Z",
             "effectiveAfter":[{"capability":"tool","resourceScope":["mcp__x__y"]}],"selectable":true},
            {"changeId":"phone-change","deviceId":"node-a","operation":"expand","capability":"tool",
             "resourceScope":["mcp__x__z"],"createdAt":"2026-01-01T00:00:00.000Z",
             "effectiveAfter":$secondState,"selectable":true,"unselectableReason":"base-state-unknown"}
          ]}"""
}
