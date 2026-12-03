package superagent.android.debug.acceptance

import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The reader of the pairing code.
 *
 * The reader is the door to the network of an acceptance run, so every field of the contract is
 * checked before it is used. The tests below walk through the refusals that matter: an endpoint
 * outside of the tailnet, an endpoint without a port, a certificate that is not named exactly, a
 * credential that does not carry entropy and a document with a field that is not part of the
 * contract.
 */
class AcceptancePairingCodeTest {

    private val credential = "T9kQ2vX5pR7wZ4nB6dF8gH3jK1mL0qS5tU7yV2xA"
    private val fingerprint = "ab".repeat(32)
    private val runId = "run-abc12345"

    private fun code(document: String): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(document.toByteArray(Charsets.UTF_8))

    private fun document(
        version: String = "1",
        endpoint: String = "https://100.101.102.103:8443",
        nodeId: String = "node-acceptance-1",
        credential: String = this.credential,
        fingerprint: String = this.fingerprint,
        runId: String = this.runId,
        extra: String = "",
    ): String = "{" +
        "\"v\":$version," +
        "\"endpoint\":\"$endpoint\"," +
        "\"nodeId\":\"$nodeId\"," +
        "\"credential\":\"$credential\"," +
        "\"fingerprint\":\"$fingerprint\"," +
        "\"runId\":\"$runId\"" +
        extra +
        "}"

    private fun refusal(raw: String): String {
        try {
            AcceptancePairingCode.parse(raw)
        } catch (failure: AcceptanceError) {
            return failure.code
        }
        throw AssertionError("the code was accepted")
    }

    @Test
    fun aValidCodeIsRead() {
        val pairing = AcceptancePairingCode.parse(code(document(extra = ",\"fixtureModel\":true")))

        assertEquals("https://100.101.102.103:8443", pairing.endpoint)
        assertEquals("node-acceptance-1", pairing.nodeId)
        assertEquals(credential, pairing.credential)
        assertEquals(fingerprint, pairing.fingerprint)
        assertEquals(runId, pairing.runId)
        assertTrue(pairing.fixtureModel)
    }

    @Test
    fun aCodeWithoutTheFixtureFlagDoesNotOfferTheSimulatedModel() {
        val pairing = AcceptancePairingCode.parse(code(document()))

        assertFalse(pairing.fixtureModel)
    }

    @Test
    fun theBaseUrlOfTheSimulatedModelIsBuiltFromTheEndpoint() {
        val pairing = AcceptancePairingCode.parse(code(document()))

        assertEquals(
            "https://100.101.102.103:8443/acceptance/v1/model/v1",
            pairing.fixtureBaseUrl,
        )
    }

    @Test
    fun aHostOutsideOfTheTailnetIsRefused() {
        assertEquals("bad_endpoint", refusal(code(document(endpoint = "https://8.8.8.8:8443"))))
        assertEquals("bad_endpoint", refusal(code(document(endpoint = "https://100.63.0.1:8443"))))
        assertEquals("bad_endpoint", refusal(code(document(endpoint = "https://100.128.0.1:8443"))))
    }

    @Test
    fun anEndpointWithoutAPortIsRefused() {
        assertEquals("bad_endpoint", refusal(code(document(endpoint = "https://100.101.102.103"))))
    }

    @Test
    fun anEndpointThatIsNotHttpsIsRefused() {
        assertEquals("bad_endpoint", refusal(code(document(endpoint = "http://100.101.102.103:8443"))))
    }

    @Test
    fun anEndpointWithAPathIsRefused() {
        assertEquals(
            "bad_endpoint",
            refusal(code(document(endpoint = "https://100.101.102.103:8443/acceptance"))),
        )
    }

    @Test
    fun anEndpointWithAHostNameIsRefused() {
        assertEquals(
            "bad_endpoint",
            refusal(code(document(endpoint = "https://node.example.ts.net:8443"))),
        )
    }

    @Test
    fun aFingerprintThatIsNotLowerCaseHexIsRefused() {
        assertEquals("bad_fingerprint", refusal(code(document(fingerprint = "AB".repeat(32)))))
        assertEquals("bad_fingerprint", refusal(code(document(fingerprint = "ab".repeat(31) + ":a"))))
        assertEquals("bad_fingerprint", refusal(code(document(fingerprint = "ab".repeat(31)))))
    }

    @Test
    fun aShortCredentialIsRefused() {
        assertEquals("bad_credential", refusal(code(document(credential = "abc"))))
    }

    @Test
    fun aCredentialWithoutEntropyIsRefused() {
        assertEquals("bad_credential", refusal(code(document(credential = "ab".repeat(20)))))
    }

    @Test
    fun anUnknownFieldIsRefused() {
        assertEquals(
            "unknown_field",
            refusal(code(document(extra = ",\"bearer\":\"something\""))),
        )
    }

    @Test
    fun anotherVersionIsRefused() {
        assertEquals("bad_version", refusal(code(document(version = "2"))))
    }

    @Test
    fun aTextThatIsNotBase64IsRefused() {
        assertEquals("bad_base64", refusal("not base64 at all!!"))
    }

    @Test
    fun anEmptyCodeIsRefused() {
        assertEquals("empty_code", refusal("   "))
    }

    @Test
    fun aDocumentThatIsNotAnObjectIsRefused() {
        assertEquals("bad_json", refusal(code("[\"v\",1]")))
    }

    @Test
    fun aMissingFieldIsRefused() {
        val withoutCredential = "{" +
            "\"v\":1," +
            "\"endpoint\":\"https://100.101.102.103:8443\"," +
            "\"nodeId\":\"node-acceptance-1\"," +
            "\"fingerprint\":\"$fingerprint\"," +
            "\"runId\":\"$runId\"" +
            "}"

        assertEquals("missing_field", refusal(code(withoutCredential)))
    }
}
