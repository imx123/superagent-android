package superagent.android.memory.candidate

import superagent.android.node.NodeJsonWriter

/**
 * The kind of source one candidate carries.
 *
 * The list is the list of the control plane and it is closed. A statement is what the person
 * of this device said; an observation is what the control plane itself recorded about the
 * outside world. **The two never borrow each other's clothes**: an observation is never sent
 * as a statement of the person, and a statement never carries the id of a disposition.
 */
internal enum class MemoryCandidateSourceKind(val wire: String) {
    /** The person of this device confirmed this text. */
    USER_STATEMENT("user_statement"),

    /** The control plane recorded this observation and delivered its disposition id. */
    EXTERNAL_EVENT("external_event"),
}

/**
 * The state one candidate waits in on this device.
 *
 * The states are the states of this queue and not the states of the control plane: a
 * candidate that the control plane took waits there for its own review, and this device
 * never claims that it was approved.
 */
internal enum class MemoryCandidateState(val wire: String) {
    /** The candidate waits to be sent. */
    PENDING("pending"),

    /** The control plane took the candidate; it waits there for its own review. */
    SUBMITTED("submitted"),

    /** The control plane refused the candidate for good; the person has to confirm again. */
    NEEDS_CONFIRMATION("needs_confirmation"),
}

/**
 * One candidate of this device, as it waits in the queue.
 *
 * The entry holds the original intent of the person and the evidence of that intent: the
 * signature the key of this installation made over the exact text and the exact scope. Both
 * are written to the disk before the person is told that the candidate is saved, so a
 * candidate that was confirmed is never lost and never signed again.
 *
 * The entry holds no credential of the node, no private key and no text of another kind.
 */
internal data class MemoryCandidateEntry(
    /** The name of the intent. It is the same for every try of this candidate. */
    val intentId: String,
    /** The installation the candidate was made in. */
    val installationId: String,
    /** The key that signed the candidate. Empty for an observation. */
    val keyId: String,
    /** The kind of the scope of the candidate. */
    val scopeType: String,
    /** The id of the scope of the candidate. */
    val scopeId: String,
    /** The text of the person. Empty for an observation. */
    val content: String,
    /** The signature of the text. Empty for an observation. */
    val signature: String,
    /** The kind of source of the candidate. */
    val sourceKind: MemoryCandidateSourceKind,
    /** The disposition that recorded the observation. Empty for a statement. */
    val dispositionId: String,
    /** The instant the candidate was confirmed, as an ISO instant in UTC. */
    val createdAt: String,
    /** True when the candidate was already sent at least once. */
    val attempted: Boolean,
    /**
     * The name of the last refusal of the control plane, when there was one.
     *
     * It is the name of the refusal and nothing else: no text of the candidate and no answer of
     * the control plane is written down, so the state of the queue may be shown as it is.
     */
    val lastCode: String = "",
) {
    /**
     * The body the control plane accepts.
     *
     * The fields of the body are the fields of the kind of the source and nothing else: a
     * statement carries its key, its text and its signature, and an observation carries the
     * disposition that recorded it and no text at all, because the text of an observation is
     * the business of the control plane.
     */
    fun toRequestBody(): String {
        val body = NodeJsonWriter()
        val source = NodeJsonWriter().apply { put("kind", sourceKind.wire) }
        body.put("intentId", intentId)
        body.put("installationId", installationId)
        when (sourceKind) {
            MemoryCandidateSourceKind.USER_STATEMENT -> {
                body.put("keyId", keyId)
                body.put("scope", scopeObject())
                body.put("content", content)
                body.put("signature", signature)
            }
            MemoryCandidateSourceKind.EXTERNAL_EVENT -> {
                body.put("scope", scopeObject())
                source.put("dispositionId", dispositionId)
            }
        }
        body.put("source", source)
        return body.build()
    }

    /** The scope of the candidate, as the control plane reads it. */
    private fun scopeObject(): NodeJsonWriter {
        val scope = NodeJsonWriter()
        scope.put("type", scopeType)
        scope.put("id", scopeId)
        return scope
    }
}

/**
 * The record of a candidate that is settled.
 *
 * The record keeps what the operator needs for the reconciliation: the name of the intent,
 * the installation and the key it was made under, the scope it was about and how it ended.
 * **It keeps no text and no signature**: the payload of a candidate that was accepted or
 * that was refused for good is not written down a second time.
 */
internal data class MemoryCandidateRecord(
    /** The name of the intent. */
    val intentId: String,
    /** The installation the candidate was made in. */
    val installationId: String,
    /** The key that signed the candidate. Empty for an observation. */
    val keyId: String,
    /** The kind of the scope of the candidate. */
    val scopeType: String,
    /** The id of the scope of the candidate. */
    val scopeId: String,
    /** The kind of source of the candidate. */
    val sourceKind: MemoryCandidateSourceKind,
    /** The disposition that recorded the observation. Empty for a statement. */
    val dispositionId: String,
    /** The instant the candidate was confirmed. */
    val createdAt: String,
    /** How the candidate ended. */
    val state: MemoryCandidateState,
    /** Where the candidate waits at the control plane. Empty when it was refused. */
    val receiptStatus: String,
    /** The name of the refusal of the control plane. Empty when it was accepted. */
    val reason: String,
    /**
     * What the control plane said was decided about the intent, when it said anything.
     *
     * It is one of [MemoryIngressReview] and nothing else, and it is empty when this device never
     * learned: a record of an older build, a record that was never asked about, and a record whose
     * answer was lost all stay empty, and an empty review is shown as unknown. **A record that
     * says `submitted` is not a record that says `approved`**, and a receipt is not a review.
     */
    val review: String = "",
)
