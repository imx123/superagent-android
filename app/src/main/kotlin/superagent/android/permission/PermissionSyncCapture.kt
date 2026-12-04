package superagent.android.permission

import superagent.android.node.NodeDigest
import superagent.android.policy.PolicyAuthority
import superagent.android.policy.PolicyCapability
import superagent.android.policy.PolicyChange
import superagent.android.policy.PolicyEffect
import superagent.android.policy.PolicyEvaluation
import superagent.android.policy.PolicySessionKey
import superagent.android.policy.PolicySessionNamespace

/**
 * The capture of the changes of the user of this device.
 *
 * The capture reads the change log of the policy of the account of this device and turns the
 * changes the user made with their own hand into the changes of the permission sync. The log
 * of the policy is the one source: it is already on the disk before the screen answers the
 * user, so a process that dies between the write of the policy and the capture loses
 * nothing — the next capture reads the same change and derives the same change id.
 *
 * **Only the trusted entry point is a new intention of the user.** A change of the log is
 * captured when it comes from the private screen of the policy of this device and when it is
 * about a Session of the control plane. The runtime of a session never holds a writer of the
 * store, so it cannot write a change at all; the command that carries a permission of a
 * session never reaches the store; the local tasks write the scope of this device, which has
 * no trustworthy binding of a task to a session; and a change of an earlier build carries
 * another origin, so the log of the past is never read as a new intention of the user.
 *
 * **The base of a change is the version the change was made on.** It is read once, when the
 * change is captured, and it is never changed afterwards: the control plane reads it as the
 * causal order of the change, and a change whose base is rewritten would be another change.
 *
 * **The chain of a change is the chain of its object.** The control plane knows a permission
 * object by its scope and by its capability: the resources of a capability are the reach of
 * that one grant, not a grant of their own. Two changes of the same capability that were made
 * while the device was offline therefore follow each other, so the control plane applies them
 * in the order this device made them instead of reading them as a fork. Changes of another
 * capability are another object and are never chained.
 */
internal class PermissionSyncCapture(
    /** The node this device is. */
    private val nodeId: String,
) {

    companion object {
        /** The prefix of the identity of a change of the sync. */
        const val IDENTITY_PREFIX = "psc-"

        /** The number of hex characters of the identity of a change of the sync. */
        const val IDENTITY_LENGTH = 32

        /**
         * The capabilities that are synchronized.
         *
         * The tool of a session and the phone use of a session are capabilities of the work of
         * the control plane. The blanket of a session is not a capability of the wire: it is
         * expressed as a revoke of every capability the session holds.
         */
        val SYNCED_CAPABILITIES: List<PolicyCapability> = listOf(
            PolicyCapability.TOOL,
            PolicyCapability.PHONE_USE,
        )

        /**
         * The key of the permission object a change is about.
         *
         * The key names the scope and the capability, because the control plane knows an
         * object by exactly those two.
         */
        fun chainKey(sessionId: String, capability: PolicyCapability): String =
            "canonical:" + sessionId + "|" + capability.wire
    }

    /**
     * The result of one capture.
     *
     * The records are the changes that wait to be sent, the cursor is the revision of the log
     * the capture has read and the skipped are the changes that were read but not captured,
     * with the reason why.
     */
    data class Result(
        /** The changes that wait to be sent. */
        val records: List<PermissionSyncPending>,
        /** The revision of the log the capture has read. */
        val cursor: Long,
        /** The changes that were read but not captured. */
        val skipped: List<Skipped>,
    )

    /** One change that was read but not captured, and the reason why. */
    data class Skipped(
        /** The identity of the local change of the policy. */
        val policyChangeId: String,
        /** The reason why the change was not captured. */
        val reason: String,
    )

    /**
     * Reads the changes of the log that wait to be sent.
     *
     * The changes of the log that were read before are never read again, and a change that is
     * already in the queue is never written twice, so a capture that runs twice derives the
     * same changes and never sends one of them twice.
     */
    fun capture(
        changes: List<PolicyChange>,
        cursor: Long,
        epoch: String,
        pending: List<PermissionSyncPending>,
        chains: Map<String, String>,
        nextSeq: Long,
        capacity: Int = Int.MAX_VALUE,
    ): Result {
        val known = pending.associateBy { it.changeId }
        val knownChains = LinkedHashMap(chains)
        for (entry in pending) knownChains[entry.chainKey] = entry.changeId
        val records = ArrayList<PermissionSyncPending>()
        val skipped = ArrayList<Skipped>()
        var sequence = nextSeq
        var read = cursor
        val ordered = changes.filter { it.revision > cursor }.sortedBy { it.revision }
        for (change in ordered) {
            val base = change.syncBaseRevision
            val derived = if (base == null) null else derive(change, changes)
            if (derived == null || base == null) {
                read = change.revision
                skipped += Skipped(change.changeId, reasonOf(change))
                continue
            }
            val newCount = derived.count { !known.containsKey(identityOf(change.changeId, it.chainKey, it.operation, it.resourceScope)) }
            if (records.size + newCount > capacity) break
            read = change.revision
            for (item in derived) {
                val changeId = identityOf(change.changeId, item.chainKey, item.operation, item.resourceScope)
                // The number of a change is given to every change the capture derives, also to
                // the one that is already in the queue, so the numbering of the device stays in
                // step with the order of the derivations and a number is never used twice.
                val assigned = sequence
                sequence += 1
                // The chain of the object follows the change that was derived last, so the
                // next change of the same object names this one as the change it follows.
                val previous = knownChains[item.chainKey]
                if (known.containsKey(changeId)) continue
                val record = PermissionChangeRecord(
                    schemaVersion = PermissionSyncWire.SCHEMA_VERSION,
                    changeId = changeId,
                    originDeviceId = nodeId,
                    installationEpoch = epoch,
                    deviceSeq = assigned,
                    baseRevision = base,
                    previousChangeId = previous,
                    operation = item.operation,
                    scope = PermissionScope.Canonical(change.sessionId),
                    capability = item.capability,
                    resourceScope = item.resourceScope,
                    expiry = item.expiry,
                    userActionEvidence = PermissionEvidenceType.UI_INTERACTION_SESSION,
                    createdAt = change.createdAt,
                    syncStatus = PermissionClaimedStatus.APPLIED_LOCAL_PENDING_SYNC,
                )
                if (!record.isSendable()) {
                    skipped += Skipped(change.changeId, "not-sendable")
                    continue
                }
                knownChains[item.chainKey] = changeId
                records += PermissionSyncPending(
                    record = record,
                    deviceSeq = assigned,
                    chainKey = item.chainKey,
                    policyChangeId = change.changeId,
                    policyRevision = change.revision,
                )
            }
        }
        return Result(records = records, cursor = read, skipped = skipped)
    }

    /**
     * The changes of the wire that one local change of the policy stands for.
     *
     * The result is null when the local change cannot be expressed on the wire. A grant of the
     * blanket of a capability is such a change: the wire names the reach of a capability as a
     * list of resources and has no marker for "every resource".
     */
    private fun derive(change: PolicyChange, changes: List<PolicyChange>): List<Derived>? {
        if (change.namespace != PolicySessionNamespace.CANONICAL) return null
        // The user changed the term of an allow. The wire carries the term of one **whole
        // capability** of one permission object: `change_expiry` is applied to the grant of the
        // capability and keeps the reach that grant already has. There is no shape on the wire
        // for the term of one single resource of a capability, so a term of one resource is
        // never sent: it may never become the term of every resource of that capability.
        //
        // A change of this origin is never read as anything else — not as a grant, not as an
        // expansion, not as a retain-list and not as a subtraction of one resource.
        if (change.origin == PolicyChange.ORIGIN_TRUSTED_EXPIRY) {
            if (change.authority != PolicyAuthority.LOCAL) return null
            if (!PermissionSyncWire.isIdentifier(change.sessionId)) return null
            if (change.effect != PolicyEffect.ALLOW) return null
            if (!SYNCED_CAPABILITIES.contains(change.capability)) return null
            if (change.subject != null) return null
            val expiry = change.expiresAt
            if (expiry != null && !PermissionSyncWire.isMoment(expiry)) return null
            return listOf(
                Derived(
                    chainKey = chainKey(change.sessionId, change.capability),
                    capability = change.capability.wire,
                    operation = PermissionOperation.CHANGE_EXPIRY,
                    // The record names no resource: the control plane keeps the reach of the
                    // grant and changes only its term.
                    resourceScope = emptyList(),
                    // An absent expiry is the absence of a term and never a special date, so
                    // the record of a capability that is made permanent again carries no
                    // expiry at all.
                    expiry = expiry,
                ),
            )
        }
        // The user took one exact resource back. The wire carries that as the restrict-only
        // operation: it names the resource that goes away and never the resources that stay, so
        // the control plane never has to have seen the whole reach of the grant. Only an
        // explicit deny of an exposed capability of a canonical session is read this way.
        if (change.origin == PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE) {
            if (change.authority != PolicyAuthority.LOCAL) return null
            if (!PermissionSyncWire.isIdentifier(change.sessionId)) return null
            if (change.effect != PolicyEffect.DENY || change.expiresAt != null) return null
            if (!SYNCED_CAPABILITIES.contains(change.capability)) return null
            val subject = change.subject ?: return null
            if (!PermissionSyncWire.isName(subject)) return null
            return listOf(
                Derived(
                    chainKey = chainKey(change.sessionId, change.capability),
                    capability = change.capability.wire,
                    operation = PermissionOperation.REVOKE_RESOURCE,
                    resourceScope = listOf(subject),
                ),
            )
        }
        // Only a change of the trusted screen of the policy is a decision of the user. The
        // runtime of a session never holds a writer of the store, the command of the control
        // plane never reaches the store, and the log of an earlier build carries another
        // origin, so none of them is ever read as a new intention of the user.
        if (change.origin != PolicyChange.ORIGIN_TRUSTED_UI) return null
        if (change.authority != PolicyAuthority.LOCAL) return null
        if (!PermissionSyncWire.isIdentifier(change.sessionId)) return null
        if (change.capability == PolicyCapability.SESSION) {
            // The user revoked the whole session. The wire revokes one capability at a time,
            // so the change of the user becomes one revoke per capability the session holds.
            // Only the capabilities the session held at that moment are revoked: a grant
            // that came later is a decision of its own.
            if (change.effect != PolicyEffect.DENY) return null
            val held = capabilitiesOf(change.sessionId, changes, change.revision)
            if (held.isEmpty()) return emptyList()
            return held.map { capability ->
                Derived(
                    chainKey = chainKey(change.sessionId, capability),
                    capability = capability.wire,
                    operation = PermissionOperation.REVOKE,
                    resourceScope = emptyList(),
                )
            }
        }
        if (!SYNCED_CAPABILITIES.contains(change.capability)) return null
        val capability = change.capability
        if (change.effect == PolicyEffect.ALLOW) {
            val subject = change.subject ?: return null
            if (!PermissionSyncWire.isName(subject)) return null
            return listOf(
                Derived(
                    chainKey = chainKey(change.sessionId, capability),
                    capability = capability.wire,
                    operation = PermissionOperation.EXPAND,
                    resourceScope = listOf(subject),
                ),
            )
        }
        // The user took something away.
        val subject = change.subject
        if (subject == null) {
            // The whole capability is denied. The wire takes the grant of the capability away.
            return listOf(
                Derived(
                    chainKey = chainKey(change.sessionId, capability),
                    capability = capability.wire,
                    operation = PermissionOperation.REVOKE,
                    resourceScope = emptyList(),
                ),
            )
        }
        if (!PermissionSyncWire.isName(subject)) return null
        // The reach that is kept is the reach the local policy had at that moment, so the
        // change says what the user decided and not what the log holds today.
        val kept = allowedSubjects(change.sessionId, capability, changes, change.revision)
            .filter { it != subject }
        return listOf(
            Derived(
                chainKey = chainKey(change.sessionId, capability),
                capability = capability.wire,
                operation = if (kept.isEmpty()) PermissionOperation.REVOKE else PermissionOperation.NARROW,
                resourceScope = kept,
            ),
        )
    }

    /** The capabilities a session holds a change of, up to a revision of the log. */
    private fun capabilitiesOf(
        sessionId: String,
        changes: List<PolicyChange>,
        revision: Long,
    ): List<PolicyCapability> {
        val held = LinkedHashSet<PolicyCapability>()
        for (change in changes) {
            if (change.revision > revision) continue
            if (change.namespace != PolicySessionNamespace.CANONICAL) continue
            if (change.sessionId != sessionId) continue
            if (!SYNCED_CAPABILITIES.contains(change.capability)) continue
            held += change.capability
        }
        return held.toList()
    }

    /**
     * The subjects the local policy allows for one capability of one session.
     *
     * The answer comes from the rules of the store, so the reach of the change is the reach
     * the local gate really has, and not a guess about it. Only the changes up to the given
     * revision are read, so the reach is the reach of that moment.
     *
     * A term is deliberately **not** read here. The reach a retain-list keeps is the reach the
     * user decided about, and a grant that ran out on this device was never taken away by the
     * user: if it were left out here, a revoke of one resource would quietly send a narrowing
     * that also drops the resource that only ran out, and the control plane would lose a
     * resource the user never named. A term reaches the wire only through a change of its own.
     */
    private fun allowedSubjects(
        sessionId: String,
        capability: PolicyCapability,
        changes: List<PolicyChange>,
        revision: Long,
    ): List<String> {
        val session = PolicySessionKey.canonical(sessionId)
        val upTo = changes.filter { it.revision <= revision }
        val subjects = LinkedHashSet<String>()
        for (change in upTo) {
            if (change.namespace != PolicySessionNamespace.CANONICAL) continue
            if (change.sessionId != sessionId) continue
            if (change.capability != capability) continue
            val subject = change.subject ?: continue
            val deciding = PolicyEvaluation.decidingChange(session, capability, subject, upTo)
            if (deciding != null && deciding.effect == PolicyEffect.ALLOW) subjects += subject
        }
        return subjects.toList()
    }

    /** The reason why a change of the policy was not captured. */
    private fun reasonOf(change: PolicyChange): String = when {
        change.namespace != PolicySessionNamespace.CANONICAL -> "not-a-canonical-session"
        change.origin == PolicyChange.ORIGIN_TRUSTED_EXPIRY -> when {
            change.syncBaseRevision == null -> "no-causal-base"
            change.authority != PolicyAuthority.LOCAL -> "not-the-authority-of-this-device"
            !PermissionSyncWire.isIdentifier(change.sessionId) -> "unusable-session-id"
            change.effect != PolicyEffect.ALLOW -> "not-a-grant"
            change.capability !in SYNCED_CAPABILITIES -> "not-a-synced-capability"
            // The term of one exact resource stays on this device: the wire has no shape for
            // it, and it may never become the term of the whole capability.
            change.subject != null -> "resource-expiry-is-device-local"
            change.expiresAt != null && !PermissionSyncWire.isMoment(change.expiresAt) -> "unusable-expiry"
            else -> "not-sendable"
        }
        change.origin == PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE -> when {
            change.syncBaseRevision == null -> "no-causal-base"
            change.authority != PolicyAuthority.LOCAL -> "not-the-authority-of-this-device"
            !PermissionSyncWire.isIdentifier(change.sessionId) -> "unusable-session-id"
            change.effect != PolicyEffect.DENY -> "not-a-revoke"
            change.capability !in SYNCED_CAPABILITIES -> "not-a-synced-capability"
            change.subject == null -> "no-explicit-subject"
            !PermissionSyncWire.isName(change.subject) -> "unusable-subject"
            else -> "not-sendable"
        }
        change.origin != PolicyChange.ORIGIN_TRUSTED_UI -> "not-the-trusted-screen"
        change.syncBaseRevision == null -> "no-causal-base"
        change.authority != PolicyAuthority.LOCAL -> "not-the-authority-of-this-device"
        !PermissionSyncWire.isIdentifier(change.sessionId) -> "unusable-session-id"
        change.capability == PolicyCapability.SESSION -> "not-a-revoke"
        change.capability !in SYNCED_CAPABILITIES -> "not-a-synced-capability"
        change.subject == null -> "no-explicit-subject"
        else -> "not-sendable"
    }

    /**
     * The identity of one change of the sync.
     *
     * The identity is derived from the local change of the policy and from the object the
     * change is about, so the same local change always derives the same identity and a
     * capture that runs again after a crash of the process derives the very same change.
     */
    fun identityOf(
        policyChangeId: String,
        chainKey: String,
        operation: PermissionOperation,
        resourceScope: List<String>,
    ): String = IDENTITY_PREFIX + NodeDigest.sha256Hex(
        listOf(policyChangeId, chainKey, operation.wire, resourceScope.joinToString(separator = ","))
            .joinToString(separator = "|"),
    ).substring(0, IDENTITY_LENGTH)

    /** One change of the wire that a local change of the policy stands for. */
    private data class Derived(
        val chainKey: String,
        val capability: String,
        val operation: PermissionOperation,
        val resourceScope: List<String>,
        /** The term of the change, or null when the change carries none. */
        val expiry: String? = null,
    )
}
