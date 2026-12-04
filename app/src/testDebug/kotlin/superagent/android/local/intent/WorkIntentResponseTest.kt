package superagent.android.local.intent

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The reading of the answers of the control plane.
 *
 * The name of a refusal decides, and the status only decides when there is no name: a 404 is a
 * node the control plane does not know, a key it does not know, an intent it does not hold and a
 * door that is not there. A receipt that does not say how far the intent got is read as unknown
 * and never as a nicer word.
 */
class WorkIntentResponseTest {

    @Test
    fun aReceiptSaysHowFarTheIntentGot() {
        val answer = WorkIntentResponse.classifySubmit(
            201,
            """{"intentId":"11111111-1111-4111-8111-111111111111","requestId":"router-req-x","accepted":true,""" +
                """"dispatch":"pending","path":"model","queue":"queued","at":"2026-12-04T10:00:01.000Z",""" +
                """"replayed":false}""",
        )
        assertEquals(WorkIntentOutcome.ACCEPTED, answer.outcome)
        assertEquals("pending", answer.dispatch)
        assertEquals("model", answer.path)
        assertEquals("queued", answer.queue)
        assertEquals("", answer.ticketId)
        assertEquals(false, answer.replayed)
    }

    @Test
    fun aReceiptThatNamesATicketNamesIt() {
        val answer = WorkIntentResponse.classifySubmit(
            200,
            """{"intentId":"u","accepted":true,"dispatch":"dispatched","path":"fast","queue":"assigned",""" +
                """"ticketId":"ticket-1","replayed":true}""",
        )
        assertEquals(WorkIntentOutcome.ACCEPTED, answer.outcome)
        assertEquals("dispatched", answer.dispatch)
        assertEquals("ticket-1", answer.ticketId)
        assertEquals(true, answer.replayed)
    }

    @Test
    fun aReceiptThatSaysNothingAboutProgressIsUnknown() {
        val answer = WorkIntentResponse.classifySubmit(201, """{"intentId":"u","accepted":true}""")
        assertEquals(WorkIntentOutcome.ACCEPTED, answer.outcome)
        assertEquals("unknown", answer.dispatch)
        assertEquals("unknown", answer.path)
        assertEquals("unknown", answer.queue)
    }

    @Test
    fun anAnswerThatIsNotAReceiptIsNeverTakenForOne() {
        // A 200 that does not say that the control plane holds this intent is not an acceptance.
        assertEquals(WorkIntentOutcome.RETRYABLE, WorkIntentResponse.classifySubmit(200, "{}").outcome)
        assertEquals(WorkIntentOutcome.RETRYABLE, WorkIntentResponse.classifySubmit(201, "not json").outcome)
        assertEquals(WorkIntentOutcome.RETRYABLE,
            WorkIntentResponse.classifySubmit(200, """{"intentId":"u","accepted":false}""").outcome)
    }

    @Test
    fun theNameOfARefusalDecides() {
        // The words of the person are never thrown away because of something that may pass.
        for (code in listOf("key_unknown", "node_unknown", "node_not_android", "router_refused", "router_failed",
            "internal_error")) {
            assertEquals(code, WorkIntentOutcome.RETRYABLE,
                WorkIntentResponse.classifySubmit(409, """{"code":"$code"}""").outcome)
        }
        // A refusal for good ends the intent: the person has to confirm the words again under a new UUID.
        for (code in listOf("intent_conflict", "key_revoked", "installation_retired", "signature_invalid",
            "invalid_request")) {
            assertEquals(code, WorkIntentOutcome.NEEDS_CONFIRMATION,
                WorkIntentResponse.classifySubmit(403, """{"code":"$code"}""").outcome)
        }
    }

    @Test
    fun aCredentialThatIsRefusedIsNotARefusalOfTheWords() {
        // Another node's credential, or the operator's token: the intent stays in the queue and the next round asks
        // for its receipt first.
        assertEquals(WorkIntentOutcome.CREDENTIAL_REFUSED, WorkIntentResponse.classifySubmit(401, "{}").outcome)
        assertEquals(WorkIntentOutcome.CREDENTIAL_REFUSED, WorkIntentResponse.classifySubmit(403, "{}").outcome)
        assertEquals(WorkIntentOutcome.CREDENTIAL_REFUSED, WorkIntentResponse.classifyReceipt(403, "{}").outcome)
    }

    @Test
    fun aQuestionAboutAnIntentTellsHoldingFromNotHolding() {
        assertEquals(WorkIntentOutcome.NOT_FOUND,
            WorkIntentResponse.classifyReceipt(404, """{"code":"intent_not_found"}""").outcome)
        assertEquals(WorkIntentOutcome.NOT_FOUND, WorkIntentResponse.classifyReceipt(404, "{}").outcome)
        assertEquals(WorkIntentOutcome.ACCEPTED,
            WorkIntentResponse.classifyReceipt(200, """{"intentId":"u","accepted":true,"dispatch":"pending"}""").outcome)
        assertEquals(WorkIntentOutcome.RETRYABLE, WorkIntentResponse.classifyReceipt(500, "{}").outcome)
        assertEquals(WorkIntentOutcome.RETRYABLE, WorkIntentResponse.classifyReceipt(502, "{}").outcome)
    }
}
