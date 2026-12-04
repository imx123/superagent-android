package superagent.android.memory.candidate

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reading of the answers of the control plane.
 *
 * The checks hold the line between a receipt and a review: the receipt says that a candidate was
 * received and where it waits, and only the review door says what was decided about it. An answer
 * that is not a state of the closed list is never read as a state.
 */
class MemoryIngressResponseTest {

    @Test
    fun theReceiptSaysWhereTheCandidateWaitsAndCarriesNoReview() {
        val answer = MemoryIngressResponse.classifySubmit(201, """{"intentId":"mem-one","status":"queued","duplicate":false}""")

        assertEquals(MemoryIngressOutcome.ACCEPTED, answer.outcome)
        assertEquals("queued", answer.status)
        // A candidate that was taken is not a candidate that was approved.
        assertEquals("", answer.review)
    }

    @Test
    fun theReviewDoorAnswersTheStateAndNothingElse() {
        for (state in MemoryIngressReview.VALUES) {
            val answer = MemoryIngressResponse.classifyReview(200, """{"intentId":"mem-one","state":"$state"}""")

            assertEquals(MemoryIngressOutcome.ACCEPTED, answer.outcome)
            assertEquals(state, answer.review)
            // The review door does not say where the candidate waits; that is the receipt's job.
            assertEquals("", answer.status)
        }
    }

    @Test
    fun anAnswerThatIsNotOneOfTheStatesIsNotAReview() {
        val unknownState = MemoryIngressResponse.classifyReview(200, """{"state":"probably-fine"}""")
        val notAnObject = MemoryIngressResponse.classifyReview(200, "not json")
        val noState = MemoryIngressResponse.classifyReview(200, """{"intentId":"mem-one"}""")
        val wrongType = MemoryIngressResponse.classifyReview(200, """{"state":1}""")

        for (answer in listOf(unknownState, notAnObject, noState, wrongType)) {
            assertEquals(MemoryIngressOutcome.RETRYABLE, answer.outcome)
            assertEquals("", answer.review)
        }
    }

    @Test
    fun anIntentThatIsNotThereIsTheSameAnswerWhateverTheReason() {
        // A 404 of the review door says nothing about why: the intent was never given, it belongs
        // to another installation, or it was closed.
        val answer = MemoryIngressResponse.classifyReview(404, """{"code":"intent_not_found"}""")

        assertEquals(MemoryIngressOutcome.NOT_FOUND, answer.outcome)
        assertEquals("", answer.review)
        assertEquals("", answer.code)
    }

    @Test
    fun aRefusedCredentialIsNotAnAnswerAboutTheReview() {
        for (status in listOf(401, 403)) {
            val answer = MemoryIngressResponse.classifyReview(status, """{"code":"node_unknown"}""")

            assertEquals(MemoryIngressOutcome.CREDENTIAL_REFUSED, answer.outcome)
            assertEquals("", answer.review)
        }
    }

    @Test
    fun onlyADecisionAndAnUnknownAnswerAreFinal() {
        assertTrue(MemoryIngressReview.isFinal(MemoryIngressReview.APPROVED))
        assertTrue(MemoryIngressReview.isFinal(MemoryIngressReview.REJECTED))
        assertTrue(MemoryIngressReview.isFinal(MemoryIngressReview.UNKNOWN))
        // A candidate that waits may still be decided about, and a record that never learned
        // anything is asked about.
        assertFalse(MemoryIngressReview.isFinal(MemoryIngressReview.PENDING))
        assertFalse(MemoryIngressReview.isFinal(""))
        assertEquals("", MemoryIngressReview.of("probably-fine"))
        assertEquals("", MemoryIngressReview.of(null))
    }
}
