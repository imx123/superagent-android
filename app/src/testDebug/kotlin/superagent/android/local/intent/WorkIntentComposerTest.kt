package superagent.android.local.intent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.memory.candidate.MemoryBase64Url
import superagent.android.memory.candidate.MemoryInstallation
import superagent.android.memory.candidate.MemoryStatementKey

/**
 * The preparation of the intents of this device.
 *
 * The checks hold the two things the preparation promises: the words the person confirms are the
 * words that are signed and the words that are sent, and the signature is made once, over the
 * exact bytes the control plane builds again.
 */
class WorkIntentComposerTest {

    /** A key of the test: it records the bytes it was asked to sign and hands back a fixed signature. */
    private class RecordingKey : MemoryStatementKey {
        val signed = ArrayList<String>()
        override fun publicKeyDer(): ByteArray = byteArrayOf(1, 2, 3)
        override fun keyId(): String = "key-one"
        override fun sign(input: String): ByteArray {
            signed += input
            return byteArrayOf(0x21, 0x07, 0x01)
        }
        override fun ensureKey(): ByteArray = publicKeyDer()
        override fun replaceKey(): ByteArray = publicKeyDer()
        override fun hasKey(): Boolean = true
    }

    private val installation = MemoryInstallation("install-one", "key-one", "cHVibGlj")

    @Test
    fun theWordsAreTrimmedOnceAndSignedAsTheyAreSent() {
        val key = RecordingKey()
        val entry = WorkIntentComposer.intent(
            nodeId = "node-a",
            installation = installation,
            draft = WorkIntentDraft(intentId = "11111111-1111-4111-8111-111111111111",
                text = WorkIntentComposer.trimText("  请把周五的评审挪到下午三点\n")),
            key = key,
            createdAt = "2026-12-04T10:00:00.000Z",
        )

        // The words the person confirmed are the words that were signed and the words that are sent.
        assertEquals("请把周五的评审挪到下午三点", entry.text)
        assertEquals(1, key.signed.size)
        assertEquals(
            WorkIntentCanonical.input("node-a", "install-one", "key-one", "11111111-1111-4111-8111-111111111111",
                "请把周五的评审挪到下午三点", "2026-12-04T10:00:00.000Z"),
            key.signed.single(),
        )
        assertEquals(MemoryBase64Url.encode(byteArrayOf(0x21, 0x07, 0x01)), entry.signature)
        assertFalse(entry.attempted)
    }

    @Test
    fun theBodyCarriesTheConfirmationAndNothingElse() {
        val entry = WorkIntentComposer.intent(
            nodeId = "node-a",
            installation = installation,
            draft = WorkIntentDraft("11111111-1111-4111-8111-111111111111", "请把周五的评审挪到下午三点"),
            key = RecordingKey(),
            createdAt = "2026-12-04T10:00:00.000Z",
        )

        val body = entry.toRequestBody()
        assertEquals(
            "{\"intentId\":\"11111111-1111-4111-8111-111111111111\",\"installationId\":\"install-one\"," +
                "\"keyId\":\"key-one\",\"text\":\"请把周五的评审挪到下午三点\"," +
                "\"createdAt\":\"2026-12-04T10:00:00.000Z\",\"signature\":\"IQcB\"}",
            body,
        )
        // A device may not smuggle a target, a model, a scope or an attachment past this door.
        for (field in listOf("targetNodeId", "model", "scope", "attachments", "projectId")) {
            assertFalse(body.contains(field))
        }
    }

    @Test
    fun everyIntentHasAUuidOfItsOwn() {
        val first = WorkIntentComposer.newIntentId()
        val second = WorkIntentComposer.newIntentId()
        assertTrue(Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$").matches(first))
        assertFalse(first == second)
    }

    @Test
    fun onlyWordsTheControlPlaneAcceptsAreAcceptable() {
        assertTrue(WorkIntentComposer.isAcceptableText("请把周五的评审挪到下午三点"))
        assertFalse(WorkIntentComposer.isAcceptableText(""))
        assertFalse(WorkIntentComposer.isAcceptableText(" 还没去掉空白 "))
        assertFalse(WorkIntentComposer.isAcceptableText("a".repeat(WorkIntentComposer.MAX_TEXT + 1)))
        assertFalse(WorkIntentComposer.isAcceptableText("带" + 0.toChar() + "NUL"))
    }
}
