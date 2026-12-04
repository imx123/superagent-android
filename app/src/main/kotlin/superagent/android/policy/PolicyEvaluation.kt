package superagent.android.policy

/**
 * The rules that turn the changes of a store into the decisions of the policy.
 *
 * The rules are pure: they read a list of changes and answer a question. They never touch the
 * disk, never talk to the control plane and never change anything, so the truth of the policy
 * can be checked without a device.
 *
 * The rules fail closed. A question that no change answers is denied, a change that revokes
 * wins over a policy of the control plane that allows, and a grant of this device never
 * carries the authority of the control plane unless the scope of this device says so.
 */
internal object PolicyEvaluation {

    /**
     * The decision for one capability of one session.
     *
     * The changes of the session are the ones of its own namespace, so a change of a local
     * task is never read for a canonical session and the other way round.
     */
    fun decide(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String?,
        changes: List<PolicyChange>,
        canonical: CanonicalPolicyProvider,
        configuration: PolicyScopeConfiguration,
        clock: PolicyClock = PolicyClock.system(),
    ): PolicyDecision {
        val local = decidingChange(session, capability, subject, changes)

        if (local != null && !inForce(local, clock)) {
            // The last word of the session is an allow whose term ran out. It is a hard limit:
            // the decision does not fall back to an older allow, to the policy of the control
            // plane or to anything else, so an expired grant can never carry a call of a
            // session, whatever the role, the Mandate or the ticket of the work say.
            return PolicyDecision.denied(PolicyReason.EXPIRED, PolicySource.LOCAL_CHANGE, local)
        }

        if (session.namespace == PolicySessionNamespace.LOCAL) {
            // A local task is separate from the control plane. Only the authority of this
            // device grants it, and the policy of the control plane never reaches it.
            if (local == null) {
                return PolicyDecision.denied(PolicyReason.DENY_BY_DEFAULT, PolicySource.DEFAULT)
            }
            if (local.effect == PolicyEffect.DENY) {
                return PolicyDecision.denied(PolicyReason.LOCAL_REVOKE, PolicySource.LOCAL_CHANGE, local)
            }
            if (local.authority != PolicyAuthority.LOCAL) {
                // The authority of the control plane is not the authority of a local task.
                return PolicyDecision.denied(PolicyReason.AUTHORITY_MISMATCH, PolicySource.LOCAL_CHANGE, local)
            }
            return PolicyDecision.allowed(PolicyReason.LOCAL_GRANT, PolicySource.LOCAL_CHANGE, local)
        }

        // A canonical session.
        if (local != null && local.effect == PolicyEffect.DENY) {
            // The revoke of the user of this device wins over everything the control plane
            // allows, so a later call of the session is stopped right away.
            return PolicyDecision.denied(PolicyReason.LOCAL_REVOKE, PolicySource.LOCAL_CHANGE, local)
        }
        if (local != null && local.effect == PolicyEffect.ALLOW && local.authority == PolicyAuthority.CANONICAL) {
            // A change that carries the authority of the control plane is a decision of the
            // control plane, so it decides.
            return PolicyDecision.allowed(PolicyReason.CANONICAL_CHANGE, PolicySource.LOCAL_CHANGE, local)
        }

        val remote = try {
            canonical.decide(session, capability, subject)
        } catch (failure: Exception) {
            // A policy of the control plane that cannot be read is no policy at all.
            PolicyDecision.denied(PolicyReason.DENY_BY_DEFAULT, PolicySource.DEFAULT)
        }
        if (remote.allowed) {
            return PolicyDecision.allowed(PolicyReason.CANONICAL_POLICY, PolicySource.CANONICAL_POLICY)
        }

        if (local != null && local.effect == PolicyEffect.ALLOW) {
            if (configuration.localGrantConfersCanonicalAuthority) {
                // The scope of this device is configured to let the grant of the user of this
                // device stand in for the authority of the control plane.
                return PolicyDecision.allowed(
                    PolicyReason.LOCAL_GRANT_CONFERS_CANONICAL,
                    PolicySource.LOCAL_CHANGE,
                    local,
                )
            }
            // The grant of the user of this device does not carry the authority of the control
            // plane, so it cannot grant a canonical session on its own.
            return PolicyDecision.denied(PolicyReason.LOCAL_GRANT_IS_NOT_CANONICAL, PolicySource.LOCAL_CHANGE, local)
        }
        return PolicyDecision.denied(remote.reason, PolicySource.DEFAULT)
    }

    /**
     * True when the change is in force at the moment of the clock.
     *
     * A change without an expiry is always in force, so a grant of an earlier build keeps the
     * meaning it always had. A deny is always in force as well: a revoke never runs out, so a
     * deny that carried an expiry on the disk is read as the deny it is and never as an allow
     * that comes back. An allow with an expiry is in force until that instant and not at it, so
     * the moment the term is over the grant is over.
     *
     * An expiry that cannot be read as an instant is never in force. The store refuses such a
     * value when it is written and refuses the line when it is read, so this is the last line of
     * defence and not the rule a decision relies on.
     */
    fun inForce(change: PolicyChange, clock: PolicyClock = PolicyClock.system()): Boolean {
        val expiresAt = change.expiresAt ?: return true
        if (change.effect != PolicyEffect.ALLOW) return true
        val at = PolicyExpiry.millisOf(expiresAt) ?: return false
        return clock.nowMillis() < at
    }

    /**
     * The change that decides one capability of one session.
     *
     * The blanket of the session is a change of the session itself, so it reaches every
     * capability. A change with a subject is about that subject only, and a change without one
     * is about all of them. The change with the highest revision is the last word, so a later
     * change of the user of this device wins over an earlier one.
     */
    fun decidingChange(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String?,
        changes: List<PolicyChange>,
    ): PolicyChange? {
        val candidates = changes.filter { change ->
            change.namespace == session.namespace &&
                change.sessionId == session.sessionId &&
                (change.capability == PolicyCapability.SESSION || change.capability == capability) &&
                (change.subject == null || change.subject == subject)
        }
        return candidates.maxWithOrNull(compareBy({ it.revision }, { it.changeId }))
    }

    /**
     * The subjects one session knows for one capability.
     *
     * The list holds the subjects of the changes of the session and the empty subject, so the
     * blanket of the capability is always part of the effective policy.
     */
    fun subjectsOf(session: PolicySessionKey, capability: PolicyCapability, changes: List<PolicyChange>): List<String?> {
        val subjects = LinkedHashSet<String?>()
        subjects.add(null)
        for (change in changes) {
            if (change.namespace != session.namespace) continue
            if (change.sessionId != session.sessionId) continue
            if (change.capability != capability && change.capability != PolicyCapability.SESSION) continue
            subjects.add(change.subject)
        }
        return subjects.toList()
    }
}
