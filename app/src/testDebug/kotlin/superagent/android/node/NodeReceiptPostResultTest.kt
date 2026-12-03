package superagent.android.node

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The posting of the terminal receipts of the worker sessions.
 *
 * The endpoint of the receipts and the reading of the answer of the control plane are checked
 * here, because both can be checked without a network and without a control plane.
 */
class NodeReceiptPostResultTest {
    private fun config(endpoint: String = "https://node.example.test") = NodeConnectionConfig(
        endpoint = endpoint,
        nodeId = "node-android-receipts",
        credential = "a-long-lived-secret",
    )

    @Test
    fun theReceiptsArePostedToAFixedOriginOfTheDeployment() {
        val url = NodeUrls.receipts(config())

        assertEquals("https://node.example.test/v1/nodes/receipts", url.toString())
        // The node is named in the body of the receipt, so the endpoint is the same for every node.
        assertFalse(url.toString().contains("node-android-receipts"))
        assertEquals("https", url.scheme)
    }

    @Test
    fun theReceiptsArePostedOverHttpsOnly() {
        val failure = runCatching { NodeUrls.receipts(config("http://node.example.test")) }
            .exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun aTransportThatDoesNotPostReceiptsNeverClaimsAnAcceptance() {
        val transport = object : NodeTransport {
            override fun open(lastEventId: String?): NodeStream =
                throw NodeTransportException(NodeFailureReason.NETWORK)

            override fun postObservation(connectionId: String, body: String): NodePostResult =
                NodePostResult.ACCEPTED

            override fun cancel() {}
        }

        assertEquals(NodeReceiptPostResult.RETRYABLE, transport.postWorkerTerminalReceipt("{}"))
    }

    @Test
    fun anAcceptedReceiptIsAccepted() {
        assertEquals(
            NodeReceiptPostResult.ACCEPTED,
            NodeReceiptResponse.classify(200, """{"accepted":true,"applied":true}"""),
        )
        // A receipt that was already applied is still an accepted receipt.
        assertEquals(
            NodeReceiptPostResult.ACCEPTED,
            NodeReceiptResponse.classify(200, """{"accepted":true,"applied":false}"""),
        )
    }

    @Test
    fun anUnexpectedSuccessBodyKeepsTheReceipt() {
        assertEquals(
            NodeReceiptPostResult.RETRYABLE,
            NodeReceiptResponse.classify(200, """{"accepted":false,"applied":false}"""),
        )
    }

    @Test
    fun anAnswerThatCarriesNoAcceptanceIsATemporaryFailure() {
        assertEquals(
            NodeReceiptPostResult.RETRYABLE,
            NodeReceiptResponse.classify(200, """{"applied":true}"""),
        )
        assertEquals(
            NodeReceiptPostResult.RETRYABLE,
            NodeReceiptResponse.classify(200, """{"accepted":"true","applied":true}"""),
        )
        assertEquals(
            NodeReceiptPostResult.RETRYABLE,
            NodeReceiptResponse.classify(200, "not json at all"),
        )
        // Another answer of the same kind is not read as the answer of the receipts.
        assertEquals(NodeReceiptPostResult.RETRYABLE, NodeReceiptResponse.classify(204, ""))
    }

    @Test
    fun aReceiptOfAnotherProtocolIsRefusedAsAnInvalidReceipt() {
        assertEquals(
            NodeReceiptPostResult.INVALID_RECEIPT,
            NodeReceiptResponse.classify(400, """{"code":"NOT_TERMINAL"}"""),
        )
        assertEquals(
            NodeReceiptPostResult.RETRYABLE,
            NodeReceiptResponse.classify(400, """{"error":{"code":"NOT_TERMINAL"}}"""),
        )
        assertEquals(
            NodeReceiptPostResult.RETRYABLE,
            NodeReceiptResponse.classify(400, """{"code":"CANONICAL_MISMATCH"}"""),
        )
        assertEquals(
            NodeReceiptPostResult.RETRYABLE,
            NodeReceiptResponse.classify(400, """{"code":"INVALID_RECEIPT"}"""),
        )
    }

    @Test
    fun aRefusalTheControlPlaneDoesNotNameIsATemporaryFailure() {
        // A code that is not known is never read as a refusal that will not change.
        assertEquals(
            NodeReceiptPostResult.RETRYABLE,
            NodeReceiptResponse.classify(400, """{"code":"SOMETHING_ELSE"}"""),
        )
        assertEquals(NodeReceiptPostResult.RETRYABLE, NodeReceiptResponse.classify(400, ""))
        assertEquals(
            NodeReceiptPostResult.RETRYABLE,
            NodeReceiptResponse.classify(400, """{"code":"not_terminal"}"""),
        )
    }

    @Test
    fun aRefusalForGoodIsRefusedForGood() {
        assertEquals(
            NodeReceiptPostResult.PERMANENT_REFUSAL,
            NodeReceiptResponse.classify(403, """{"code":"PERMISSION_REVOKED"}"""),
        )
        assertEquals(
            NodeReceiptPostResult.PERMANENT_REFUSAL,
            NodeReceiptResponse.classify(404, """{"code":"TARGET_NOT_FOUND"}"""),
        )
        assertEquals(
            NodeReceiptPostResult.PERMANENT_REFUSAL,
            NodeReceiptResponse.classify(409, """{"code":"STALE_GENERATION"}"""),
        )
        assertEquals(
            NodeReceiptPostResult.PERMANENT_REFUSAL,
            NodeReceiptResponse.classify(409, """{"code":"PAYLOAD_CONFLICT"}"""),
        )
    }

    @Test
    fun aRefusalWithoutAKnownCodeIsATemporaryFailure() {
        assertEquals(
            NodeReceiptPostResult.RETRYABLE,
            NodeReceiptResponse.classify(403, """{"code":"SOMETHING_ELSE"}"""),
        )
        assertEquals(NodeReceiptPostResult.RETRYABLE, NodeReceiptResponse.classify(404, ""))
        assertEquals(
            NodeReceiptPostResult.RETRYABLE,
            NodeReceiptResponse.classify(409, """{"code":"SOMETHING_ELSE"}"""),
        )
    }

    @Test
    fun aRefusedCredentialKeepsTheReceipt() {
        assertEquals(NodeReceiptPostResult.CREDENTIAL, NodeReceiptResponse.classify(401, ""))
        assertEquals(
            NodeReceiptPostResult.CREDENTIAL,
            NodeReceiptResponse.classify(401, """{"code":"PERMISSION_REVOKED"}"""),
        )
    }

    @Test
    fun aTemporaryFailureOfTheControlPlaneIsATemporaryFailure() {
        assertEquals(NodeReceiptPostResult.RETRYABLE, NodeReceiptResponse.classify(429, ""))
        assertEquals(NodeReceiptPostResult.RETRYABLE, NodeReceiptResponse.classify(500, ""))
        assertEquals(NodeReceiptPostResult.RETRYABLE, NodeReceiptResponse.classify(503, ""))
        assertEquals(NodeReceiptPostResult.RETRYABLE, NodeReceiptResponse.classify(408, ""))
        assertEquals(NodeReceiptPostResult.RETRYABLE, NodeReceiptResponse.classify(502, ""))
    }
}
