package superagent.android.memory.candidate

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The preparation of the candidates of this device.
 *
 * The checks walk the two kinds of source apart: a statement of the person carries its text and
 * its signature, an observation carries the disposition that recorded it and nothing else. They
 * also check that the bytes that are signed are the bytes the control plane builds again, and
 * that the material of the registration holds the three public values and nothing more.
 */
class MemoryCandidateComposerTest {

    @Test
    fun theStatementIsSignedOverTheCanonicalBytes() {
        val key = FakeKey()
        val draft = MemoryStatementDraft(
            intentId = "mem-one",
            scopeType = "user_global",
            scopeId = "global",
            content = "我喜欢用中文写代码。",
        )

        val entry = MemoryCandidateComposer.statement(
            nodeId = "node-a",
            installation = installation(),
            draft = draft,
            key = key,
            createdAt = "2026-12-03T10:00:00.000Z",
        )

        assertEquals(1, key.signed.size)
        assertEquals(
            "[1,\"superagent.memory.user-statement.v1\",\"node-a\",\"install-one\",\"key-one\",\"mem-one\"," +
                "\"user_global\",\"global\",\"我喜欢用中文写代码。\"]",
            key.signed.first(),
        )
        // The signature is the DER form of the signature, in the base64url form without padding.
        assertEquals("CQgH", entry.signature)
        assertEquals(MemoryCandidateSourceKind.USER_STATEMENT, entry.sourceKind)
    }

    @Test
    fun theBodyOfAStatementHoldsTheFieldsOfTheProtocol() {
        val draft = MemoryStatementDraft(
            intentId = "mem-one",
            scopeType = "node_env",
            scopeId = "node:node-a",
            content = "我喜欢用中文写代码。",
        )
        val entry = MemoryCandidateComposer.statement(
            nodeId = "node-a",
            installation = installation(),
            draft = draft,
            key = FakeKey(),
            createdAt = "2026-12-03T10:00:00.000Z",
        )

        val body = Json.parseToJsonElement(entry.toRequestBody()) as JsonObject
        assertEquals(
            setOf("intentId", "installationId", "keyId", "scope", "content", "signature", "source"),
            body.keys,
        )
        assertEquals("mem-one", body.text("intentId"))
        assertEquals("install-one", body.text("installationId"))
        assertEquals("key-one", body.text("keyId"))
        assertEquals("我喜欢用中文写代码。", body.text("content"))
        assertEquals("CQgH", body.text("signature"))
        val scope = body["scope"] as JsonObject
        assertEquals(setOf("type", "id"), scope.keys)
        assertEquals("node_env", scope.text("type"))
        assertEquals("node:node-a", scope.text("id"))
        val source = body["source"] as JsonObject
        assertEquals(setOf("kind"), source.keys)
        assertEquals("user_statement", source.text("kind"))
    }

    @Test
    fun theBodyOfAnObservationHoldsOnlyTheDisposition() {
        val entry = MemoryCandidateComposer.observation(
            installation = installation(),
            intentId = "mem-two",
            scopeType = "node_env",
            scopeId = "node:node-a",
            dispositionId = "disp-one",
            createdAt = "2026-12-03T10:01:00.000Z",
        )

        val body = Json.parseToJsonElement(entry.toRequestBody()) as JsonObject
        // The observation carries no key, no text and no signature: the text of an observation
        // is the business of the control plane.
        assertEquals(setOf("intentId", "installationId", "scope", "source"), body.keys)
        assertEquals("mem-two", body.text("intentId"))
        assertEquals("install-one", body.text("installationId"))
        val source = body["source"] as JsonObject
        assertEquals(setOf("kind", "dispositionId"), source.keys)
        assertEquals("external_event", source.text("kind"))
        assertEquals("disp-one", source.text("dispositionId"))
        assertEquals("", entry.content)
        assertEquals("", entry.signature)
        assertEquals("", entry.keyId)
    }

    @Test
    fun theScopeOfThePersonIsTheGlobalOne() {
        assertEquals(
            "user_global" to "global",
            MemoryStatementScope.resolve(MemoryStatementScope.USER_GLOBAL, "node-a", ""),
        )
    }

    @Test
    fun theScopeOfTheMachineNamesTheNodeThatStatedIt() {
        assertEquals(
            "node_env" to "node:node-a",
            MemoryStatementScope.resolve(MemoryStatementScope.NODE_ENV, "node-a", ""),
        )
    }

    @Test
    fun theScopeOfAProjectNamesTheProjectAndIsCheckedForItsShape() {
        assertEquals(
            "project" to "project:demo",
            MemoryStatementScope.resolve(MemoryStatementScope.PROJECT, "node-a", "demo"),
        )
        // A Project that is not named is no scope at all.
        assertNull(MemoryStatementScope.resolve(MemoryStatementScope.PROJECT, "node-a", ""))
        assertNull(MemoryStatementScope.resolve(MemoryStatementScope.PROJECT, "node-a", "a b"))
    }

    @Test
    fun theTextOfAStatementIsTrimmedAndBounded() {
        assertEquals("我喜欢用中文写代码。", MemoryCandidateComposer.trimContent("  我喜欢用中文写代码。 \n"))
        assertFalse(MemoryCandidateComposer.isAcceptableContent(""))
        assertFalse(MemoryCandidateComposer.isAcceptableContent("  "))
        assertTrue(MemoryCandidateComposer.isAcceptableContent("好"))
        // The control plane takes at most a thousand characters.
        assertFalse(MemoryCandidateComposer.isAcceptableContent("好".repeat(1001)))
        assertTrue(MemoryCandidateComposer.isAcceptableContent("好".repeat(1000)))
    }

    @Test
    fun theMaterialOfTheRegistrationHoldsTheThreePublicValues() {
        val body = Json.parseToJsonElement(installation().registrationBody()) as JsonObject

        assertEquals(setOf("installationId", "keyId", "publicKey"), body.keys)
        assertEquals("install-one", body.text("installationId"))
        assertEquals("key-one", body.text("keyId"))
        assertEquals("AQID", body.text("publicKey"))
    }

    @Test
    fun theNameOfAnIntentIsUsableByTheControlPlane() {
        val intentId = MemoryCandidateComposer.newIntentId()

        assertTrue(isMemoryToken(intentId))
        assertTrue(intentId.length <= 128)
    }

    // ---------------------------------------------------------------- helpers

    /** The installation of this device. */
    private fun installation(): MemoryInstallation = MemoryInstallation(
        installationId = "install-one",
        keyId = "key-one",
        publicKey = "AQID",
    )

    /** The text of a field, or null when the field is not a text. */
    private fun JsonObject.text(name: String): String? {
        val element = this[name] as? JsonPrimitive ?: return null
        if (!element.isString) return null
        return element.content
    }

    /**
     * The key of this device, without a key store.
     *
     * It signs the bytes it is given and writes them down, so a check can see what was signed.
     */
    private class FakeKey : MemoryStatementKey {

        /** The bytes that were signed. */
        val signed = ArrayList<String>()

        override fun publicKeyDer(): ByteArray? = byteArrayOf(1, 2, 3)

        override fun keyId(): String? = "key-one"

        override fun sign(input: String): ByteArray {
            signed += input
            return byteArrayOf(9, 8, 7)
        }

        override fun ensureKey(): ByteArray = byteArrayOf(1, 2, 3)

        override fun replaceKey(): ByteArray = byteArrayOf(1, 2, 3)

        override fun hasKey(): Boolean = true
    }
}
