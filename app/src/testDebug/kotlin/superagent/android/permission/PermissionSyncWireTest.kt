package superagent.android.permission

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The wire of the permission sync, checked without a control plane.
 *
 * The checks hold the bytes that are signed to the form of the control plane, the key of a
 * device to the label it is derived under, and the escaping of a string to the escaping of
 * JavaScript: a string of the other side is written the same way here, or the two sides
 * would sign different bytes.
 */
class PermissionSyncWireTest {

    @Test
    fun theCanonicalFormIsTheFormOfTheControlPlane() {
        val canonical = PermissionSyncWire.canonicalPermissionChange(PermissionSyncFixture.RECORD)

        assertEquals(PermissionSyncFixture.CANONICAL, canonical)
        // The form is the fields of the change in one order, joined by a newline.
        assertEquals(24, canonical.split("\n").size)
    }

    @Test
    fun theCanonicalFormCarriesTheIdentityOfTheDevice() {
        val other = PermissionSyncFixture.RECORD.copy(originDeviceId = "desktop")

        assertNotEquals(
            PermissionSyncWire.canonicalPermissionChange(PermissionSyncFixture.RECORD),
            PermissionSyncWire.canonicalPermissionChange(other),
        )
    }

    @Test
    fun theKeyIsDerivedUnderTheLabelOfItsOwn() {
        val derived = PermissionSyncWire.deriveDeviceAuthKey(PermissionSyncFixture.CREDENTIAL)

        // The key is the message of an HMAC under the credential, so the secret that opens
        // the channel and the key that signs a change are two things and not one.
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(PermissionSyncFixture.CREDENTIAL.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val expected = mac.doFinal(PermissionSyncWire.KEY_LABEL.toByteArray(Charsets.UTF_8))
        assertEquals(32, derived.size)
        assertTrue(expected.contentEquals(derived))
        // Another credential derives another key.
        assertFalse(
            derived.contentEquals(PermissionSyncWire.deriveDeviceAuthKey("another-credential")),
        )
    }

    @Test
    fun theSignatureIsTheSignatureOfTheCanonicalBytes() {
        val key = PermissionSyncWire.deriveDeviceAuthKey(PermissionSyncFixture.CREDENTIAL)

        val signature = PermissionSyncWire.signPermissionChange(key, PermissionSyncFixture.RECORD)

        // The signature of the control plane is the base64 of the HMAC of the canonical bytes.
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        val expected = mac.doFinal(PermissionSyncFixture.CANONICAL.toByteArray(Charsets.UTF_8))
        assertEquals(PermissionSyncWire.base64(expected), signature)
        // The base64 of the control plane carries the padding.
        assertEquals(44, signature.length)
        assertTrue(signature.endsWith("="))
    }

    @Test
    fun aChangeThatIsSignedDifferentlyIsNotTheSameChange() {
        val key = PermissionSyncWire.deriveDeviceAuthKey(PermissionSyncFixture.CREDENTIAL)

        val signature = PermissionSyncWire.signPermissionChange(key, PermissionSyncFixture.RECORD)
        val other = PermissionSyncWire.signPermissionChange(
            key,
            PermissionSyncFixture.RECORD.copy(resourceScope = listOf("mcp__x__z")),
        )

        assertNotEquals(signature, other)
    }

    @Test
    fun aStringIsEscapedTheWayJavaScriptEscapesIt() {
        assertEquals("\"a\\\"b\"", PermissionSyncWire.jsonString("a\"b"))
        assertEquals("\"a\\\\b\"", PermissionSyncWire.jsonString("a\\b"))
        assertEquals("\"a\\nb\"", PermissionSyncWire.jsonString("a\nb"))
        assertEquals("\"a\\tb\"", PermissionSyncWire.jsonString("a\tb"))
        assertEquals("\"a\\rb\"", PermissionSyncWire.jsonString("a\rb"))
        assertEquals("\"a\\bb\"", PermissionSyncWire.jsonString("a\bb"))
        assertEquals("\"a\\fb\"", PermissionSyncWire.jsonString("a\u000cb"))
        // A control character is written as an escape with lower case hex.
        assertEquals("\"\\u0001\"", PermissionSyncWire.jsonString("\u0001"))
        assertEquals("\"\\u001f\"", PermissionSyncWire.jsonString("\u001f"))
        // A slash and a character outside the ascii range are written as they are.
        assertEquals("\"a/b\"", PermissionSyncWire.jsonString("a/b"))
        assertEquals("\"ä\"", PermissionSyncWire.jsonString("ä"))
    }

    @Test
    fun aLoneSurrogateIsWrittenAsAnEscape() {
        // A surrogate that stands alone has no bytes of its own, so it is written as an
        // escape on both sides. A pair of surrogates is a character and is written as it is.
        assertEquals("\"\\ud800\"", PermissionSyncWire.jsonString("\ud800"))
        assertEquals("\"\\udfff\"", PermissionSyncWire.jsonString("\udfff"))
        assertEquals("\"😀\"", PermissionSyncWire.jsonString("\ud83d\ude00"))
    }

    @Test
    fun theBodyCarriesExactlyTheFieldsOfTheClosedSchema() {
        val body = PermissionSyncWire.encodeRecord(PermissionSyncFixture.RECORD)
        val root = Json.parseToJsonElement(body) as JsonObject

        assertEquals(
            setOf(
                "schemaVersion",
                "changeId",
                "originDeviceId",
                "installationEpoch",
                "deviceSeq",
                "baseRevision",
                "operation",
                "scope",
                "capability",
                "resourceScope",
                "userActionEvidence",
                "createdAt",
                "syncStatus",
            ),
            root.keys,
        )
        // The scope carries exactly the fields of its kind.
        val scope = root["scope"] as JsonObject
        assertEquals(setOf("kind", "controlSessionId"), scope.keys)
        // The evidence carries exactly its kind.
        val evidence = root["userActionEvidence"] as JsonObject
        assertEquals(setOf("type"), evidence.keys)
    }

    @Test
    fun aRecordOfTheControlPlaneIsReadEvenWhenItCarriesMoreThanThisClientKnows() {
        val body = PermissionSyncWire.encodeRecord(PermissionSyncFixture.RECORD)
            .dropLast(1) + ",\"note\":\"the user wrote something\"}"

        // A record of the control plane is read field by field, so a field of a later
        // version does not hide the change. The control plane itself refuses a record that
        // carries a field its schema does not know, so this client never writes one.
        val record = PermissionSyncWire.decodeRecord(Json.parseToJsonElement(body))
        assertEquals(PermissionSyncFixture.RECORD.changeId, record?.changeId)
        assertFalse(PermissionSyncWire.encodeRecord(record!!).contains("note"))
        // A record that misses a field of the contract is not read at all.
        assertNull(PermissionSyncWire.decodeRecord(Json.parseToJsonElement("{\"changeId\":\"x\"}")))
    }

    @Test
    fun theAnswerOfAPullIsRead() {
        val body = """
            {"installationEpoch":"install-one","lastDeviceSeq":3,"revision":9,"after":7,
             "scopes":[{"scopeKey":"canonical:worker-1","scope":{"kind":"canonical","controlSessionId":"worker-1"},
               "revision":9,"effective":[{"capability":"tool","resourceScope":["mcp__x__y"]}]}],
             "changes":[{"revision":9,"change":${PermissionSyncWire.encodeRecord(PermissionSyncFixture.RECORD)}}],
             "conflicts":[],"confirmedChangeIds":["psc-1a2b3c4d5e6f708192a3b4c5d6e7f809"]}
        """.trimIndent()

        val answer = PermissionSyncWire.decodePull(body)

        assertTrue(answer != null)
        assertEquals("install-one", answer?.installationEpoch)
        assertEquals(3L, answer?.lastDeviceSeq)
        assertEquals(9L, answer?.revision)
        assertEquals(7L, answer?.after)
        assertEquals(1, answer?.scopes?.size)
        assertEquals("canonical:worker-1", answer?.scopes?.first()?.scopeKey)
        assertEquals(listOf("mcp__x__y"), answer?.scopes?.first()?.effective?.first()?.resourceScope)
        assertEquals(1, answer?.changes?.size)
        assertEquals(9L, answer?.changes?.first()?.revision)
        assertEquals(1, answer?.confirmedChangeIds?.size)
        assertFalse(answer?.gap ?: true)
    }

    @Test
    fun theAnswerOfABatchIsReadPartByPart() {
        val body = """
            {"results":[
              {"changeId":"psc-a","status":"synced","code":"applied","retryable":false,"revision":11},
              {"changeId":"psc-b","status":"pending_retry","code":"causal_dependency_pending","retryable":true},
              {"changeId":"psc-c","status":"sync_blocked","code":"schema_incompatible","retryable":false,"reason":"the versions do not fit"}
            ]}
        """.trimIndent()

        val outcomes = PermissionSyncWire.decodeBatch(body)

        assertTrue(outcomes != null)
        assertEquals(3, outcomes?.size)
        assertEquals(PermissionSyncStatus.SYNCED, outcomes?.get(0)?.status)
        assertEquals(PermissionOutcomeCode.APPLIED, outcomes?.get(0)?.code)
        assertEquals(11L, outcomes?.get(0)?.revision)
        assertEquals(PermissionSyncStatus.PENDING_RETRY, outcomes?.get(1)?.status)
        assertTrue(outcomes?.get(1)?.retryable == true)
        assertEquals(PermissionOutcomeCode.SCHEMA_INCOMPATIBLE, outcomes?.get(2)?.code)
        assertFalse(outcomes?.get(2)?.retryable ?: true)
    }

    @Test
    fun anAnswerThatIsNotTheContractIsNotRead() {
        assertNull(PermissionSyncWire.decodePull("not json"))
        assertNull(PermissionSyncWire.decodePull("{\"revision\":1}"))
        assertNull(PermissionSyncWire.decodeBatch("{\"results\":[{\"changeId\":\"x\"}]}"))
        assertNull(PermissionSyncWire.decodeBatch("{}"))
    }

    @Test
    fun aRecordThatDoesNotFitTheContractIsNotSent() {
        val tooLong = PermissionSyncFixture.RECORD.copy(capability = "x".repeat(PermissionSyncWire.MAX_NAME + 1))
        val badId = PermissionSyncFixture.RECORD.copy(changeId = "not an identifier")
        val tooMany = PermissionSyncFixture.RECORD.copy(
            resourceScope = List(PermissionSyncWire.MAX_RESOURCES + 1) { "resource-$it" },
        )

        assertTrue(PermissionSyncFixture.RECORD.isSendable())
        assertFalse(tooLong.isSendable())
        assertFalse(badId.isSendable())
        assertFalse(tooMany.isSendable())
    }

    @Test
    fun theBase64OfTheControlPlaneIsTheBase64OfTheContract() {
        // The bytes of the test vector of the RFC 4231.
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(20) { 0x0b }, "HmacSHA256"))
        val digest = mac.doFinal("Hi There".toByteArray(Charsets.UTF_8))

        assertEquals(
            "sDRMYdjbOFNcqK/OrwvxK4gdwgDJgz2nJuk3bC4yz/c=",
            PermissionSyncWire.base64(digest),
        )
        assertEquals("YQ==", PermissionSyncWire.base64("a".toByteArray(Charsets.UTF_8)))
        assertEquals("YWI=", PermissionSyncWire.base64("ab".toByteArray(Charsets.UTF_8)))
        assertEquals("YWJj", PermissionSyncWire.base64("abc".toByteArray(Charsets.UTF_8)))
    }
}
