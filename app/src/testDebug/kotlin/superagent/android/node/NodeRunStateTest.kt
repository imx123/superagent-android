package superagent.android.node

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reading position of the node.
 *
 * The epoch is an opaque token of the control plane, so the position is a high water mark of the
 * sequence numbers of one epoch. Only the control plane can move the position into another epoch,
 * by naming the place to resume from.
 */
class NodeRunStateTest {
    /** The epoch a production control plane writes: an opaque token, not a number. */
    private val epoch = "3f0b1a52-7d84-4c19-9f2a-6e51c8b4d703"

    /** Another epoch of the same control plane, used when the run is restarted. */
    private val otherEpoch = "9a72c14d-0e35-4b68-8d2f-15c3a90e6b42"

    @Test
    fun theCursorFollowsTheFramesOfOneEpoch() {
        val state = NodeRunState()

        state.acknowledge(NodeEventId(epoch, 1L), "$epoch:1")
        assertEquals("$epoch:1", state.cursorRaw())

        state.acknowledge(NodeEventId(epoch, 2L), "$epoch:2")
        assertEquals("$epoch:2", state.cursorRaw())

        // A frame of the same epoch that was seen before does not move the cursor back.
        state.acknowledge(NodeEventId(epoch, 1L), "$epoch:1")
        assertEquals("$epoch:2", state.cursorRaw())
    }

    @Test
    fun theFirstAnswerNamesTheEpochOfTheRun() {
        val state = NodeRunState()

        state.acknowledge(NodeEventId(epoch, 7L), "$epoch:7")

        assertEquals("$epoch:7", state.cursorRaw())
    }

    @Test
    fun anotherEpochNeverMovesTheCursorOnItsOwn() {
        val state = NodeRunState()

        state.acknowledge(NodeEventId(epoch, 500L), "$epoch:500")

        // The node cannot tell a newer epoch from an older one, so a frame of another epoch is
        // left alone. Only the control plane can move the position into another epoch.
        state.acknowledge(NodeEventId(otherEpoch, 1L), "$otherEpoch:1")
        assertEquals("$epoch:500", state.cursorRaw())

        // A frame of another epoch is left alone even when its number is much higher.
        state.acknowledge(NodeEventId(otherEpoch, 9000L), "$otherEpoch:9000")
        assertEquals("$epoch:500", state.cursorRaw())
    }

    @Test
    fun theControlPlaneSwitchesTheEpochWithItsOwnCursor() {
        val state = NodeRunState()

        state.acknowledge(NodeEventId(epoch, 500L), "$epoch:500")

        // The control plane asks for a place in another epoch, even a lower sequence number.
        state.forceResume("$otherEpoch:3")
        assertEquals("$otherEpoch:3", state.cursorRaw())

        // The frames of the new epoch move the cursor from there.
        state.acknowledge(NodeEventId(otherEpoch, 4L), "$otherEpoch:4")
        assertEquals("$otherEpoch:4", state.cursorRaw())

        // A late answer of the old epoch does not move the cursor back.
        state.acknowledge(NodeEventId(epoch, 900L), "$epoch:900")
        assertEquals("$otherEpoch:4", state.cursorRaw())
    }

    @Test
    fun theCursorCanBePlacedByTheControlPlane() {
        val state = NodeRunState()

        state.forceResume("$epoch:3")

        assertEquals("$epoch:3", state.cursorRaw())
    }

    @Test
    fun aCursorThatNamesNoEpochIsRefused() {
        val state = NodeRunState()

        state.acknowledge(NodeEventId(epoch, 4L), "$epoch:4")

        // A bare number is not a cursor of a production control plane, so it leaves the position
        // where it is.
        state.forceResume("3")

        assertEquals("$epoch:4", state.cursorRaw())
    }

    @Test
    fun theControlPlaneMayAlsoPlaceTheCursorAtALowerNumberOfTheSameEpoch() {
        val state = NodeRunState()

        state.acknowledge(NodeEventId(epoch, 12L), "$epoch:12")

        // The control plane knows which frames it has, so it decides where the node resumes from.
        state.forceResume("$epoch:3")
        assertEquals("$epoch:3", state.cursorRaw())

        // The frames after that place move the cursor on.
        state.acknowledge(NodeEventId(epoch, 4L), "$epoch:4")
        assertEquals("$epoch:4", state.cursorRaw())
    }

    @Test
    fun theStatusSequenceIncreasesAndStaysPositive() {
        val state = NodeRunState()

        assertEquals(1L, state.nextStatusSequence())
        assertEquals(2L, state.nextStatusSequence())
        assertTrue(state.nextStatusSequence() > 0L)
    }

    @Test
    fun aNewLeaseIsNotRegisteredUntilItRegistersAgain() {
        val state = NodeRunState()

        state.markRegistered()
        assertTrue(state.registered())

        state.beginLease()
        assertFalse(state.registered())
    }

    @Test
    fun theRecordedResultsAreBounded() {
        val state = NodeRunState()
        val outcome = NodeCommandOutcome(ok = true)

        repeat(NodeRunState.MAX_TRACKED_COMMANDS + 16) { index ->
            state.remember("logical-$index", outcome)
        }

        assertNull(state.completed("logical-0"))
        assertNotNull(state.completed("logical-${NodeRunState.MAX_TRACKED_COMMANDS + 15}"))
    }

    @Test
    fun theStateOfAConfigurationIsKeptWhileAnotherOneStartsClean() {
        val first = NodeConnectionConfig(
            endpoint = "https://node.example.test",
            nodeId = "node-android-1",
            credential = "secret-one",
        )
        val second = NodeConnectionConfig(
            endpoint = "https://node.example.test",
            nodeId = "node-android-2",
            credential = "secret-two",
        )

        val firstState = NodeRunHolder.acquire(first)
        firstState.acknowledge(NodeEventId(epoch, 4L), "$epoch:4")

        // The same configuration keeps its position.
        assertEquals("$epoch:4", NodeRunHolder.acquire(first).cursorRaw())
        // Another configuration starts from scratch.
        assertNull(NodeRunHolder.acquire(second).cursorRaw())
    }
}
