package superagent.android.local.intent

import java.util.UUID
import superagent.android.memory.candidate.MemoryBase64Url
import superagent.android.memory.candidate.MemoryInstallation
import superagent.android.memory.candidate.MemoryStatementKey

/**
 * The words of the person of this device, prepared and waiting for their signature.
 *
 * The draft holds the words exactly as they will be sent: the outer whitespace is already gone,
 * so the control plane receives the very bytes the signature was made over.
 */
internal data class WorkIntentDraft(
    /** The UUID of the intent. It is the same for every try of this intent. */
    val intentId: String,
    /** The words of the person, without the outer whitespace. */
    val text: String,
)

/**
 * The preparation of the intents of this device.
 *
 * The preparation is a pure function of the node, of the installation, of the words and of the
 * instant: the same inputs give the same bytes, and those bytes are the ones the control plane
 * builds again when it checks the signature.
 *
 * **The preparation never decides whether an intent is allowed.** It only says what the person
 * confirmed; whether this device may hand it to that control plane is decided by the control
 * plane, which holds the key of this installation and nobody else.
 */
internal object WorkIntentComposer {

    /** The most characters the words may hold, the limit of the control plane. */
    const val MAX_TEXT = 4000

    private val outerWhitespace = Regex("^[\\s\\p{Z}\\uFEFF]+|[\\s\\p{Z}\\uFEFF]+$")

    /**
     * A new UUID for an intent.
     *
     * The UUID is stable for the whole life of an intent: a retry of the same intent carries the
     * very same UUID, so the control plane never hands the words to the Router a second time.
     */
    fun newIntentId(): String = UUID.randomUUID().toString()

    /**
     * The words of an intent, as they are signed and as they are sent.
     *
     * The outer whitespace is removed here and nowhere else, so the words the person confirms are
     * the words that are signed and the words that are sent. The control plane refuses words that
     * still carry the whitespace of the input.
     */
    fun trimText(text: String): String = outerWhitespace.replace(text, "")

    /** True when the words are words the control plane accepts. */
    fun isAcceptableText(text: String): Boolean =
        text.length in 1..MAX_TEXT && trimText(text) == text && !text.contains('\u0000')

    /**
     * The bytes one intent is signed over.
     *
     * The bytes are the tuple of the control plane: the version, the domain, the node, the
     * installation, the key, the UUID, the words and the instant.
     */
    fun canonicalInput(
        nodeId: String,
        installationId: String,
        keyId: String,
        intentId: String,
        text: String,
        createdAt: String,
    ): String = WorkIntentCanonical.input(
        nodeId = nodeId,
        installationId = installationId,
        keyId = keyId,
        intentId = intentId,
        text = text,
        createdAt = createdAt,
    )

    /**
     * Signs the intent of the person and returns the entry that waits in the queue.
     *
     * The signature is made over the exact words, the exact UUID and the exact instant of the
     * draft, so the control plane can build the same bytes again and check it. **The signature is
     * made once**: an intent that waits in the queue keeps the signature it was given and is never
     * signed again, so the identity of an intent never changes behind the back of the user.
     *
     * The key is the key the person already registered for the memory statements of this
     * installation — the very key the operator registered — and the domain label of the bytes is
     * this door's own, so a signature of one door is never a signature of the other.
     */
    fun intent(
        nodeId: String,
        installation: MemoryInstallation,
        draft: WorkIntentDraft,
        key: MemoryStatementKey,
        createdAt: String,
    ): WorkIntentEntry {
        val input = canonicalInput(
            nodeId = nodeId,
            installationId = installation.installationId,
            keyId = installation.keyId,
            intentId = draft.intentId,
            text = draft.text,
            createdAt = createdAt,
        )
        val signature = MemoryBase64Url.encode(key.sign(input))
        return WorkIntentEntry(
            intentId = draft.intentId,
            installationId = installation.installationId,
            keyId = installation.keyId,
            text = draft.text,
            signature = signature,
            createdAt = createdAt,
            attempted = false,
        )
    }
}
