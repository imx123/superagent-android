package superagent.android.policy

import superagent.android.permission.PermissionConflictChoice
import superagent.android.permission.PermissionSyncCapture
import superagent.android.permission.PermissionSyncWire

/**
 * One allow of the user of this device that the private screen may take back.
 *
 * A grant is named by the exact session, the exact capability and the exact resource it is
 * about, and by the change that made it. The identity of the change is part of the grant, so a
 * confirmation of the user is about one change of one moment and never about "whatever allows
 * this now".
 */
internal data class PolicyLocalGrant(
    /** The session the grant is about. */
    val session: PolicySessionKey,
    /** The capability the grant is about. */
    val capability: PolicyCapability,
    /** The resource of the capability, or null when the grant is about every resource of it. */
    val subject: String?,
    /** The revision of the change that made the grant. */
    val revision: Long,
    /** The identity of the change that made the grant. */
    val changeId: String,
    /** When the grant runs out, or null when it never runs out. */
    val expiresAt: String? = null,
    /** The local decision found an unreadable ceiling over this grant. */
    val termUnknown: Boolean = false,
)

/** What became of one confirmed mutation of the screen. */
internal sealed interface PolicyMutationOutcome {

    /** The change was written to the store of the scope the user confirmed. */
    data class Recorded(val change: PolicyChange) : PolicyMutationOutcome

    /** Nothing was written, and the code says why. */
    data class Refused(val code: String) : PolicyMutationOutcome
}

/**
 * The pure part of the private screen of the policy.
 *
 * Everything here reads a snapshot or a list of changes and answers a question. Nothing here
 * touches the disk, the platform or the control plane, so the rules of the screen can be
 * checked without a device.
 */
internal object PolicyManagementModel {

    /** The largest number of entries of a list the screen shows. */
    const val LIST_LIMIT = 20

    /**
     * True when the entry of a snapshot is an allow that the user of this device made.
     *
     * Only a change of the authority of this device that allows the very capability of the
     * entry is a grant of this device. A permission that came down from the control plane is
     * never read as something this device may grant: it is shown as it is, and the screen
     * offers no way to widen it.
     */
    fun isLocalGrant(entry: PolicyEntry): Boolean {
        val change = entry.change ?: return false
        return change.effect == PolicyEffect.ALLOW &&
            change.authority == PolicyAuthority.LOCAL &&
            change.capability == entry.capability &&
            change.subject == entry.subject &&
            entry.capability != PolicyCapability.SESSION
    }

    /** The grants of this device of one snapshot, in the order of the snapshot. */
    fun localGrants(snapshot: PolicySnapshot): List<PolicyLocalGrant> = snapshot.entries
        .filter { isLocalGrant(it) }
        .map { entry ->
            val change = entry.change!!
            PolicyLocalGrant(
                session = snapshot.session,
                capability = entry.capability,
                subject = entry.subject,
                revision = change.revision,
                changeId = change.changeId,
                expiresAt = change.expiresAt,
                termUnknown = entry.decision.reason == PolicyReason.STORE_UNREADABLE,
            )
        }

    /** The label of the source of one entry, for the screen. */
    fun sourceLabel(entry: PolicyEntry): String {
        val change = entry.change
        return when {
            change == null && entry.decision.source == PolicySource.CANONICAL_POLICY -> "控制面策略"
            change == null -> "无本机变更"
            change.authority == PolicyAuthority.CANONICAL -> "控制面下发的变更"
            change.effect == PolicyEffect.DENY ->
                if (change.origin == PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE) "本机拒绝（单个资源）" else "本机拒绝"
            isLocalGrant(entry) -> "本机允许"
            else -> "本机变更"
        }
    }

    /** The text of the confirmation of the revoke of one grant. */
    fun revokeGrantText(grant: PolicyLocalGrant, canQueue: Boolean): String =
        "会话：${grant.session.storageKey}\n" +
            "能力：${grant.capability.wire}\n" +
            "资源：${subjectLabel(grant.subject)}\n" +
            "收回后，本机从下一次调用起拒绝这项权限。" +
            if (canQueue) "控制面支持后会同步收回这一项。" else "本次只修改本机权限。"

    fun canSyncGrantRevoke(grant: PolicyLocalGrant): Boolean =
        grant.session.namespace == PolicySessionNamespace.CANONICAL &&
            PermissionSyncWire.isIdentifier(grant.session.sessionId) &&
            grant.capability in PermissionSyncCapture.SYNCED_CAPABILITIES &&
            grant.subject?.let(PermissionSyncWire::isName) == true

    /** The text of the confirmation of the revoke of a whole session. */
    fun revokeSessionText(session: PolicySessionKey, account: Boolean): String =
        "会话：${session.storageKey}\n" +
            "能力：${PolicyCapability.SESSION.wire}（整段会话）\n" +
            "资源：全部\n" +
            "本机将拒绝该会话后续的能力调用。" +
            if (account) "控制面同步会按已有的会话撤销规则处理。" else ""

    /** The text of the confirmation of the allow of one resolved target. */
    fun allowTargetText(session: PolicySessionKey, token: String): String =
        "会话：${session.storageKey}\n" +
            "能力：${PolicyCapability.PHONE_USE.wire}\n" +
            "资源：$token\n" +
            "为这个会话记录此应用的本机许可。实际操作仍受当前的会话授权和系统限制约束。"

    /** The name of a resource for the screen. */
    fun subjectLabel(subject: String?): String = subject ?: "该能力下的全部资源（ANY）"

    /**
     * The state of the term of one grant, for the screen.
     *
     * The screen always names the exact instant, and it says plainly when the term is over, so
     * the user never has to guess whether a grant is still in force.
     */
    fun expiryState(grant: PolicyLocalGrant, clock: PolicyClock = PolicyClock.system()): String {
        if (grant.termUnknown) return "有效期：未知（不可用）"
        val expiresAt = grant.expiresAt ?: return "有效期：永久（无到期时间）"
        val at = PolicyExpiry.millisOf(expiresAt)
            ?: return "有效期：未知（不可用）"
        return if (clock.nowMillis() < at) {
            "有效期：至 $expiresAt（仍在有效期内）"
        } else {
            "有效期：至 $expiresAt（已到期，本机从下一次调用起拒绝）"
        }
    }

    /**
     * True when a change of the term of this grant may be carried to the control plane.
     *
     * Only an identified, canonical grant of a supported capability is syncable. Exact resource
     * deadlines are not converted to a blanket change; an older hub leaves them in the queue.
     */
    fun canSyncExpiryEdit(grant: PolicyLocalGrant): Boolean =
        grant.session.namespace == PolicySessionNamespace.CANONICAL &&
            PermissionSyncWire.isIdentifier(grant.session.sessionId) &&
            grant.capability in PermissionSyncCapture.SYNCED_CAPABILITIES &&
            (grant.subject == null || PermissionSyncWire.isName(grant.subject))

    /** The text of the confirmation of a change of the term of one grant. */
    fun expiryText(grant: PolicyLocalGrant, expiresAt: String?, canQueue: Boolean): String =
        "会话：${grant.session.storageKey}\n" +
            "能力：${grant.capability.wire}\n" +
            "资源：${subjectLabel(grant.subject)}\n" +
            "当前：${expiryState(grant)}\n" +
            "改为：${PolicyExpiry.label(expiresAt)}\n" +
            "本机从下一次调用起按新的有效期执行；到期后本机直接拒绝，不回退到更早的授权。" +
            if (grant.subject != null && canQueue) {
                "只变更这一项资源的期限。本机立即生效，控制面支持后同步；其他资源不变。"
            } else if (canQueue) {
                "控制面支持后会同步为该能力整体的期限变更。"
            } else {
                "本次只修改本机权限。"
            }

    /** The text of the confirmation of adding one resource to the scope of an existing grant. */
    fun expandScopeText(session: PolicySessionKey, capability: PolicyCapability, token: String, canQueue: Boolean): String =
        "会话：${session.storageKey}\n" +
            "能力：${capability.wire}\n" +
            "新增资源：$token\n" +
            "这是对此会话现有授权范围的编辑：只增加这一个资源，其余资源与有效期不变。" +
            if (canQueue) "控制面支持后会同步为该能力的范围扩展。" else "本次只修改本机权限。"

    /** The name of one side of a conflict, in the order a decision is bound to. */
    fun branchName(index: Int): String = when (index) {
        0 -> "A"
        1 -> "B"
        else -> "?"
    }

    /**
     * The text of one side of a conflict.
     *
     * The operation and its operand are shown as what they are — the parameters the change was made with — and the
     * state of the side is shown separately. A side whose state the control plane could not compute says so and is
     * never described by its operand.
     */
    fun branchText(line: PolicySyncBranchLine, index: Int): String {
        val head = "  侧 ${branchName(index)}：变更 ${line.changeId} · 设备 ${line.deviceId} · 操作 ${line.operation}\n" +
            "    能力 ${line.capability}" +
            (line.app?.let { " · app=$it" } ?: "") +
            (line.appGroup?.let { " · appGroup=$it" } ?: "") +
            " · 操作参数=" + (if (line.operand.isEmpty()) "（无）" else line.operand.joinToString(separator = ",")) +
            (line.expiry?.let { " · 到期=$it" } ?: "")
        val state = line.state
        return when {
            state == null -> head + "\n    选择此侧后的实际状态：控制面未能计算（${line.unselectableReason ?: "未知"}），此侧不可选择。"
            state.isEmpty() -> head + "\n    选择此侧后的实际状态：（该对象没有任何生效能力）"
            else -> head + "\n    选择此侧后的实际状态：\n" + state.joinToString(separator = "\n") { grant ->
                "      " + grantLine(grant)
            }
        }
    }

    /** One capability that is in force, in one line. */
    fun grantLine(grant: PolicySyncGrantLine): String {
        val parts = ArrayList<String>()
        parts += grant.capability
        if (grant.app != null) parts += "app=${grant.app}"
        if (grant.appGroup != null) parts += "appGroup=${grant.appGroup}"
        parts += "资源=" + (if (grant.resources.isEmpty()) "（空）" else grant.resources.joinToString(separator = ","))
        if (grant.expiry != null) parts += "到期=${grant.expiry}"
        grant.resourceExpiries.forEach { (resource, term) ->
            when (term) {
                PolicyTermLimit.Absent -> Unit
                PolicyTermLimit.Unknown -> parts += "$resource：有效期未知（不可用）"
                is PolicyTermLimit.Until -> parts += "$resource：至 ${term.expiresAt}"
            }
        }
        return parts.joinToString(separator = " · ")
    }

    /**
     * The text of the confirmation of one decision about a conflict.
     *
     * The confirmation shows every fact the decision is bound to — the object, the conflict, the version, every branch
     * in the order the decision is bound to them, and the choice — so the person sees exactly what is signed and sent.
     */
    fun conflictDecisionText(conflict: PolicySyncConflictLine, choice: PermissionConflictChoice): String {
        val sorted = conflict.branches.sortedBy { it.changeId }
        val chosen = when (choice) {
            PermissionConflictChoice.BRANCH_A -> "侧 A（变更 ${sorted.getOrNull(0)?.changeId ?: "未知"}）"
            PermissionConflictChoice.BRANCH_B -> "侧 B（变更 ${sorted.getOrNull(1)?.changeId ?: "未知"}）"
            PermissionConflictChoice.KEEP_STRICTER -> "保留现行较严状态（不做任何放宽）"
        }
        return "对象：${conflict.scopeKey}\n" +
            "冲突：${conflict.conflictId}\n" +
            "冲突版本：${conflict.revision}\n" +
            "全部分支（按 ID 排序）：${sorted.joinToString(separator = "，") { it.changeId }.ifEmpty { "（本机未持有）" }}\n" +
            "选择：$chosen\n" +
            "此裁决只作用于该对象的这一项能力，不触碰其他对象、能力、角色或工单。\n" +
            "此请求由本机安装密钥签名后发送给控制面；控制面只读取该签名，不会独立验证任何系统认证。"
    }
}

/**
 * The confirmed mutations of the private screen.
 *
 * Every mutation is the second half of a confirmation: the user saw the exact session, the
 * exact capability and the exact resource, and then said yes. The mutation therefore refuses
 * whenever the world is not the one the user saw:
 *
 * - the scope of the device is resolved again, so a pairing that was replaced between the
 *   confirmation and the write is never written to with the old confirmation;
 * - the target is read again, so a grant that is not the grant the user saw is never revoked
 *   "in its name";
 * - the write goes through the one trusted entry point of the user, so the change carries the
 *   origin of the screen and the sync of the permissions may read it as a decision of the user.
 *
 * A cancelled confirmation never reaches this object, so a cancel is never a write.
 */
internal object PolicyManagementMutations {

    /** The scope of the device is not the scope the user confirmed. */
    const val SCOPE_CHANGED = "scope-changed"

    /** The target is not the target the user confirmed. */
    const val TARGET_CHANGED = "target-changed"

    /** The session is not a session of the control plane. */
    const val NOT_A_CANONICAL_SESSION = "not-a-canonical-session"

    /** The subject of the change does not fit into a change. */
    const val SUBJECT_TOO_LONG = "subject-too-long"

    /** The new term is not an instant, so nothing was written. */
    const val EXPIRY_INVALID = "expiry-invalid"

    /** The capability is not one whose scope this screen may edit. */
    const val NOT_A_SYNCED_CAPABILITY = "not-a-synced-capability"

    /** The session holds no allow of this device for that capability, so there is no scope to edit. */
    const val NO_EXISTING_GRANT = "no-existing-grant"

    /** True when the scope of the device is still the scope the user confirmed. */
    fun scopeHolds(confirmed: PolicyAppScope, current: PolicyAppScope?): Boolean =
        current != null && current.digest == confirmed.digest

    /**
     * Takes one grant of this device back.
     *
     * The revoke names the exact capability and the exact resource of the grant, so it reaches
     * that one entry of that one session and nothing else. A grant that is not there any more,
     * or that is not the change the user saw, is refused and nothing is written.
     *
     * A grant of one **exact resource** is written with its own trusted origin, so the sync
     * reads it as the subtraction of that one resource and never as a retain-list: the control
     * plane does not have to have seen the whole reach of the grant, and a control plane of an
     * earlier build keeps the change in the durable queue of this device instead of losing it.
     * The change carries the causal base of the sync when there is one; without a base it is
     * still written, and the screen of the sync then shows plainly that it is local only.
     *
     * A grant of the **whole capability** keeps the behaviour it always had: it is a local
     * revoke of that capability and it is not sent to the control plane at all.
     */
    fun revokeGrant(
        confirmed: PolicyAppScope,
        currentScope: () -> PolicyAppScope?,
        storeOf: (PolicyAppScope) -> PolicyStore,
        grant: PolicyLocalGrant,
        syncBaseRevision: (PolicyAppScope) -> Long? = { null },
    ): PolicyMutationOutcome {
        if (!scopeHolds(confirmed, currentScope())) return PolicyMutationOutcome.Refused(SCOPE_CHANGED)
        val store = storeOf(confirmed)
        val entry = store.effectivePolicy(grant.session).entries.firstOrNull {
            it.capability == grant.capability && it.subject == grant.subject
        }
        if (entry == null || !PolicyManagementModel.isLocalGrant(entry) || entry.change?.changeId != grant.changeId) {
            return PolicyMutationOutcome.Refused(TARGET_CHANGED)
        }
        val subject = grant.subject
            ?: return write(store.policyOperator().revokeByUser(
                session = grant.session,
                capability = grant.capability,
                subject = null,
                note = "用户在设备上收回",
                syncBaseRevision = null,
            ))
        return write(store.policyOperator().revokeResourceByUser(
            session = grant.session,
            capability = grant.capability,
            subject = subject,
            note = "用户在设备上收回一个资源",
            syncBaseRevision = if (PolicyManagementModel.canSyncGrantRevoke(grant)) syncBaseRevision(confirmed) else null,
        ))
    }

    /**
     * Sets, shortens, extends or takes away the term of one grant of this device.
     *
     * The grant is read again when the user confirms: a grant that is not there any more, that
     * was taken back, that was replaced by a newer decision or that is not the change the user
     * saw is refused and nothing is written. An old confirmation can therefore never bring a
     * grant back and can never retime a grant that a newer decision replaced.
     *
     * A `null` term takes the term away: the grant becomes permanent again. It is the absence
     * of the field and never a special date, so no old record is redefined by it.
     *
     * The term of one exact resource is a fact of this device: it is written without a causal
     * base, so it is never sent and it can never become the term of the whole capability.
     */
    fun setGrantExpiry(
        confirmed: PolicyAppScope,
        currentScope: () -> PolicyAppScope?,
        storeOf: (PolicyAppScope) -> PolicyStore,
        grant: PolicyLocalGrant,
        expiresAt: String?,
        syncBaseRevision: (PolicyAppScope) -> Long? = { null },
    ): PolicyMutationOutcome {
        if (!scopeHolds(confirmed, currentScope())) return PolicyMutationOutcome.Refused(SCOPE_CHANGED)
        if (expiresAt != null && !PolicyExpiry.isInstant(expiresAt)) {
            return PolicyMutationOutcome.Refused(EXPIRY_INVALID)
        }
        val store = storeOf(confirmed)
        val entry = store.effectivePolicy(grant.session).entries.firstOrNull {
            it.capability == grant.capability && it.subject == grant.subject
        }
        if (entry == null || !PolicyManagementModel.isLocalGrant(entry) || entry.change?.changeId != grant.changeId) {
            return PolicyMutationOutcome.Refused(TARGET_CHANGED)
        }
        return write(store.policyOperator().setExpiryByUser(
            session = grant.session,
            capability = grant.capability,
            subject = grant.subject,
            expiresAt = expiresAt,
            note = if (expiresAt == null) "用户在设备上取消有效期" else "用户在设备上设置有效期",
            syncBaseRevision = if (PolicyManagementModel.canSyncExpiryEdit(grant)) syncBaseRevision(confirmed) else null,
        ))
    }

    /**
     * Adds one exact resource to the scope of a capability an existing session already holds.
     *
     * It is an edit of the scope of an existing session and not a new grant of anything else:
     * the session has to hold an allow of this device for that capability already, the resource
     * is named exactly and is resolved again when the user confirms, and nothing else of the
     * grant — no other resource, no term, no other capability, no other session — is read or
     * written.
     */
    fun expandScopeByUser(
        confirmed: PolicyAppScope,
        currentScope: () -> PolicyAppScope?,
        storeOf: (PolicyAppScope) -> PolicyStore,
        session: PolicySessionKey,
        capability: PolicyCapability,
        confirmedToken: String,
        resolveToken: () -> String?,
        syncBaseRevision: (PolicyAppScope) -> Long?,
    ): PolicyMutationOutcome {
        if (!scopeHolds(confirmed, currentScope())) return PolicyMutationOutcome.Refused(SCOPE_CHANGED)
        if (session.namespace != PolicySessionNamespace.CANONICAL) {
            return PolicyMutationOutcome.Refused(NOT_A_CANONICAL_SESSION)
        }
        if (capability !in PermissionSyncCapture.SYNCED_CAPABILITIES) {
            return PolicyMutationOutcome.Refused(NOT_A_SYNCED_CAPABILITY)
        }
        if (confirmedToken.isBlank() || !PermissionSyncWire.isName(confirmedToken)) {
            return PolicyMutationOutcome.Refused(TARGET_CHANGED)
        }
        if (resolveToken() != confirmedToken) return PolicyMutationOutcome.Refused(TARGET_CHANGED)
        val store = storeOf(confirmed)
        val held = store.effectivePolicy(session).entries.any {
            it.capability == capability && PolicyManagementModel.isLocalGrant(it)
        }
        if (!held) return PolicyMutationOutcome.Refused(NO_EXISTING_GRANT)
        return write(store.policyOperator().allowByUser(
            session = session,
            capability = capability,
            subject = confirmedToken,
            note = "用户在设备上扩展此能力的范围",
            syncBaseRevision = syncBaseRevision(confirmed),
        ))
    }

    /** Revokes a whole session, the blanket of it, for the scope the user confirmed. */
    fun revokeSession(
        confirmed: PolicyAppScope,
        currentScope: () -> PolicyAppScope?,
        storeOf: (PolicyAppScope) -> PolicyStore,
        syncBaseRevision: (PolicyAppScope) -> Long?,
        session: PolicySessionKey,
    ): PolicyMutationOutcome {
        if (!scopeHolds(confirmed, currentScope())) return PolicyMutationOutcome.Refused(SCOPE_CHANGED)
        return write(storeOf(confirmed).policyOperator().revokeByUser(
            session = session,
            capability = PolicyCapability.SESSION,
            note = "用户在设备上撤销",
            syncBaseRevision = syncBaseRevision(confirmed),
        ))
    }

    /**
     * Allows one resolved target of the phone use for one session of the control plane.
     *
     * The identity of the target is resolved again when the user confirms, so the entry of the
     * allowlist names the app that is really there at that moment and never a token that was
     * resolved before the confirmation.
     */
    fun allowTarget(
        confirmed: PolicyAppScope,
        currentScope: () -> PolicyAppScope?,
        storeOf: (PolicyAppScope) -> PolicyStore,
        syncBaseRevision: (PolicyAppScope) -> Long?,
        session: PolicySessionKey,
        confirmedToken: String,
        resolveToken: () -> String?,
    ): PolicyMutationOutcome {
        if (!scopeHolds(confirmed, currentScope())) return PolicyMutationOutcome.Refused(SCOPE_CHANGED)
        if (session.namespace != PolicySessionNamespace.CANONICAL) {
            return PolicyMutationOutcome.Refused(NOT_A_CANONICAL_SESSION)
        }
        if (confirmedToken.isBlank() || resolveToken() != confirmedToken) {
            return PolicyMutationOutcome.Refused(TARGET_CHANGED)
        }
        val result = try {
            storeOf(confirmed).policyOperator().allowByUser(
                session = session,
                capability = PolicyCapability.PHONE_USE,
                subject = confirmedToken,
                note = "用户在设备上允许",
                syncBaseRevision = syncBaseRevision(confirmed),
            )
        } catch (failure: IllegalArgumentException) {
            // The identity of the target does not fit into a change, so nothing was written.
            PolicyWriteResult.Refused(SUBJECT_TOO_LONG)
        }
        return write(result)
    }

    /** The outcome of the trusted write entry point. */
    private fun write(result: PolicyWriteResult): PolicyMutationOutcome = when (result) {
        is PolicyWriteResult.Recorded -> PolicyMutationOutcome.Recorded(result.change)
        is PolicyWriteResult.Refused -> PolicyMutationOutcome.Refused(result.reason)
    }
}
