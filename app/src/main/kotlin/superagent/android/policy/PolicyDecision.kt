package superagent.android.policy

/**
 * Where a decision of the policy came from.
 *
 * The source tells the reader of a decision whether it was made by the user of this device, by
 * the control plane or by the default of the store. It never carries the values the decision
 * was made of, so a decision can be shown without leaking anything.
 */
internal enum class PolicySource(val wire: String) {
    /** Nothing decided, so the default of the store applies. */
    DEFAULT("default"),

    /** A change of the user of this device decided. */
    LOCAL_CHANGE("local-change"),

    /** The policy of the control plane decided. */
    CANONICAL_POLICY("canonical-policy"),
}

/**
 * The reasons a decision can have.
 *
 * The reasons are codes, never texts. A reason never names a session, a package, an endpoint or
 * a credential, so a reason can be logged and can be shown to the user without a leak.
 */
internal object PolicyReason {
    /** Nothing grants the decision, so it is denied. */
    const val DENY_BY_DEFAULT = "deny-by-default"

    /** The user of this device revoked the decision. */
    const val LOCAL_REVOKE = "local-revoke"

    /** The user of this device granted the decision. */
    const val LOCAL_GRANT = "local-grant"

    /** The grant of the user of this device does not carry the authority of the control plane. */
    const val LOCAL_GRANT_IS_NOT_CANONICAL = "local-grant-is-not-canonical"

    /** The scope of this device says that the local grant may stand in for the control plane. */
    const val LOCAL_GRANT_CONFERS_CANONICAL = "local-grant-confers-canonical"

    /** The authority of the change does not match the namespace of the session. */
    const val AUTHORITY_MISMATCH = "authority-mismatch"

    /** A change that carries the authority of the control plane decided. */
    const val CANONICAL_CHANGE = "canonical-change"

    /** The policy of the control plane decided. */
    const val CANONICAL_POLICY = "canonical-policy"

    /** The store could not be read, so the decision is denied. */
    const val STORE_UNREADABLE = "store-unreadable"

    /** The allow that decided ran out, so the decision is denied. */
    const val EXPIRED = "grant-expired"
}

/**
 * One decision of the policy.
 *
 * The decision is the answer to one question: may this session do this one thing? It is a
 * plain answer with the reason of it and with the change that made it, when a change made it.
 */
internal data class PolicyDecision(
    /** True when the session may do the thing. */
    val allowed: Boolean,
    /** The effect of the decision. */
    val effect: PolicyEffect,
    /** The code of the reason of the decision. */
    val reason: String,
    /** Where the decision came from. */
    val source: PolicySource,
    /** The revision of the change that decided, or null when no change decided. */
    val revision: Long? = null,
    /** The identity of the change that decided, or null when no change decided. */
    val changeId: String? = null,
) {
    companion object {
        /** A decision that allows the thing. */
        fun allowed(reason: String, source: PolicySource, change: PolicyChange? = null): PolicyDecision =
            PolicyDecision(
                allowed = true,
                effect = PolicyEffect.ALLOW,
                reason = reason,
                source = source,
                revision = change?.revision,
                changeId = change?.changeId,
            )

        /** A decision that denies the thing. */
        fun denied(reason: String, source: PolicySource, change: PolicyChange? = null): PolicyDecision =
            PolicyDecision(
                allowed = false,
                effect = PolicyEffect.DENY,
                reason = reason,
                source = source,
                revision = change?.revision,
                changeId = change?.changeId,
            )
    }
}

/**
 * One entry of the effective policy of a session.
 *
 * An entry is one capability of one session with the subject it is about, the decision that
 * holds for it and the change that made the decision, when a change made it.
 */
internal data class PolicyEntry(
    /** The capability of the entry. */
    val capability: PolicyCapability,
    /** The subject of the capability, or null when the entry is about all of them. */
    val subject: String?,
    /** The decision that holds for the capability and the subject. */
    val decision: PolicyDecision,
    /** The change that made the decision, or null when no change made it. */
    val change: PolicyChange?,
)

/**
 * The exact effective policy of one session.
 *
 * The snapshot names the scope it belongs to, so a snapshot of one account is never read for
 * another one. It holds one entry for every capability of the session and for every subject
 * that the session knows, so a reader never has to guess what holds for a session.
 */
internal data class PolicySnapshot(
    /** The session the snapshot is about. */
    val session: PolicySessionKey,
    /** The scope the snapshot belongs to. */
    val scope: PolicyAppScope,
    /** The entries of the snapshot. */
    val entries: List<PolicyEntry>,
    /** The highest revision of the changes of the session, or zero when it has none. */
    val lastRevision: Long,
) {
    /** The decision of one capability and one subject of the session. */
    fun decision(capability: PolicyCapability, subject: String? = null): PolicyDecision =
        entries.firstOrNull { it.capability == capability && it.subject == subject }?.decision
            ?: PolicyDecision.denied(PolicyReason.DENY_BY_DEFAULT, PolicySource.DEFAULT)
}
