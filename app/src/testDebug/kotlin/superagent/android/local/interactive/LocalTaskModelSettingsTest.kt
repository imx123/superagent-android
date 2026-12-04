package superagent.android.local.interactive

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.worker.AndroidWorkerModelRoute
import superagent.android.worker.AndroidWorkerModelRouteMeta
import superagent.android.worker.AndroidWorkerModelState

/**
 * The validation of the settings of the model of this device.
 *
 * The checks use the validator of the worker route, so the store only ever holds a route the
 * app can use, and no message of a refusal ever carries the api key.
 */
class LocalTaskModelSettingsTest {

    private val controlOrigin = "https://control.example.ts.net"

    private fun isControlPlane(baseUrl: String): Boolean = baseUrl == controlOrigin

    private val valid = LocalTaskModelDraft(
        provider = "openai-compatible",
        model = "gpt-4o-mini",
        baseUrl = "https://api.example.com/v1/",
        fingerprint = "",
    )

    @Test
    fun aValidFormIsSealedWithTheNormalizedValues() {
        val gateway = FakeGateway()

        val result = LocalTaskModelSettings.save(valid, "sk-test-key", gateway, ::isControlPlane)

        assertTrue(result is LocalTaskModelSave.Saved)
        val route = gateway.saved.single()
        assertEquals("openai-compatible", route.provider)
        assertEquals("gpt-4o-mini", route.model)
        assertEquals("https://api.example.com/v1", route.baseUrl)
        assertEquals("sk-test-key", route.apiKey)
        assertNull(route.tlsFingerprint)
    }

    @Test
    fun aValidFingerprintIsNormalizedToLowerCaseHex() {
        val gateway = FakeGateway()
        val fingerprint = "A".repeat(64)

        val result = LocalTaskModelSettings.save(
            valid.copy(fingerprint = fingerprint),
            "sk-test-key",
            gateway,
            ::isControlPlane,
        )

        assertTrue(result is LocalTaskModelSave.Saved)
        assertEquals("a".repeat(64), gateway.saved.single().tlsFingerprint)
    }

    @Test
    fun clearingTheFingerprintUsesNormalCertificateValidation() {
        val gateway = FakeGateway(meta = AndroidWorkerModelRouteMeta("p", "m", "https://api.example.com", "b".repeat(64)))

        val result = LocalTaskModelSettings.save(valid, "sk-test-key", gateway, ::isControlPlane)

        assertTrue(result is LocalTaskModelSave.Saved)
        assertNull(gateway.saved.single().tlsFingerprint)
    }

    @Test
    fun anInvalidFingerprintIsRefusedAndNothingIsSaved() {
        val gateway = FakeGateway()

        val result = LocalTaskModelSettings.save(valid.copy(fingerprint = "not-a-digest"), "sk-test-key", gateway, ::isControlPlane)

        assertTrue(result is LocalTaskModelSave.Refused)
        assertTrue(gateway.saved.isEmpty())
    }

    @Test
    fun anUpdateWithoutTheKeyIsRefusedWithAClearPrompt() {
        val gateway = FakeGateway()

        val result = LocalTaskModelSettings.save(valid, "   ", gateway, ::isControlPlane)

        val refusal = result as LocalTaskModelSave.Refused
        assertTrue(refusal.message.contains("API Key"))
        assertTrue(gateway.saved.isEmpty())
    }

    @Test
    fun anEndpointOfTheControlPlaneIsRefused() {
        val gateway = FakeGateway()

        val result = LocalTaskModelSettings.save(
            valid.copy(baseUrl = controlOrigin),
            "sk-test-key",
            gateway,
            ::isControlPlane,
        )

        assertTrue(result is LocalTaskModelSave.Refused)
        assertTrue(gateway.saved.isEmpty())
    }

    @Test
    fun anEndpointThatIsNotHttpsIsRefused() {
        val gateway = FakeGateway()

        val result = LocalTaskModelSettings.save(
            valid.copy(baseUrl = "http://api.example.com/v1"),
            "sk-test-key",
            gateway,
            ::isControlPlane,
        )

        assertTrue(result is LocalTaskModelSave.Refused)
        assertTrue(gateway.saved.isEmpty())
    }

    @Test
    fun aBlankOrInvalidNameIsRefused() {
        val gateway = FakeGateway()

        assertTrue(
            LocalTaskModelSettings.save(valid.copy(provider = " "), "sk-test-key", gateway, ::isControlPlane)
                is LocalTaskModelSave.Refused,
        )
        assertTrue(
            LocalTaskModelSettings.save(valid.copy(provider = "Not A Provider"), "sk-test-key", gateway, ::isControlPlane)
                is LocalTaskModelSave.Refused,
        )
        assertTrue(
            LocalTaskModelSettings.save(valid.copy(model = " "), "sk-test-key", gateway, ::isControlPlane)
                is LocalTaskModelSave.Refused,
        )
        assertTrue(
            LocalTaskModelSettings.save(valid.copy(baseUrl = " "), "sk-test-key", gateway, ::isControlPlane)
                is LocalTaskModelSave.Refused,
        )
        assertTrue(gateway.saved.isEmpty())
    }

    @Test
    fun aFailingStoreIsAShortRefusalWithoutTheCause() {
        val gateway = FakeGateway(failWith = IllegalStateException("sealed blob material sk-test-key"))

        val result = LocalTaskModelSettings.save(valid, "sk-test-key", gateway, ::isControlPlane)

        val refusal = result as LocalTaskModelSave.Refused
        assertTrue(refusal.message.contains("保存失败"))
        assertTrue(!refusal.message.contains("sk-test-key"))
        assertTrue(!refusal.message.contains("blob"))
    }

    @Test
    fun noMessageEverCarriesTheApiKey() {
        val gateway = FakeGateway()

        val results = listOf(
            LocalTaskModelSettings.save(valid, "sk-test-key", gateway, ::isControlPlane),
            LocalTaskModelSettings.save(valid.copy(provider = "!"), "sk-test-key", gateway, ::isControlPlane),
            LocalTaskModelSettings.save(valid, "", gateway, ::isControlPlane),
        )

        results.forEach { result ->
            val message = when (result) {
                is LocalTaskModelSave.Saved -> result.message
                is LocalTaskModelSave.Refused -> result.message
            }
            assertTrue(!message.contains("sk-test-key"))
        }
    }

    private class FakeGateway(
        private val meta: AndroidWorkerModelRouteMeta? = null,
        private val failWith: Exception? = null,
    ) : LocalTaskModelGateway {
        val saved = mutableListOf<AndroidWorkerModelRoute>()

        override fun state(): AndroidWorkerModelState =
            if (meta == null) AndroidWorkerModelState.Absent else AndroidWorkerModelState.Available

        override fun meta(): AndroidWorkerModelRouteMeta? = meta

        override fun save(route: AndroidWorkerModelRoute) {
            failWith?.let { throw it }
            saved += route
        }
    }
}
