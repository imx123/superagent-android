package superagent.android.policy

import superagent.android.permission.PermissionConflictView
import superagent.android.permission.PermissionGrant
import superagent.android.permission.PermissionOperation
import superagent.android.permission.PermissionScope
import superagent.android.permission.PermissionScopeView
import superagent.android.permission.PermissionSyncCapture
import superagent.android.permission.PermissionSyncPending
import superagent.android.permission.PermissionSyncReadOnlySnapshot
import superagent.android.permission.PermissionSyncWire

/** Where one local decision of the user stands with the sync of the account. */
internal enum class PolicySyncStanding(val label: String) {
    /** The sync has not read the change of the log yet. */
    UNPROCESSED("同步客户端尚未读取"),

    /** The change is in the durable queue of this device and waits for the control plane. */
    OUTBOX("已在本机持久队列，等待控制面签收"),

    /** The sync never carries a change of this shape. */
    NOT_CARRIED("同步不会携带"),

    /** The sync has read the change and it is no longer in the queue; the outcome is not known here. */
    LEFT_THE_QUEUE("已离开本机队列，签收结果此页无法确定"),
}

/** One line of the view of the sync of an account. */
internal data class PolicySyncLine(
    /** The canonical session the line is about, or null when the object is not a session. */
    val sessionId: String?,
    /** The capability the line is about, as it is written. */
    val capability: String,
    /** The exact resource the line is about, or null when it is about every resource of the capability. */
    val resources: List<String>,
    /** The effect of the local change, or the operation of the queue entry. */
    val effect: String,
    /** The revision of the local change of the policy. */
    val revision: Long,
    /** Where the line stands. */
    val standing: PolicySyncStanding,
    /** A code that says more, never a secret. */
    val detail: String,
    /** The identities of the entries of the durable queue the line stands for. */
    val outboxChangeId: String? = null,
    /**
     * True when the line stands for the subtraction of one exact resource.
     *
     * The resources of such a line are the resource that is to go away, not the resources that
     * are kept, so the screen says so instead of showing them as a reach.
     */
    val removesResource: Boolean = false,
    /** The term the line carries, or null when it carries none. */
    val expiry: String? = null,
)

/** One capability that is in force for a permission object of the control plane. */
internal data class PolicySyncGrantLine(
    val capability: String,
    val resources: List<String>,
    val app: String?,
    val appGroup: String?,
    /** The expiry exactly as the control plane wrote it. This screen reads it and never acts on it. */
    val expiry: String?,
    val resourceExpiries: Map<String, PolicyTermLimit> = emptyMap(),
)

/** One permission object of the control plane, as this device knows it. */
internal data class PolicySyncScopeLine(
    val scopeKey: String,
    val kind: String,
    /** The canonical session of the object, or null when the object is not a session. */
    val sessionId: String?,
    val revision: Long,
    val conflictId: String?,
    val grants: List<PolicySyncGrantLine>,
)

/** One side of an open conflict, as this device knows it. */
internal data class PolicySyncBranchLine(
    val changeId: String,
    val deviceId: String,
    /** The operation of the change of this side, as the control plane wrote it. */
    val operation: String,
    val capability: String,
    val app: String?,
    val appGroup: String?,
    /**
     * The operand of the change of this side.
     *
     * It is shown as what it is — the parameter the change was made with — and never as the state of the side.
     */
    val operand: List<String>,
    val expiry: String?,
    val createdAt: String,
    /** The state the object would be in if this side won, or null when it is not known. */
    val state: List<PolicySyncGrantLine>?,
    /** Whether the person may choose this side. */
    val selectable: Boolean,
    /** The code that says why a side may not be chosen. */
    val unselectableReason: String?,
)

/** One open conflict of the control plane, as this device knows it. */
internal data class PolicySyncConflictLine(
    val conflictId: String,
    val scopeKey: String,
    val revision: Long,
    /** The capability of the conflict when the control plane could name one. */
    val capability: String?,
    val grants: List<PolicySyncGrantLine>,
    /** The two sides of the fork; empty when this device holds no side at all. */
    val branches: List<PolicySyncBranchLine> = emptyList(),
)

/** The view of the sync of one account. */
internal data class PolicySyncView(
    /** False when the durable state of the sync could not be read: then nothing below is known. */
    val readable: Boolean,
    /** The converged version of the control plane this device knows. */
    val pullCursor: Long,
    /** The revision of the local log the sync has read. */
    val policyCursor: Long,
    /** The local decisions the sync has not read yet. */
    val unprocessed: List<PolicySyncLine>,
    val unprocessedTotal: Int,
    /** The entries of the durable queue of this device. */
    val outbox: List<PolicySyncLine>,
    val outboxTotal: Int,
    /** The local decisions the sync has read and that are no longer in the queue. */
    val settled: List<PolicySyncLine>,
    val settledTotal: Int,
    /** The changes of the log that are not decisions of the screen and that the sync never reads. */
    val historyTotal: Int,
    /** The permission objects of the control plane. */
    val scopes: List<PolicySyncScopeLine>,
    val scopesTotal: Int,
    /** The open conflicts of the control plane. */
    val conflicts: List<PolicySyncConflictLine>,
    val conflictsTotal: Int,
) {
    companion object {
        /** The view of an account whose durable state could not be read. */
        val UNREADABLE = PolicySyncView(
            readable = false,
            pullCursor = 0L,
            policyCursor = 0L,
            unprocessed = emptyList(),
            unprocessedTotal = 0,
            outbox = emptyList(),
            outboxTotal = 0,
            settled = emptyList(),
            settledTotal = 0,
            historyTotal = 0,
            scopes = emptyList(),
            scopesTotal = 0,
            conflicts = emptyList(),
            conflictsTotal = 0,
        )
    }
}

/**
 * The read only view of the sync of the permissions of one account.
 *
 * The view is built from two things and nothing else: the change log of the policy of the
 * account and one consistent snapshot of the durable state of the permission sync of that
 * account. It never looks at a counter of the process, so a sync of another account, or a
 * sync that ran in another process, never shows up here.
 *
 * **The view never claims that something is synced.** The durable state of this device knows
 * three things and no more: a change of the log is above the cursor the sync has read, a change
 * is in the durable queue, or a change is in neither. A change in the queue is waiting for the
 * control plane and is not synced. A change that is in neither was read by the sync and left
 * the queue, and this device keeps no record of whether the control plane took it, so the view
 * says that it does not know. Only the permission objects the control plane itself published
 * carry a converged revision, and that revision is shown as it is.
 */
internal object PolicyManagementSync {

    /**
     * The view of one account.
     *
     * The lists are cut at [limit] entries and the totals are the real totals, so a long log
     * never makes the screen endless.
     */
    fun view(
        changes: List<PolicyChange>,
        snapshot: PermissionSyncReadOnlySnapshot,
        limit: Int = PolicyManagementModel.LIST_LIMIT,
    ): PolicySyncView {
        if (!snapshot.readable) return PolicySyncView.UNREADABLE
        val bounded = if (limit < 0) 0 else limit

        val outbox = snapshot.pending.map { lineOfPending(it, snapshot.exactResourceRevoke, snapshot.changeExpiry, snapshot.exactResourceExpiry) }
        val queued = snapshot.pending.map { it.policyChangeId }.toSet()

        val decisions = changes.filter {
            it.namespace == PolicySessionNamespace.CANONICAL &&
                (it.origin == PolicyChange.ORIGIN_TRUSTED_UI ||
                    it.origin == PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE ||
                    it.origin == PolicyChange.ORIGIN_TRUSTED_EXPIRY)
        }
        val historyTotal = changes.size - decisions.size

        val unprocessed = ArrayList<PolicySyncLine>()
        val settled = ArrayList<PolicySyncLine>()
        for (change in decisions.sortedByDescending { it.revision }) {
            if (change.changeId in queued) continue
            val reason = notCarriedReason(change)
            if (reason != null) {
                settled += lineOfChange(change, PolicySyncStanding.NOT_CARRIED, reason)
                continue
            }
            if (change.revision > snapshot.policyCursor) {
                unprocessed += lineOfChange(
                    change,
                    PolicySyncStanding.UNPROCESSED,
                    "修订 ${change.revision} 高于 policyCursor ${snapshot.policyCursor}",
                )
                continue
            }
            settled += lineOfChange(
                change,
                PolicySyncStanding.LEFT_THE_QUEUE,
                "本机没有这条变更的控制面签收记录",
            )
        }

        return PolicySyncView(
            readable = true,
            pullCursor = snapshot.pullCursor,
            policyCursor = snapshot.policyCursor,
            unprocessed = unprocessed.take(bounded),
            unprocessedTotal = unprocessed.size,
            outbox = outbox.take(bounded),
            outboxTotal = outbox.size,
            settled = settled.take(bounded),
            settledTotal = settled.size,
            historyTotal = historyTotal,
            scopes = snapshot.scopes.take(bounded).map { lineOfScope(it) },
            scopesTotal = snapshot.scopes.size,
            conflicts = snapshot.conflicts.take(bounded).map { lineOfConflict(it) },
            conflictsTotal = snapshot.conflicts.size,
        )
    }

    /**
     * The reason why the sync never carries a change of the log, or null when it may.
     *
     * The conditions are the ones the capture checks before it derives anything, and they are
     * read from the capture itself where the capture publishes them. A change that passes here
     * is one the sync may carry; whether the control plane took it is not decided here.
     */
    fun notCarriedReason(change: PolicyChange): String? = when {
        change.namespace != PolicySessionNamespace.CANONICAL -> "not-a-canonical-session"
        // The user took one exact resource back: it is carried as the subtraction of that one
        // resource, and it needs the same facts every other decision of the screen needs.
        change.origin == PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE -> when {
            change.syncBaseRevision == null -> "no-causal-base"
            change.authority != PolicyAuthority.LOCAL -> "not-the-authority-of-this-device"
            !PermissionSyncWire.isIdentifier(change.sessionId) -> "unusable-session-id"
            change.effect != PolicyEffect.DENY -> "not-a-revoke"
            change.capability !in PermissionSyncCapture.SYNCED_CAPABILITIES -> "not-a-synced-capability"
            change.subject == null -> "no-explicit-subject"
            !PermissionSyncWire.isName(change.subject) -> "unusable-subject"
            else -> null
        }
        // The user changed the term of an allow: it is carried as a change of the term of the
        // whole capability, and the term of one single resource stays on this device.
        change.origin == PolicyChange.ORIGIN_TRUSTED_EXPIRY -> when {
            change.syncBaseRevision == null -> "no-causal-base"
            change.authority != PolicyAuthority.LOCAL -> "not-the-authority-of-this-device"
            !PermissionSyncWire.isIdentifier(change.sessionId) -> "unusable-session-id"
            change.effect != PolicyEffect.ALLOW -> "not-a-grant"
            change.capability !in PermissionSyncCapture.SYNCED_CAPABILITIES -> "not-a-synced-capability"
            change.subject != null && !PermissionSyncWire.isName(change.subject) -> "unusable-subject"
            change.expiresAt != null && !PermissionSyncWire.isMoment(change.expiresAt) -> "unusable-expiry"
            else -> null
        }
        change.origin != PolicyChange.ORIGIN_TRUSTED_UI -> "not-the-trusted-screen"
        change.syncBaseRevision == null -> "no-causal-base"
        change.authority != PolicyAuthority.LOCAL -> "not-the-authority-of-this-device"
        !PermissionSyncWire.isIdentifier(change.sessionId) -> "unusable-session-id"
        change.capability == PolicyCapability.SESSION ->
            if (change.effect != PolicyEffect.DENY) "not-a-revoke" else null
        change.capability !in PermissionSyncCapture.SYNCED_CAPABILITIES -> "not-a-synced-capability"
        change.effect == PolicyEffect.ALLOW && change.subject == null -> "no-explicit-subject"
        change.subject != null && !PermissionSyncWire.isName(change.subject) -> "unusable-subject"
        else -> null
    }

    /** The line of one entry of the durable queue. */
    private fun lineOfPending(
        pending: PermissionSyncPending,
        exactResourceRevoke: Boolean,
        changeExpiry: Boolean = true,
        exactResourceExpiry: Boolean = false,
    ): PolicySyncLine {
        val record = pending.record
        val removes = record.operation == PermissionOperation.REVOKE_RESOURCE
        val retimes = record.operation == PermissionOperation.CHANGE_EXPIRY
        return PolicySyncLine(
            sessionId = (record.scope as? PermissionScope.Canonical)?.controlSessionId,
            capability = record.capability,
            resources = record.resourceScope,
            effect = record.operation.wire,
            revision = pending.policyRevision,
            standing = PolicySyncStanding.OUTBOX,
            detail = "队列序号 ${pending.deviceSeq}，本地变更 ${pending.policyChangeId}" + when {
                // The control plane has not said that it takes a subtraction of one resource:
                // the change is kept in the durable queue of this device and is not synced.
                record.operation == PermissionOperation.CHANGE_RESOURCE_EXPIRY && !exactResourceExpiry -> "；控制面不支持单资源期限，本次更改留待同步"
                removes && !exactResourceRevoke -> "；控制面尚未声明支持精确撤销，此条保留在本机队列等待，未同步"
                // The control plane answered that it cannot read a change of a term: the change
                // is kept in the durable queue of this device and is not synced.
                retimes && !changeExpiry -> "；控制面尚不能读取期限变更，此条保留在本机队列等待，未同步"
                else -> "；等待控制面签收，未同步"
            },
            outboxChangeId = pending.changeId,
            removesResource = removes,
            expiry = record.expiry,
        )
    }

    /** The line of one change of the log. */
    private fun lineOfChange(
        change: PolicyChange,
        standing: PolicySyncStanding,
        detail: String,
    ): PolicySyncLine = PolicySyncLine(
        sessionId = change.sessionId,
        capability = change.capability.wire,
        resources = listOfNotNull(change.subject),
        effect = change.effect.wire,
        revision = change.revision,
        standing = standing,
        detail = detail,
        removesResource = change.origin == PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE,
        expiry = change.expiresAt,
    )

    /** The line of one permission object of the control plane. */
    private fun lineOfScope(view: PermissionScopeView): PolicySyncScopeLine = PolicySyncScopeLine(
        scopeKey = view.scopeKey,
        kind = view.scope.kind,
        sessionId = (view.scope as? PermissionScope.Canonical)?.controlSessionId,
        revision = view.revision,
        conflictId = view.conflictId,
        grants = view.effective.map { lineOfGrant(it) },
    )

    /**
     * The line of one open conflict.
     *
     * A conflict of this device carries the state that is in force, the capability when the control plane could name
     * one, and the two sides exactly as the control plane wrote them. A side whose real state is not known is shown as
     * a side whose state is not known; nothing here decides anything and nothing here guesses a state.
     */
    private fun lineOfConflict(view: PermissionConflictView): PolicySyncConflictLine = PolicySyncConflictLine(
        conflictId = view.conflictId,
        scopeKey = view.scopeKey,
        revision = view.revision,
        capability = view.capability,
        grants = view.effective.map { lineOfGrant(it) },
        branches = branchLines(view),
    )

    /** The lines of the sides of one conflict, in the order of their identities — the order a decision is bound to. */
    fun branchLines(view: PermissionConflictView): List<PolicySyncBranchLine> = view.branches
        .sortedBy { it.changeId }
        .map { branch ->
            PolicySyncBranchLine(
                changeId = branch.changeId,
                deviceId = branch.deviceId,
                operation = branch.operation.wire,
                capability = branch.capability,
                app = branch.app,
                appGroup = branch.appGroup,
                operand = branch.resourceScope,
                expiry = branch.expiry,
                createdAt = branch.createdAt,
                state = branch.effectiveAfter?.map { lineOfGrant(it) },
                selectable = branch.selectable && branch.effectiveAfter != null,
                unselectableReason = branch.unselectableReason,
            )
        }

    /** The line of one capability that is in force. */
    private fun lineOfGrant(grant: PermissionGrant): PolicySyncGrantLine = PolicySyncGrantLine(
        capability = grant.capability,
        resources = grant.resourceScope,
        app = grant.app,
        appGroup = grant.appGroup,
        expiry = grant.expiry,
        resourceExpiries = grant.resourceExpiries,
    )
}
