package superagent.android.local.intent

import superagent.android.memory.candidate.MemoryStatementCanonical

/**
 * The bytes one work intent of a person is signed over.
 *
 * The form is fixed by the control plane: a JSON tuple of the version, the domain and the
 * facts of the intent, in one order. The separator of a JSON tuple is unambiguous, because
 * every part is a JSON string and a string that holds a separator holds it escaped, so no two
 * different intents share one signature and a signature of one intent may never be carried by
 * another.
 *
 * **The domain label is its own.** It is not the label of a memory statement, so a signature a
 * person made to remember something is not a signature to hand words to the control plane,
 * whatever else it may be a signature of. The escaping of the strings is the very escaping the
 * memory statements are written with — the bytes are written exactly as `JSON.stringify` writes
 * them — so a single difference in the escaping can never make every signature of this device
 * fail for a reason nobody could see.
 */
internal object WorkIntentCanonical {

    /** The version of this ingress this device speaks. */
    const val VERSION = 1

    /** The domain a signed work intent belongs to. */
    const val DOMAIN = "superagent.control.work-intent.v1"

    /**
     * The bytes of one intent.
     *
     * The order is the order of the control plane: the version, the domain, the node, the
     * installation, the key, the UUID of the intent, the words of the person and the instant
     * the person confirmed them. The node is part of it, so a signature of one device is not a
     * signature of another one, and the instant is part of it, so a signature that was kept
     * cannot be replayed later as a fresh intent.
     */
    fun input(
        nodeId: String,
        installationId: String,
        keyId: String,
        intentId: String,
        text: String,
        createdAt: String,
    ): String {
        val parts = ArrayList<String>(8)
        parts += VERSION.toString()
        parts += MemoryStatementCanonical.jsonString(DOMAIN)
        parts += MemoryStatementCanonical.jsonString(nodeId)
        parts += MemoryStatementCanonical.jsonString(installationId)
        parts += MemoryStatementCanonical.jsonString(keyId)
        parts += MemoryStatementCanonical.jsonString(intentId)
        parts += MemoryStatementCanonical.jsonString(text)
        parts += MemoryStatementCanonical.jsonString(createdAt)
        return "[" + parts.joinToString(separator = ",") + "]"
    }
}
