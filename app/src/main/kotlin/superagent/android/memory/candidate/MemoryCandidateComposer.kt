package superagent.android.memory.candidate

import java.util.UUID

/**
 * The statement of the person of this device, prepared and waiting for its signature.
 *
 * The draft holds the text exactly as it will be sent: the outer whitespace is already gone, so
 * the control plane receives the very bytes the signature was made over.
 */
internal data class MemoryStatementDraft(
    /** The name of the intent. It is the same for every try of this candidate. */
    val intentId: String,
    /** The kind of the scope of the statement. */
    val scopeType: String,
    /** The id of the scope of the statement. */
    val scopeId: String,
    /** The text of the person, without the outer whitespace. */
    val content: String,
)

/**
 * The preparation of the candidates of this device.
 *
 * The preparation is a pure function of the node, of the installation, of the scope and of the
 * text of the person: the same inputs give the same bytes, and those bytes are the ones the
 * control plane builds again when it checks the signature.
 *
 * **The preparation never decides whether a statement is allowed.** It only says what the person
 * confirmed and in which scope; whether this device may speak about that scope is decided by the
 * control plane, which holds the records of that scope and nobody else.
 */
internal object MemoryCandidateComposer {

    /** The most characters one statement may hold, the limit of the control plane. */
    const val MAX_CONTENT = 1000
    private val outerWhitespace = Regex("^[\\s\\p{Z}\\uFEFF]+|[\\s\\p{Z}\\uFEFF]+$")

    /**
     * A new name for an intent.
     *
     * The name is stable for the whole life of a candidate: a retry of the same candidate
     * carries the very same name, so the control plane never writes a second candidate for one
     * statement of the person.
     */
    fun newIntentId(): String = "mem-" + UUID.randomUUID().toString()

    /**
     * The text of a statement, as it is signed and as it is sent.
     *
     * The outer whitespace is removed here and nowhere else, so the text the person confirms is
     * the text that is signed and the text that is sent. The control plane refuses a statement
     * whose text still carries the whitespace of the input.
     */
    fun trimContent(text: String): String = outerWhitespace.replace(text, "")

    /** True when the text is a statement the control plane accepts. */
    fun isAcceptableContent(text: String): Boolean = text.length in 1..MAX_CONTENT && trimContent(text) == text

    /**
     * The bytes one statement is signed over.
     *
     * The bytes are the tuple of the control plane: the version, the domain, the node, the
     * installation, the key, the intent, the kind of the scope, the id of the scope and the text
     * of the person. The node is part of it, so a signature of one node is not a signature of
     * another one.
     */
    fun canonicalInput(
        nodeId: String,
        installationId: String,
        keyId: String,
        intentId: String,
        scopeType: String,
        scopeId: String,
        content: String,
    ): String = MemoryStatementCanonical.input(
        nodeId = nodeId,
        installationId = installationId,
        keyId = keyId,
        intentId = intentId,
        scopeType = scopeType,
        scopeId = scopeId,
        content = content,
    )

    /**
     * Signs the statement of the person and returns the candidate that waits in the queue.
     *
     * The signature is made over the exact text and the exact scope of the draft, so the control
     * plane can build the same bytes again and check it. **The signature is made once**: a
     * candidate that waits in the queue keeps the signature it was given and is never signed
     * again, so the identity of a statement never changes behind the back of the user.
     */
    fun statement(
        nodeId: String,
        installation: MemoryInstallation,
        draft: MemoryStatementDraft,
        key: MemoryStatementKey,
        createdAt: String,
    ): MemoryCandidateEntry {
        val input = canonicalInput(
            nodeId = nodeId,
            installationId = installation.installationId,
            keyId = installation.keyId,
            intentId = draft.intentId,
            scopeType = draft.scopeType,
            scopeId = draft.scopeId,
            content = draft.content,
        )
        val signature = MemoryBase64Url.encode(key.sign(input))
        return MemoryCandidateEntry(
            intentId = draft.intentId,
            installationId = installation.installationId,
            keyId = installation.keyId,
            scopeType = draft.scopeType,
            scopeId = draft.scopeId,
            content = draft.content,
            signature = signature,
            sourceKind = MemoryCandidateSourceKind.USER_STATEMENT,
            dispositionId = "",
            createdAt = createdAt,
            attempted = false,
        )
    }

    /**
     * The candidate of an observation the control plane already recorded.
     *
     * An observation carries no text and no signature: the text of an observation is derived by
     * the control plane from the disposition that recorded it, and a device may not say it. The
     * candidate names the disposition and nothing else, so the source of an observation never
     * borrows the clothes of a statement of the person.
     */
    fun observation(
        installation: MemoryInstallation,
        intentId: String,
        scopeType: String,
        scopeId: String,
        dispositionId: String,
        createdAt: String,
    ): MemoryCandidateEntry = MemoryCandidateEntry(
        intentId = intentId,
        installationId = installation.installationId,
        keyId = "",
        scopeType = scopeType,
        scopeId = scopeId,
        content = "",
        signature = "",
        sourceKind = MemoryCandidateSourceKind.EXTERNAL_EVENT,
        dispositionId = dispositionId,
        createdAt = createdAt,
        attempted = false,
    )
}
