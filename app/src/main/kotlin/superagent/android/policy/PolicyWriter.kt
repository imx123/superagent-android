package superagent.android.policy

/**
 * The privileged writer of the policy store.
 *
 * The writer is the only way to change the policy of this device. It is held by the trusted
 * code of the user: the screen of the policy and the operator of the local tasks. A runtime of
 * a session never holds a writer, it only holds the read only gate, so a session can never
 * grant itself anything and can never revoke anything for another session.
 *
 * The writer gives every change a stable identity and a revision, so the order of the changes
 * of a store is the order of their revisions.
 */
internal interface PolicyWriter {

    /**
     * Records one change.
     *
     * The result is a refusal when the request cannot be honoured, for example a grant of the
     * blanket of a session, which would let a session do everything at once.
     */
    fun record(request: PolicyChangeRequest): PolicyWriteResult
}

/**
 * The outcome of a write of the policy.
 *
 * The outcome never carries a secret and never carries the content of a session of the control
 * plane. A refusal carries a code, so the screen can show what happened without a leak.
 */
internal sealed interface PolicyWriteResult {

    /** The change was written to the store. */
    data class Recorded(val change: PolicyChange) : PolicyWriteResult

    /** The change was refused and nothing was written. */
    data class Refused(val reason: String) : PolicyWriteResult
}

/**
 * The reasons a write of the policy can be refused.
 *
 * The reasons are codes, never texts, and they never name a session or a value of a session.
 */
internal object PolicyWriteRefusal {
    /** The blanket of a session may only be revoked, never granted. */
    const val BLANKET_ALLOW_REFUSED = "blanket-allow-refused"

    /** The subject of the change is empty. */
    const val SUBJECT_REFUSED = "subject-refused"

    /** The store could not be written. */
    const val STORE_UNWRITABLE = "store-unwritable"
}

/**
 * The operator of the policy of this device.
 *
 * The operator is the handle of the trusted code of the user. It holds the privileged writer
 * and it offers the two actions the user needs: a revoke and a grant. Every action names the
 * session it is about, so an action never reaches another session than the one the user
 * selected.
 */
internal class PolicyOperator internal constructor(private val writer: PolicyWriter) {

    /**
     * Revokes one capability of one session.
     *
     * The revoke of the blanket of the session stops everything the session may do, whatever
     * the control plane allows. The revoke of one capability stops only that capability.
     */
    fun revoke(
        session: PolicySessionKey,
        capability: PolicyCapability = PolicyCapability.SESSION,
        subject: String? = null,
        note: String = "",
    ): PolicyWriteResult = writer.record(
        PolicyChangeRequest(
            session = session,
            capability = capability,
            subject = subject,
            effect = PolicyEffect.DENY,
            authority = PolicyAuthority.LOCAL,
            note = note,
        ),
    )

    /**
     * Grants one capability of one session.
     *
     * The blanket of a session is never granted, so a grant always names the capability it
     * grants. A grant of this device never carries the authority of the control plane: it
     * grants a local task, and it does not grant a canonical session unless the scope of this
     * device is configured to say so.
     */
    fun allow(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String? = null,
        note: String = "",
    ): PolicyWriteResult = writer.record(
        PolicyChangeRequest(
            session = session,
            capability = capability,
            subject = subject,
            effect = PolicyEffect.ALLOW,
            authority = PolicyAuthority.LOCAL,
            note = note,
        ),
    )

    /**
     * Grants one capability of one session, because the user of this device asked for it.
     *
     * The change carries the origin of the trusted screen of the policy, so the sync of the
     * permissions may read it as a decision of the user. Every other way into the store
     * carries another origin, so a program never becomes a decision of the user.
     */
    fun allowByUser(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String? = null,
        note: String = "",
        syncBaseRevision: Long? = null,
    ): PolicyWriteResult = writer.record(
        PolicyChangeRequest(
            session = session,
            capability = capability,
            subject = subject,
            effect = PolicyEffect.ALLOW,
            authority = PolicyAuthority.LOCAL,
            note = note,
            origin = PolicyChange.ORIGIN_TRUSTED_UI,
            syncBaseRevision = syncBaseRevision,
        ),
    )

    /**
     * Revokes one capability of one session, because the user of this device asked for it.
     *
     * The change carries the origin of the trusted screen of the policy, so the sync of the
     * permissions may read it as a decision of the user.
     */
    fun revokeByUser(
        session: PolicySessionKey,
        capability: PolicyCapability = PolicyCapability.SESSION,
        subject: String? = null,
        note: String = "",
        syncBaseRevision: Long? = null,
    ): PolicyWriteResult = writer.record(
        PolicyChangeRequest(
            session = session,
            capability = capability,
            subject = subject,
            effect = PolicyEffect.DENY,
            authority = PolicyAuthority.LOCAL,
            note = note,
            origin = PolicyChange.ORIGIN_TRUSTED_UI,
            syncBaseRevision = syncBaseRevision,
        ),
    )

    /**
     * Takes one capability of one session away, because the control plane decided so.
     *
     * The change carries the authority of the control plane, so it is a decision of the
     * control plane and not a wish of the user of this device. **There is no way to grant
     * anything here:** a result of the control plane may take a permission away, never give
     * one, because a remote result may not carry more than the role, the Mandate and the
     * ticket of the work allow.
     */
    fun revokeByControlPlane(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String? = null,
    ): PolicyWriteResult = writer.record(
        PolicyChangeRequest(
            session = session,
            capability = capability,
            subject = subject,
            effect = PolicyEffect.DENY,
            authority = PolicyAuthority.CANONICAL,
            note = "",
            origin = PolicyChange.ORIGIN_CONTROL_PLANE,
        ),
    )
}
