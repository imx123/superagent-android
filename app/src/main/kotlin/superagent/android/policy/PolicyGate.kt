package superagent.android.policy

/**
 * The read only view of the policy of this device.
 *
 * The gate is the only part of the policy that a runtime ever sees. It answers questions and
 * it never changes anything: it has no method that writes a change, no method that grants and
 * no method that revokes. A runtime that holds a gate can therefore never change the policy of
 * a session, not even for itself.
 *
 * The gate is injected, so the runtime of a session, the local task controller and the phone
 * use gateway all read the same policy and all fail closed when the store cannot be read.
 */
internal interface PolicyGate {

    /**
     * The decision for one capability of one session.
     *
     * The decision is deny by default: a capability that no change and no policy of the
     * control plane allows is denied. The subject narrows the question to one value of the
     * capability, for example one package of the phone use.
     */
    fun decide(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String? = null,
    ): PolicyDecision

    /**
     * The exact effective policy of one session.
     *
     * The snapshot holds one entry for every capability of the session and for every subject
     * the session knows, so a reader sees the truth of the session and never a guess.
     */
    fun effectivePolicy(session: PolicySessionKey): PolicySnapshot

    /** The sessions the store knows a change of. */
    fun knownSessions(): List<PolicySessionKey>

    /**
     * The local override of one session, or null when the device holds none.
     *
     * The override is the change of the user of this device with the highest revision for the
     * blanket of the session. A revoke of the session is such an override, and it survives
     * everything the control plane says: the runtime of a session may narrow the session, but
     * it may not lift this override and it may not unlock a tool with it.
     *
     * The override is a change of the device, so it is read here and never written.
     */
    fun localOverride(session: PolicySessionKey): PolicyChange?
}

/**
 * The policy of the control plane over the canonical sessions.
 *
 * The control plane has no say over the local tasks of this device, so a local session never
 * reaches this provider. The provider is read only: the control plane never writes the store
 * of this device through it, and the store never writes to the control plane through it.
 *
 * The provider of this phase denies everything. The control plane does not send a policy yet,
 * and the phase that syncs it is not built, so the honest answer of the provider today is a
 * refusal.
 */
internal fun interface CanonicalPolicyProvider {

    /** The decision of the control plane for one capability of one session. */
    fun decide(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String?,
    ): PolicyDecision

    companion object {
        /**
         * The provider of this phase.
         *
         * The control plane sends no policy yet, so every decision of this provider is a
         * refusal. The store therefore denies everything that no local change of the user of
         * this device allows.
         */
        fun denyAll(): CanonicalPolicyProvider = CanonicalPolicyProvider { _, _, _ ->
            PolicyDecision.denied(PolicyReason.DENY_BY_DEFAULT, PolicySource.DEFAULT)
        }
    }
}

/**
 * The configuration of the scope of the policy.
 *
 * The configuration says how far the authority of this device reaches. The default is the
 * narrow one: a grant of the user of this device stays inside this device and never stands in
 * for the authority of the control plane.
 */
internal data class PolicyScopeConfiguration(
    /**
     * True when a positive grant of the user of this device may stand in for the authority of
     * the control plane over a canonical session.
     *
     * It is false by default. A grant of this device is a decision of the user of this device,
     * and it is a decision about this device, so it does not carry the authority of an account
     * unless the scope of this device is configured to say so.
     */
    val localGrantConfersCanonicalAuthority: Boolean = false,
)

/**
 * The decision of the policy for one backend tool of one session.
 *
 * The tool of a session of the control plane is decided under the capability of the tools and
 * the subject of the qualified name of the tool, so the grant of one tool is never read for
 * another tool of the same session.
 */
internal fun PolicyGate.decideTool(session: PolicySessionKey, qualifiedTool: String): PolicyDecision =
    decide(session, PolicyCapability.TOOL, qualifiedTool)
