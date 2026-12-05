package superagent.android.node

import org.junit.Assert.*
import org.junit.Test

class NodeResumeGateTest {
    @Test fun unopenedOrExplicitlyStoppedNeverStarts() {
        assertFalse(NodeResumeGate.mayRestore(false, false))
        assertFalse(NodeResumeGate.mayRestore(false, true))
    }
    @Test fun aFreshProcessRestoresOnlyPriorOptInAndDoesNotDuplicateLiveSession() {
        assertTrue(NodeResumeGate.mayRestore(true, false))
        assertFalse(NodeResumeGate.mayRestore(true, true))
        // A request queued while enabled must consult the preference again when delivered after stop.
        assertFalse(NodeResumeGate.mayRestore(false, false))
    }
}
