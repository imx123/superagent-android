package superagent.android.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.memory.candidate.MemoryInstallation
import superagent.android.memory.candidate.MemoryStatementCanonical
import superagent.android.memory.candidate.MemoryStatementKey

/**
 * The trusted request of a decision about a conflict, checked without a device and without a network.
 *
 * The checks hold the three things the decision is made of:
 *
 * - the bytes are the bytes of the control plane, over a domain label of this door's own — not the label of a memory
 *   statement and not the label of a work intent;
 * - every fact the decision is bound to is in the bytes: the object, the conflict, the version, every branch in the
 *   order the control plane compares, the choice, the kind of evidence and the instant;
 * - a side whose real state is not known is never signed, and a view that holds no side at all is never sent.
 */
class PermissionConflictDecisionTest {

    private val installation = MemoryInstallation(
        installationId = "install-one",
        keyId = "key-one",
        publicKey = "AQAB",
    )
    private val key = RecordingKey()
    private val transport = RecordingTransport()
    private val at = "2026-01-01T00:00:00.000Z"

    private fun sender(): PermissionConflictDecisionSender = PermissionConflictDecisionSender(
        nodeId = "node-a",
        installation = installation,
        key = key,
        transport = transport,
        now = { at },
    )

    @Test
    fun theBytesAreTheTupleOfTheControlPlaneOverADomainOfTheirOwn() {
        val conflict = conflict()
        val answer = sender().send(conflict, PermissionConflictChoice.BRANCH_A)

        assertTrue(answer is PermissionConflictDecisionAnswer.Accepted)
        assertEquals(1, key.inputs.size)
        val resolutionId = PermissionConflictDecisionCanonical.resolutionId(
            conflict.conflictId,
            conflict.revision,
            listOf("desktop-change", "phone-change"),
            PermissionConflictChoice.BRANCH_A,
        )
        assertEquals(
            "[1,\"superagent.permission.conflict-resolution.v1\",\"node-a\",\"install-one\",\"key-one\"," +
                "\"$resolutionId\",\"canonical:worker-1\",\"permission-conflict-1\",5," +
                "[\"desktop-change\",\"phone-change\"],\"branch_a\",\"ui_interaction_session\",\"$at\"]",
            key.inputs.single(),
        )
        // The signature of another door is not a signature of this one.
        assertFalse(key.inputs.single().contains(MemoryStatementCanonical.DOMAIN))
        assertFalse(key.inputs.single().contains("superagent.control.work-intent.v1"))
    }

    @Test
    fun theRequestCarriesExactlyTheFieldsOfTheClosedSchema() {
        sender().send(conflict(), PermissionConflictChoice.KEEP_STRICTER)

        val body = transport.bodies.single()
        for (field in listOf("resolutionId", "installationId", "keyId", "scopeKey", "conflictId", "revision",
            "branchChangeIds", "choice", "userActionEvidence", "createdAt", "signature")) {
            assertTrue("the body carries $field", body.contains("\"$field\":"))
        }
        assertTrue(body.contains("\"branchChangeIds\":[\"desktop-change\",\"phone-change\"]"))
        assertTrue(body.contains("\"choice\":\"keep_stricter\""))
        // The device asserts the gesture on the trusted screen; it never asserts a system authentication.
        assertTrue(body.contains("\"userActionEvidence\":{\"type\":\"ui_interaction_session\"}"))
        assertFalse(body.contains("system_authentication"))
    }

    @Test
    fun aSideWhoseStateIsNotKnownIsNeverSigned() {
        val unknown = conflict(branches = listOf(
            branch("desktop-change", "narrow", listOf("mcp__x__y"), state = null, selectable = false,
                reason = "base-state-unknown"),
            branch("phone-change", "expand", listOf("mcp__x__y"), state = listOf(grant(listOf("mcp__x__y")))),
        ))

        val answer = sender().send(unknown, PermissionConflictChoice.BRANCH_A)

        assertEquals(PermissionConflictDecisionAnswer.NotSent("side-not-selectable"), answer)
        assertTrue(key.inputs.isEmpty())
        assertTrue(transport.bodies.isEmpty())
        // Keeping the stricter state needs no state of a side, so it is still a decision the person may make.
        assertTrue(sender().send(unknown, PermissionConflictChoice.KEEP_STRICTER) is
            PermissionConflictDecisionAnswer.Accepted)
    }

    @Test
    fun aViewThatHoldsNoSideIsNeverSent() {
        val bare = conflict(branches = emptyList())

        assertEquals(PermissionConflictDecisionAnswer.NotSent("sides-unknown"),
            sender().send(bare, PermissionConflictChoice.KEEP_STRICTER))
        assertTrue(transport.bodies.isEmpty())
    }

    @Test
    fun theIdentityOfADecisionIsTheSameForEveryTryAndAnotherForAnotherChoiceOrVersion() {
        val first = PermissionConflictDecisionCanonical.resolutionId("permission-conflict-1", 5,
            listOf("desktop-change", "phone-change"), PermissionConflictChoice.BRANCH_A)
        val again = PermissionConflictDecisionCanonical.resolutionId("permission-conflict-1", 5,
            listOf("desktop-change", "phone-change"), PermissionConflictChoice.BRANCH_A)
        val otherChoice = PermissionConflictDecisionCanonical.resolutionId("permission-conflict-1", 5,
            listOf("desktop-change", "phone-change"), PermissionConflictChoice.BRANCH_B)
        val otherVersion = PermissionConflictDecisionCanonical.resolutionId("permission-conflict-1", 6,
            listOf("desktop-change", "phone-change"), PermissionConflictChoice.BRANCH_A)

        assertEquals(first, again)
        assertNotEquals(first, otherChoice)
        assertNotEquals(first, otherVersion)
        assertTrue(first.startsWith("pcr-"))
    }

    @Test
    fun anAnswerThatIsNotARecceiptIsNotReadAsOne() {
        transport.answer = PermissionConflictDecisionAnswer.Refused("stale_conflict")
        assertEquals(PermissionConflictDecisionAnswer.Refused("stale_conflict"),
            sender().send(conflict(), PermissionConflictChoice.BRANCH_B))
    }

    // ---------------------------------------------------------------- helpers

    private fun grant(resources: List<String>): PermissionGrant =
        PermissionGrant(capability = "tool", resourceScope = resources)

    private fun branch(
        changeId: String,
        operation: String,
        operand: List<String>,
        state: List<PermissionGrant>?,
        selectable: Boolean = true,
        reason: String? = null,
    ): PermissionConflictBranchView = PermissionConflictBranchView(
        changeId = changeId,
        deviceId = if (changeId.startsWith("phone")) "node-a" else "desktop",
        operation = PermissionOperation.of(operation)!!,
        capability = "tool",
        resourceScope = operand,
        createdAt = "2026-01-01T00:00:00.000Z",
        effectiveAfter = state,
        selectable = selectable && state != null,
        unselectableReason = reason,
    )

    private fun conflict(
        branches: List<PermissionConflictBranchView> = listOf(
            branch("desktop-change", "narrow", listOf("mcp__x__y"), listOf(grant(listOf("mcp__x__y")))),
            branch("phone-change", "expand", listOf("mcp__x__y"),
                listOf(grant(listOf("mcp__x__y", "mcp__x__z")))),
        ),
    ): PermissionConflictView = PermissionConflictView(
        conflictId = "permission-conflict-1",
        scopeKey = "canonical:worker-1",
        revision = 5L,
        effective = listOf(grant(listOf("mcp__x__y"))),
        capability = "tool",
        branches = branches,
    )

    /** The key of the test: it records the bytes it was asked to sign and never holds a private key. */
    private class RecordingKey : MemoryStatementKey {
        val inputs = ArrayList<String>()

        override fun publicKeyDer(): ByteArray? = byteArrayOf(1, 2, 3)

        override fun keyId(): String = "key-one"

        override fun sign(input: String): ByteArray {
            inputs += input
            return byteArrayOf(9, 8, 7)
        }

        override fun ensureKey(): ByteArray = byteArrayOf(1, 2, 3)

        override fun replaceKey(): ByteArray = byteArrayOf(1, 2, 3)

        override fun hasKey(): Boolean = true
    }

    /** The transport of the test: it records the bodies and answers what the check scripts. */
    private class RecordingTransport : PermissionConflictDecisionTransport {
        val bodies = ArrayList<String>()
        var answer: PermissionConflictDecisionAnswer = PermissionConflictDecisionAnswer.Accepted(
            resolutionId = "pcr-1",
            conflictId = "permission-conflict-1",
            choice = PermissionConflictChoice.BRANCH_A,
            revision = 6L,
            replayed = false,
        )

        override fun submit(body: String): PermissionConflictDecisionAnswer {
            bodies += body
            return answer
        }
    }
}
