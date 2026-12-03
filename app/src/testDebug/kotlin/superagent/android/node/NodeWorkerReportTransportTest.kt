package superagent.android.node

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The posting of the reports of the worker sessions.
 *
 * The endpoints of the reports and the reading of the answer of the control plane are checked
 * here, because both can be checked without a network and without a control plane.
 */
class NodeWorkerReportTransportTest {

    private fun config(endpoint: String = "https://node.example.test") = NodeConnectionConfig(
        endpoint = endpoint,
        nodeId = "node-android-reports",
        credential = "a-long-lived-secret",
    )

    @Test
    fun theReportsArePostedToAFixedPathOfTheDeployment() {
        val url = NodeUrls.workerReport(config())

        assertEquals("https://node.example.test/v1/tools/worker/report", url.toString())
        // The node is named in the body of the report, so the endpoint is the same for every
        // node.
        assertFalse(url.toString().contains("node-android-reports"))
        assertEquals("https", url.scheme)
    }

    @Test
    fun theConfirmationsArePostedToAFixedPathOfTheDeployment() {
        val url = NodeUrls.workerReportConfirm(config())

        assertEquals("https://node.example.test/v1/nodes/reports/confirm", url.toString())
        assertFalse(url.toString().contains("node-android-reports"))
        assertEquals("https", url.scheme)
    }

    @Test
    fun theReportsArePostedOverHttpsOnly() {
        val failure = runCatching { NodeUrls.workerReport(config("http://node.example.test")) }
            .exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun theConfirmationsArePostedOverHttpsOnly() {
        val failure = runCatching { NodeUrls.workerReportConfirm(config("http://node.example.test")) }
            .exceptionOrNull()

        assertTrue(failure is IllegalArgumentException)
    }

    @Test
    fun aTransportThatDoesNotPostReportsNeverClaimsADelivery() {
        val transport = object : NodeTransport {
            override fun open(lastEventId: String?): NodeStream =
                throw NodeTransportException(NodeFailureReason.NETWORK)

            override fun postObservation(connectionId: String, body: String): NodePostResult =
                NodePostResult.ACCEPTED

            override fun cancel() {}
        }

        assertEquals(
            NodeWorkerReportOutcome.AMBIGUOUS,
            transport.postWorkerReport("{}", "a-bearer").outcome,
        )
        assertEquals(
            NodeWorkerReportOutcome.AMBIGUOUS,
            transport.confirmWorkerReport("{}").outcome,
        )
    }

    @Test
    fun aReportTheControlPlaneTookIsADelivery() {
        assertEquals(
            NodeWorkerReportOutcome.ACCEPTED,
            NodeWorkerReportResponse.classifyReport(200, """{"ticket":{"id":"t"}}""").outcome,
        )
    }

    /**
     * An answer that carries no ticket leaves the control plane in an unknown state, so the
     * report is confirmed before it is sent again.
     */
    @Test
    fun anAnswerWithoutATicketIsAnUnknownDelivery() {
        assertEquals(
            NodeWorkerReportOutcome.AMBIGUOUS,
            NodeWorkerReportResponse.classifyReport(200, """{"ok":true}""").outcome,
        )
        assertEquals(
            NodeWorkerReportOutcome.AMBIGUOUS,
            NodeWorkerReportResponse.classifyReport(200, """{"ticket":"t"}""").outcome,
        )
        assertEquals(
            NodeWorkerReportOutcome.AMBIGUOUS,
            NodeWorkerReportResponse.classifyReport(200, "not json at all").outcome,
        )
    }

    @Test
    fun aRefusedCredentialKeepsTheReport() {
        assertEquals(
            NodeWorkerReportOutcome.CREDENTIAL,
            NodeWorkerReportResponse.classifyReport(401, "").outcome,
        )
    }

    /**
     * A refusal of the control plane never changes, so a report that was refused for good is
     * never sent again and is never counted as a delivery.
     */
    @Test
    fun aRefusalIsRefusedForGood() {
        assertEquals(
            NodeWorkerReportOutcome.REJECTED,
            NodeWorkerReportResponse.classifyReport(403, """{"code":"PERMISSION_REVOKED"}""").outcome,
        )
        assertEquals(
            NodeWorkerReportOutcome.REJECTED,
            NodeWorkerReportResponse.classifyReport(404, """{"code":"TARGET_NOT_FOUND"}""").outcome,
        )
        assertEquals(
            NodeWorkerReportOutcome.REJECTED,
            NodeWorkerReportResponse.classifyReport(409, """{"code":"STALE_GENERATION"}""").outcome,
        )
        assertEquals(
            NodeWorkerReportOutcome.REJECTED,
            NodeWorkerReportResponse.classifyReport(400, """{"code":"WRONG_TARGET"}""").outcome,
        )
    }

    @Test
    fun aTemporaryFailureOfTheControlPlaneIsAnUnknownDelivery() {
        assertEquals(
            NodeWorkerReportOutcome.AMBIGUOUS,
            NodeWorkerReportResponse.classifyReport(408, "").outcome,
        )
        assertEquals(
            NodeWorkerReportOutcome.AMBIGUOUS,
            NodeWorkerReportResponse.classifyReport(429, "").outcome,
        )
        assertEquals(
            NodeWorkerReportOutcome.AMBIGUOUS,
            NodeWorkerReportResponse.classifyReport(500, "").outcome,
        )
        assertEquals(
            NodeWorkerReportOutcome.AMBIGUOUS,
            NodeWorkerReportResponse.classifyReport(503, "").outcome,
        )
    }

    @Test
    fun aConfirmationTheControlPlaneAcceptedIsADelivery() {
        assertEquals(
            NodeWorkerReportOutcome.ACCEPTED,
            NodeWorkerReportResponse.classifyConfirm(200, """{"accepted":true}""").outcome,
        )
    }

    @Test
    fun aConfirmationTheControlPlaneRefusedKeepsTheReport() {
        assertEquals(
            NodeWorkerReportOutcome.NOT_ACCEPTED,
            NodeWorkerReportResponse.classifyConfirm(200, """{"accepted":false}""").outcome,
        )
    }

    @Test
    fun aConfirmationThatCarriesNoAcceptanceIsAnUnknownDelivery() {
        assertEquals(
            NodeWorkerReportOutcome.AMBIGUOUS,
            NodeWorkerReportResponse.classifyConfirm(200, """{"ok":true}""").outcome,
        )
        assertEquals(
            NodeWorkerReportOutcome.AMBIGUOUS,
            NodeWorkerReportResponse.classifyConfirm(200, """{"accepted":"true"}""").outcome,
        )
        assertEquals(
            NodeWorkerReportOutcome.AMBIGUOUS,
            NodeWorkerReportResponse.classifyConfirm(200, "not json at all").outcome,
        )
    }
}
