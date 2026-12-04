package superagent.android.phoneuse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.policy.PhoneUseBounds
import superagent.android.policy.PhoneUseTargetIdentity
import superagent.android.policy.PolicySessionKey

/**
 * The two stores of the phone use, checked without a device.
 *
 * An observation is one time, it belongs to one session and it grows old. An allow of a click
 * names one exact resource of one exact package, it is never created by a request and it can be
 * withdrawn.
 */
class PhoneUseStoresTest {

    private val sessionA = PolicySessionKey.canonical("session-a")
    private val sessionB = PolicySessionKey.canonical("session-b")
    private val identity = PhoneUseTargetIdentity(
        packageName = "com.example.contacts",
        uid = 10_234,
        signatureSha256 = "aa".repeat(32),
        component = "com.example.contacts/.MainActivity",
    )

    private var now = 1_000L

    private fun observation(id: String, session: PolicySessionKey = sessionA) = PhoneUseObservation(
        id = id,
        session = session,
        identity = identity,
        windowId = 7,
        bounds = PhoneUseBounds(0, 0, 1000, 1000),
        observedAtMillis = now,
        nodes = emptyList(),
    )

    @Test
    fun anObservationIsTakenOnce() {
        val store = PhoneUseObservationStore(clock = { now })
        store.remember(observation("a"))

        assertNotNull(store.take("a", sessionA).observation)
        assertEquals(PhoneUseObservationProblem.UNKNOWN, store.take("a", sessionA).problem)
    }

    @Test
    fun anObservationOfAnotherSessionIsRefusedAndSpent() {
        val store = PhoneUseObservationStore(clock = { now })
        store.remember(observation("a"))

        assertEquals(PhoneUseObservationProblem.OTHER_SESSION, store.take("a", sessionB).problem)
        assertEquals(PhoneUseObservationProblem.UNKNOWN, store.take("a", sessionA).problem)
    }

    @Test
    fun anOldObservationIsRefused() {
        val store = PhoneUseObservationStore(clock = { now })
        store.remember(observation("a"))
        now += PhoneUseObservationStore.DEFAULT_LIFETIME_MILLIS + 1

        assertEquals(PhoneUseObservationProblem.EXPIRED, store.take("a", sessionA).problem)
    }

    @Test
    fun theStoreHoldsOnlyAFewObservations() {
        val store = PhoneUseObservationStore(clock = { now }, capacity = 2)
        store.remember(observation("a"))
        store.remember(observation("b"))
        store.remember(observation("c"))

        assertEquals(2, store.size())
        assertEquals(PhoneUseObservationProblem.UNKNOWN, store.take("a", sessionA).problem)
    }

    @Test
    fun aRequestNeverAllowsAnythingByItself() {
        val store = PhoneUseUserApprovalStore { now }

        val request = store.request("session-a", identity, "com.example.contacts:id/ok")

        assertNotNull(request)
        assertFalse(store.consume("session-a", identity, "com.example.contacts:id/ok"))
        assertEquals(1, store.pending().size)
    }

    @Test
    fun anAnswerOfTheUserAllowsExactlyTheResourceOfTheRequest() {
        val store = PhoneUseUserApprovalStore { now }
        val request = store.request("session-a", identity, "com.example.contacts:id/ok")!!

        assertTrue(store.answer(request.id, approved = true))

        assertFalse(store.consume("session-b", identity, "com.example.contacts:id/ok"))
        assertFalse(store.consume("session-a", identity.copy(uid = identity.uid + 1), "com.example.contacts:id/ok"))
        assertFalse(store.consume("session-a", identity, "com.example.contacts:id/cancel"))
        assertTrue(store.consume("session-a", identity, "com.example.contacts:id/ok"))
        assertFalse(store.consume("session-a", identity, "com.example.contacts:id/ok"))
        assertTrue(store.pending().isEmpty())
    }

    @Test
    fun aRefusedRequestAllowsNothing() {
        val store = PhoneUseUserApprovalStore { now }
        val request = store.request("session-a", identity, "com.example.contacts:id/ok")!!

        assertTrue(store.answer(request.id, approved = false))

        assertFalse(store.consume("session-a", identity, "com.example.contacts:id/ok"))
        assertTrue(store.allowed().isEmpty())
    }

    @Test
    fun anAllowCanBeWithdrawnAndABlankPairIsNeverAllowed() {
        val store = PhoneUseUserApprovalStore { now }
        val request = requireNotNull(store.request("session-a", identity, "com.example.contacts:id/ok"))
        assertTrue(store.answer(request.id, approved = true))
        assertTrue(store.withdraw(request.id))
        assertFalse(store.consume("session-a", identity, "com.example.contacts:id/ok"))

        assertNull(store.request("", identity, "com.example.contacts:id/ok"))
        assertNull(store.request("session-a", identity, " "))
    }

    @Test
    fun theStoreForgetsEverythingWhenTheServiceIsUnbound() {
        val store = PhoneUseUserApprovalStore { now }
        val request = requireNotNull(store.request("session-a", identity, "com.example.contacts:id/ok"))
        store.answer(request.id, approved = true)
        store.request("session-a", identity, "com.example.contacts:id/cancel")

        store.clear()

        assertTrue(store.allowed().isEmpty())
        assertTrue(store.pending().isEmpty())
    }

    @Test
    fun theNamesOfTheToolsAreRecognizedWhateverTheRuntimeCallsThem() {
        assertTrue(PhoneUseTool.isObserveCall("phone_observe"))
        assertTrue(PhoneUseTool.isObserveCall("mcp__phoneuse__phone_observe"))
        assertTrue(PhoneUseTool.isActCall("mcp__phoneuse__phone_act"))
        assertFalse(PhoneUseTool.isActCall("mcp__phoneuse__phone_observe"))
        assertEquals(PhoneUseTool.QUALIFIED_OBSERVE, PhoneUseTool.qualifiedNameOf("phone_observe"))
        assertNull(PhoneUseTool.qualifiedNameOf("mcp__x__phone_act"))
        assertNull(PhoneUseTool.qualifiedNameOf("control_report"))
    }
}
