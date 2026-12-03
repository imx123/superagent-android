package superagent.android.debug.acceptance

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.node.NodeEnrollment
import superagent.android.worker.AndroidWorkerModelRoute

class AcceptanceLedgerOwnershipTest {
    private val record = AcceptanceLedgerRecord(
        runId = "previous",
        endpoint = "https://100.100.10.20:8443",
        nodeId = "android-test-node",
        fingerprint = "11".repeat(32),
        modelProvisioned = true,
        finished = true,
        startedAt = 0,
    )
    private val enrollment = NodeEnrollment(record.endpoint, record.nodeId, "test-bearer", record.fingerprint)
    private val fixture = AndroidWorkerModelRoute(
        AcceptancePairing.FIXTURE_PROVIDER,
        AcceptancePairing.FIXTURE_MODEL,
        record.endpoint + AcceptancePairing.FIXTURE_MODEL_PATH,
        enrollment.credential,
        record.fingerprint,
    )

    @Test
    fun previousRunOwnsTheExactEnrollment() {
        assertTrue(record.ownsEnrollment(enrollment))
        assertFalse(record.ownsEnrollment(enrollment.copy(tlsFingerprint = "22".repeat(32))))
        assertFalse(record.copy(enrollmentProvisioned = false).ownsEnrollment(enrollment))
    }

    @Test
    fun previousRunOnlyOwnsTheFixtureItProvisioned() {
        assertTrue(record.ownsFixture(fixture, enrollment))
        assertTrue(record.ownsFixture(fixture, null))
        assertFalse(record.ownsFixture(fixture.copy(apiKey = "other-bearer"), enrollment))
        assertFalse(record.ownsFixture(fixture.copy(baseUrl = "https://100.100.10.21:8443"), enrollment))
        assertFalse(record.copy(modelProvisioned = false).ownsFixture(fixture, enrollment))
    }
}
