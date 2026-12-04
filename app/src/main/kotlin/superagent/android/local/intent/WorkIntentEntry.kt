package superagent.android.local.intent

import superagent.android.node.NodeJsonWriter

/**
 * The state one intent waits in on this device.
 *
 * The states are the states of this queue and not the states of the control plane: an intent
 * the control plane took is **not** a Ticket, an Assignment or a task that ran, and this device
 * never claims more than the receipt said.
 */
internal enum class WorkIntentState(val wire: String) {
    /** The intent waits on this device to be sent. */
    PENDING("pending"),

    /** The control plane holds the intent. What became of it is in the receipt, and nothing else. */
    ACCEPTED("accepted"),

    /** The control plane refused the intent for good; the person has to confirm it again under a new UUID. */
    NEEDS_CONFIRMATION("needs_confirmation"),
}

/**
 * One intent of this device, as it waits in the queue.
 *
 * The entry holds the original intent of the person and the evidence of that intent: the
 * signature the key of this installation made over the exact words, the exact UUID and the exact
 * instant. Both are written to the disk before the person is told that it is saved, so an intent
 * that was confirmed is never lost and never signed again.
 *
 * The entry holds no credential of the node and no private key.
 */
internal data class WorkIntentEntry(
    /** The UUID of the intent. It is the same for every try of this intent. */
    val intentId: String,
    /** The installation the intent was made in. */
    val installationId: String,
    /** The key that signed the intent. */
    val keyId: String,
    /** The words of the person, without the outer whitespace. */
    val text: String,
    /** The signature of those words, of that UUID and of that instant. */
    val signature: String,
    /** The instant the person confirmed the words, as an ISO instant in UTC. */
    val createdAt: String,
    /** True when the intent was already sent at least once. */
    val attempted: Boolean,
    /**
     * The name of the last refusal of the control plane, when there was one.
     *
     * It is the name of the refusal and nothing else: no words and no answer of the control plane
     * is written down, so the state of the queue may be shown to the user as it is.
     */
    val lastCode: String = "",
) {
    /**
     * The body the control plane accepts.
     *
     * The fields of the body are the fields of the confirmation and nothing else: a device may
     * not smuggle a target, a model, a scope or an attachment of its own making past a door that
     * was written for one thing.
     */
    fun toRequestBody(): String {
        val body = NodeJsonWriter()
        body.put("intentId", intentId)
        body.put("installationId", installationId)
        body.put("keyId", keyId)
        body.put("text", text)
        body.put("createdAt", createdAt)
        body.put("signature", signature)
        return body.build()
    }
}

/**
 * The record of an intent that is settled.
 *
 * The record keeps what the person needs to see what happened: the UUID, the installation and
 * the key it was made under, the instant it was confirmed, and what the control plane really
 * said. **It keeps no words and no signature**: the words of a person are written down once, in
 * the queue of the control plane, and not a second time on this device after the intent left.
 */
internal data class WorkIntentRecord(
    /** The UUID of the intent. */
    val intentId: String,
    /** The installation the intent was made in. */
    val installationId: String,
    /** The key that signed the intent. */
    val keyId: String,
    /** The instant the person confirmed the words. */
    val createdAt: String,
    /** How the intent ended on this device. */
    val state: WorkIntentState,
    /**
     * How far the intent got at the control plane: `pending`, `dispatched`, `failed`,
     * `unconfirmed` or `unknown`.
     *
     * It is the word of the control plane's own durable data and never a guess of this device.
     * `dispatched` never means that a Ticket exists; a Ticket exists only when [ticketId] names
     * one.
     */
    val dispatch: String,
    /** Which way the words went: `fast`, `model` or `unknown`. */
    val path: String,
    /** The durable state word of the control plane, or `unknown`. */
    val queue: String,
    /** The Ticket the control plane's own rules created or addressed, when there really is one. */
    val ticketId: String,
    /** The name of the refusal, when the intent was refused for good. */
    val reason: String,
    /** When this device settled the intent. */
    val settledAt: String,
)
