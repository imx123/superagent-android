package superagent.android.policy

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import superagent.android.memory.candidate.MemoryInstallationManager
import superagent.android.memory.candidate.MemoryStatementSigner
import superagent.android.node.NodeConnectionConfig
import superagent.android.node.NodeCredentialStore
import superagent.android.permission.OkHttpPermissionConflictDecisionTransport
import superagent.android.permission.PermissionConflictChoice
import superagent.android.permission.PermissionConflictDecisionAnswer
import superagent.android.permission.PermissionConflictDecisionSender
import superagent.android.permission.PermissionConflictView
import superagent.android.permission.PermissionSyncStore
import superagent.android.phone.Ledger
import superagent.android.phone.LedgerRow
import superagent.android.phone.StateMark
import superagent.android.phone.TrialActivity
import superagent.android.phone.TrialAlarm
import superagent.android.phone.TrialNote
import superagent.android.phone.TrialSection
import superagent.android.phone.TrialSheet
import superagent.android.phone.TrialTheme
import superagent.android.phone.TrialTopBar
import superagent.android.phone.WorkState

/**
 * The private screen of the policy of this device.
 *
 * The screen shows the exact effective policy of every session this device knows. It lets the
 * user take back one allow of this device for one exact session, one exact capability and one
 * exact resource, and it lets the user revoke one whole session. A revoke stops the next call
 * of that session right away, even when the control plane allows the session, and it never
 * touches another session.
 *
 * Every write is the second half of a confirmation. The confirmation shows the exact session,
 * the capability, the resource and what the change does, and the write goes through the one
 * trusted entry point of the user. The scope of the device is resolved again when the user
 * confirms, so a pairing that was replaced while the confirmation was open is never written to
 * with the old confirmation. A cancelled confirmation writes nothing.
 *
 * The screen belongs to the user of the device:
 *
 * - it is not exported, so no other app can open it;
 * - it takes no parameter from the intent that opens it, so no generic intent of the system
 *   can name a session of the policy;
 * - it is not reachable from a model, from a plugin or from an MCP server, because none of
 *   them holds a writer of the store;
 * - it is not reachable from a custom command of the shell, because this build declares no
 *   provider for one;
 * - release builds protect the window from screenshots and the preview in
 *   the recents of the system.
 *
 * The screen reads the durable state of this device and nothing else. It starts no sync, it
 * polls nothing in the background and it writes nothing but the changes the user confirmed, so
 * a rebuild of the page never happens behind the back of the user. What the user typed is kept
 * over a rebuild of the page.
 */
class PolicyManagementActivity : TrialActivity() {

    /** The line that tells what happened, kept over a rebuild of the page. */
    private var status by mutableStateOf(PolicyStatus())

    /** The session id the user typed, kept over a rebuild of the page. */
    private val typedSessionIds = mutableStateMapOf<String, String>()

    /** The package names the user typed for the sessions, kept over a rebuild of the page. */
    private val targetDrafts = mutableStateMapOf<Pair<String, PolicySessionKey>, String>()

    /** The dialog that is open, or null when no dialog is open. */
    private var dialog by mutableStateOf<PolicyDialog?>(null)

    /** The term the user typed, kept while the dialog of the term is open. */
    private var expiryDraft by mutableStateOf("")

    /** The resource the user typed, kept while the dialog of the scope is open. */
    private var expandDraft by mutableStateOf("")

    /** The page of every scope of this device, as it was read the last time. */
    private var page by mutableStateOf(PolicyPage())

    /** The counter that asks the page to go back to the top after a change. */
    private var scrollHome by mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        setContent {
            TrialTheme {
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    topBar = { TrialTopBar("权限管理", onBack = { finish() }) },
                ) { padding ->
                    PolicyScreen(
                        padding = padding,
                        page = page,
                        status = status,
                        typedSessionIds = typedSessionIds,
                        targetDrafts = targetDrafts,
                        scrollHome = scrollHome,
                        onRefresh = { refresh(keepPosition = true) },
                        onRevokeSession = ::onRevoke,
                        onRevokeGrant = ::onRevokeGrant,
                        onEditExpiry = ::onEditExpiry,
                        onExpandScope = ::onExpandScope,
                        onAllowTarget = ::onAllowTarget,
                        onRevokeTyped = ::onRevokeTyped,
                        onDecide = ::onDecide,
                        onTypedSessionChanged = { digest, value -> typedSessionIds[digest] = value },
                        onTargetDraftChanged = { key, value -> targetDrafts[key] = value },
                    )
                }
                PolicyDialogHost(
                    dialog = dialog,
                    expiryDraft = expiryDraft,
                    expandDraft = expandDraft,
                    onExpiryDraft = { expiryDraft = it },
                    onExpandDraft = { expandDraft = it },
                    onDismiss = { dialog = null },
                    onSetExpiry = ::onSetExpiry,
                    onSetPermanent = ::onSetPermanent,
                    onExpandResource = ::onExpandResource,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // The page is read again when the screen comes back to the front and after a change the
        // user made. Nothing refreshes the page on its own, so nothing takes the field the user
        // is typing in away from them.
        refresh(keepPosition = true)
    }

    // ------------------------------------------------------------------- ui

    /**
     * Reads the page of every scope of this device again.
     *
     * The page is not rebuilt by hand: the state of the page is read again and the screen draws
     * it. A change of the user is followed by a read that starts at the top of the page, so the
     * line that tells what happened is in sight; the read that follows the return to the front
     * keeps the place the user left.
     */
    private fun refresh(keepPosition: Boolean = false) {
        val scopes = PolicyManagement.scopes(this)
        page = PolicyPage(scopes.map { scopePage(it) })
        if (!keepPosition) scrollHome++
    }

    /** The page of one scope of this device. */
    private fun scopePage(scope: PolicyAppScope): PolicyScopePage {
        val store = PolicyStore.open(this, scope)
        val sessions = sessionsOf(scope, store)
        return PolicyScopePage(
            scope = scope,
            sessions = sessions.map { sessionPage(scope, store, it) },
            sync = if (scope.kind == PolicyScopeKind.ACCOUNT) syncPage(scope, store) else null,
        )
    }

    /** The page of one session of one scope. */
    private fun sessionPage(
        scope: PolicyAppScope,
        store: PolicyStore,
        session: PolicySessionKey,
    ): PolicySessionPage {
        val name = PolicySessionDirectory.sessions(scope).firstOrNull { it.session == session }?.label
            ?.takeUnless { it == session.sessionId }
        val snapshot = store.effectivePolicy(session)
        return PolicySessionPage(
            session = session,
            title = "会话 ${session.sessionId}（${namespaceName(session.namespace)}）" +
                (if (name.isNullOrEmpty()) "" else " · $name"),
            entries = snapshot.entries.map { entryPage(it) },
            // Only an allow of the user of this device may be taken back here. A permission that
            // came down from the control plane is shown above as it is and is never offered as
            // something this device may grant or widen.
            grants = PolicyManagementModel.localGrants(snapshot).map { grantPage(it) },
        )
    }

    /** One entry of the effective policy of one session, as the page shows it. */
    private fun entryPage(entry: PolicyEntry): PolicyEntryPage = PolicyEntryPage(
        title = entry.capability.wire + (entry.subject?.let { " · $it" } ?: ""),
        allowed = entry.decision.allowed,
        detail = "（${entry.decision.reason}，修订 ${entry.decision.revision ?: 0}，" +
            "来源：${PolicyManagementModel.sourceLabel(entry)}）" +
            (if (entry.decision.reason == PolicyReason.STORE_UNREADABLE && PolicyManagementModel.isLocalGrant(entry))
                " · 有效期未知（不可用）" else ""),
        expiresAt = entry.change?.expiresAt?.takeUnless { entry.decision.reason == PolicyReason.STORE_UNREADABLE },
    )

    /** One allow of this device that the user may take back, as the page shows it. */
    private fun grantPage(grant: PolicyLocalGrant): PolicyGrantPage = PolicyGrantPage(
        grant = grant,
        title = "本机允许：${grant.capability.wire} · " +
            PolicyManagementModel.subjectLabel(grant.subject) +
            "（修订 ${grant.revision}）",
        expiry = PolicyManagementModel.expiryState(grant),
        state = termState(grant),
    )

    /**
     * The state of the term of one allow, as a line and a word.
     *
     * A grant without a term is in force, a grant whose term is still to come is in force and a
     * grant whose term is over is not. An unreadable term remains unknown and unusable,
     * rather than presenting it as a known past instant.
     */
    private fun termState(grant: PolicyLocalGrant): WorkState {
        if (grant.termUnknown) return WorkState.Unconfirmed
        val expiresAt = grant.expiresAt ?: return WorkState.Live
        val at = PolicyExpiry.millisOf(expiresAt) ?: return WorkState.Unconfirmed
        return if (PolicyClock.system().nowMillis() < at) WorkState.Live else WorkState.Stopped
    }

    /**
     * The read only view of the sync of the permissions of the account of this scope.
     *
     * The view is read from the durable state of the permission sync of the paired endpoint and
     * node of this scope, and from the change log of this scope. It never reads a counter of
     * the process, so a sync of another account never shows up here, and it never writes.
     */
    private fun syncPage(scope: PolicyAppScope, store: PolicyStore): PolicySyncPage {
        val snapshot = try {
            PermissionSyncStore.open(this, scope.endpointOrigin, scope.nodeId).readOnlySnapshot()
        } catch (failure: Exception) {
            null
        }
        val changes = try {
            store.readChanges()
        } catch (failure: Exception) {
            null
        }
        if (snapshot == null || changes == null) {
            return PolicySyncPage(
                unknown = "未知：本机的同步状态或策略日志无法读取，此处不作任何判断。",
                view = null,
                conflicts = emptyList(),
            )
        }
        val view = PolicyManagementSync.view(changes, snapshot)
        if (!view.readable) {
            return PolicySyncPage(
                unknown = "未知：本机的同步状态无法完整读取，此处不作任何判断。",
                view = null,
                conflicts = emptyList(),
            )
        }
        return PolicySyncPage(unknown = null, view = view, conflicts = snapshot.conflicts)
    }

    // --------------------------------------------------------------- actions

    /** Takes one allow of this device back, after the user confirmed the exact entry. */
    private fun onRevokeGrant(scope: PolicyAppScope, grant: PolicyLocalGrant) {
        confirm(
            title = "收回这一项权限",
            message = PolicyManagementModel.revokeGrantText(
                grant,
                canQueue = PolicyManagementModel.canSyncGrantRevoke(grant) && syncBaseRevision(scope) != null,
            ),
        ) {
            val outcome = PolicyManagementMutations.revokeGrant(
                confirmed = scope,
                currentScope = { currentScope(scope) },
                storeOf = { PolicyStore.open(this, it) },
                grant = grant,
                syncBaseRevision = { syncBaseRevision(it) },
            )
            val pending = (outcome as? PolicyMutationOutcome.Recorded)?.change?.syncBaseRevision != null
            status = describe(outcome, if (pending) "已在本机收回，待同步" else "已在本机收回")
            refresh()
        }
    }

    /**
     * Asks the user for the new term of one allow, and writes nothing until the user confirms.
     *
     * The user chooses between two explicit things: **no term at all** — the grant is permanent
     * again — or a date and a time they type. There is no third choice and no default, so a
     * term is never set by accident and never guessed. The instant that is written is the
     * instant the confirmation shows, in UTC.
     */
    private fun onEditExpiry(scope: PolicyAppScope, grant: PolicyLocalGrant) {
        expiryDraft = ""
        dialog = PolicyDialog.Expiry(scope, grant)
    }

    /** Reads the term the user typed, and asks for the confirmation of it. */
    private fun onSetExpiry(scope: PolicyAppScope, grant: PolicyLocalGrant, typed: String) {
        val instant = PolicyExpiry.fromLocalDateTime(typed)
        if (instant == null) {
            status = PolicyStatus("时间格式无效，未做任何更改。", WorkState.Stopped, "未做任何更改")
            dialog = null
            refresh()
            return
        }
        dialog = null
        confirmExpiry(scope, grant, instant)
    }

    /** Takes the term away, and asks for the confirmation of it. */
    private fun onSetPermanent(scope: PolicyAppScope, grant: PolicyLocalGrant) {
        dialog = null
        confirmExpiry(scope, grant, null)
    }

    /** Confirms the exact new term of one allow, and writes it only when the user says yes. */
    private fun confirmExpiry(scope: PolicyAppScope, grant: PolicyLocalGrant, expiresAt: String?) {
        confirm(
            title = "确认有效期变更",
            message = PolicyManagementModel.expiryText(
                grant,
                expiresAt,
                canQueue = PolicyManagementModel.canSyncExpiryEdit(grant) && syncBaseRevision(scope) != null,
            ),
        ) {
            val outcome = PolicyManagementMutations.setGrantExpiry(
                confirmed = scope,
                currentScope = { currentScope(scope) },
                storeOf = { PolicyStore.open(this, it) },
                grant = grant,
                expiresAt = expiresAt,
                syncBaseRevision = { syncBaseRevision(it) },
            )
            status = describe(
                outcome,
                when {
                    expiresAt == null && grant.termUnknown -> "已取消本机有效期；控制面限制尚不明确，仍不可用"
                    expiresAt == null -> "已取消本机有效期"
                    else -> "已设置本机有效期至 $expiresAt"
                },
            )
            refresh()
        }
    }

    /**
     * Adds one exact resource to the scope of a capability this session already holds.
     *
     * It is an edit of an existing scope and not a new grant: the session has to hold an allow
     * of this device for that capability already. The resource of the phone use is the identity
     * the platform resolved, so the entry names the app that is really there and never a name
     * that was typed, and it is resolved again when the user confirms.
     */
    private fun onExpandScope(scope: PolicyAppScope, grant: PolicyLocalGrant) {
        expandDraft = ""
        dialog = PolicyDialog.Expand(scope, grant)
    }

    /** Reads the resource the user typed, and asks for the confirmation of it. */
    private fun onExpandResource(scope: PolicyAppScope, grant: PolicyLocalGrant, typed: String) {
        val phoneUse = grant.capability == PolicyCapability.PHONE_USE
        val trimmed = typed.trim()
        if (trimmed.isEmpty()) {
            status = PolicyStatus("请先填写资源名称。", WorkState.Flag, "需要输入")
            dialog = null
            refresh()
            return
        }
        val identity = if (phoneUse) AndroidPhoneUseTargetResolver(this).resolve(trimmed)?.token else trimmed
        if (identity == null) {
            status = PolicyStatus("无法解析该资源，未做任何更改。", WorkState.Stopped, "未做任何更改")
            dialog = null
            refresh()
            return
        }
        dialog = null
        confirm(
            title = "确认扩展授权范围",
            message = PolicyManagementModel.expandScopeText(
                grant.session,
                grant.capability,
                identity,
                canQueue = scope.kind == PolicyScopeKind.ACCOUNT && syncBaseRevision(scope) != null,
            ),
        ) {
            val outcome = PolicyManagementMutations.expandScopeByUser(
                confirmed = scope,
                currentScope = { currentScope(scope) },
                storeOf = { PolicyStore.open(this, it) },
                session = grant.session,
                capability = grant.capability,
                confirmedToken = identity,
                resolveToken = {
                    if (phoneUse) {
                        AndroidPhoneUseTargetResolver(this).resolve(trimmed)?.token
                    } else {
                        trimmed
                    }
                },
                syncBaseRevision = { syncBaseRevision(it) },
            )
            status = describe(outcome, "已在该能力的范围内增加此资源")
            refresh()
        }
    }

    /** Revokes one session of one scope, after the user confirmed it. */
    private fun onRevoke(scope: PolicyAppScope, session: PolicySessionKey) {
        confirm(
            title = "撤销整个会话",
            message = PolicyManagementModel.revokeSessionText(session, scope.kind == PolicyScopeKind.ACCOUNT),
        ) {
            val outcome = PolicyManagementMutations.revokeSession(
                confirmed = scope,
                currentScope = { currentScope(scope) },
                storeOf = { PolicyStore.open(this, it) },
                syncBaseRevision = { syncBaseRevision(it) },
                session = session,
            )
            status = describe(outcome, "已撤销该会话的权限")
            refresh()
        }
    }

    /** Revokes the session whose id the user typed. */
    private fun onRevokeTyped(scope: PolicyAppScope, typed: String) {
        val trimmed = typed.trim()
        if (trimmed.isEmpty()) {
            status = PolicyStatus("请先填写会话 ID。", WorkState.Flag, "需要输入")
            refresh()
            return
        }
        val session = PolicySessionKey.canonicalOrNull(trimmed)
        if (session == null) {
            status = PolicyStatus("会话 ID 无效。", WorkState.Flag, "会话 ID 无效")
            refresh()
            return
        }
        onRevoke(scope, session)
    }

    /**
     * Allows one target of the phone use for one session of the control plane.
     *
     * The allow is written for the identity the platform resolved, so the allowlist of the
     * session names the app that was really looked at. An app that the platform cannot
     * resolve is never allowed, so a name that was made up is never an entry of the
     * allowlist. The identity is resolved again when the user confirms, so the entry names the
     * app that is really there at that moment.
     */
    private fun onAllowTarget(scope: PolicyAppScope, session: PolicySessionKey, packageName: String) {
        val trimmed = packageName.trim()
        if (trimmed.isEmpty()) {
            status = PolicyStatus("请先填写应用包名。", WorkState.Flag, "需要输入")
            refresh()
            return
        }
        val identity = AndroidPhoneUseTargetResolver(this).resolve(trimmed)
        if (identity == null) {
            status = PolicyStatus("无法解析该应用，未做任何更改。", WorkState.Stopped, "未做任何更改")
            refresh()
            return
        }
        confirm(
            title = "允许此会话使用一个应用",
            message = PolicyManagementModel.allowTargetText(session, identity.token),
        ) {
            val outcome = PolicyManagementMutations.allowTarget(
                confirmed = scope,
                currentScope = { currentScope(scope) },
                storeOf = { PolicyStore.open(this, it) },
                syncBaseRevision = { syncBaseRevision(it) },
                session = session,
                confirmedToken = identity.token,
                resolveToken = { AndroidPhoneUseTargetResolver(this).resolve(trimmed)?.token },
            )
            status = describe(outcome, "已允许该会话使用此应用")
            refresh()
        }
    }

    /**
     * Asks the user to decide about one conflict, and sends nothing until the user says yes.
     *
     * The pairing of the device is resolved again when the user confirms, and the conflict is read again from the
     * durable state of this device: a pairing that was replaced, a conflict that is not open any more and a view whose
     * version or branches moved are all refused here, and nothing is signed and nothing is sent.
     */
    private fun onDecide(scope: PolicyAppScope, conflict: PermissionConflictView, choice: PermissionConflictChoice) {
        val line = PolicySyncConflictLine(
            conflictId = conflict.conflictId,
            scopeKey = conflict.scopeKey,
            revision = conflict.revision,
            capability = conflict.capability,
            grants = conflict.effective.map { grant ->
                PolicySyncGrantLine(grant.capability, grant.resourceScope, grant.app, grant.appGroup, grant.expiry,grant.resourceExpiries)
            },
            branches = PolicyManagementSync.branchLines(conflict),
        )
        confirm(
            title = "确认权限冲突裁决",
            message = PolicyManagementModel.conflictDecisionText(line, choice),
        ) {
            if (!PolicyManagementMutations.scopeHolds(scope, currentScope(scope))) {
                status = PolicyStatus("配对已变更，未发送任何裁决。", WorkState.Flag, "未发送")
                refresh()
                return@confirm
            }
            val fresh = try {
                PermissionSyncStore.open(this, scope.endpointOrigin, scope.nodeId).conflicts()
                    .firstOrNull { it.conflictId == conflict.conflictId }
            } catch (failure: Exception) {
                null
            }
            if (fresh == null || fresh.revision != conflict.revision
                || fresh.sortedBranchIds() != conflict.sortedBranchIds()) {
                status = PolicyStatus(
                    "该冲突的视图已过期或已不处于未决状态，未发送任何裁决；请刷新后重新选择。",
                    WorkState.Flag,
                    "未发送",
                )
                refresh()
                return@confirm
            }
            sendDecision(fresh, choice)
        }
    }

    /** Builds, signs and sends one decision, on a thread of its own, and shows what really happened. */
    private fun sendDecision(conflict: PermissionConflictView, choice: PermissionConflictChoice) {
        status = PolicyStatus("正在发送裁决……", WorkState.Waiting, "正在发送")
        refresh()
        Thread {
            val answer = try {
                val enrollment = NodeCredentialStore(applicationContext).read()
                if (enrollment == null) {
                    PermissionConflictDecisionAnswer.NotSent("not-enrolled")
                } else {
                    val config = NodeConnectionConfig(
                        endpoint = enrollment.endpoint,
                        nodeId = enrollment.nodeId,
                        credential = enrollment.credential,
                        tlsFingerprint = enrollment.tlsFingerprint,
                    )
                    val sender = PermissionConflictDecisionSender(
                        nodeId = enrollment.nodeId,
                        installation = MemoryInstallationManager.open(applicationContext).current(),
                        key = MemoryStatementSigner(),
                        transport = OkHttpPermissionConflictDecisionTransport(config),
                        now = { PolicyExpiry.format(System.currentTimeMillis()) },
                    )
                    sender.send(conflict, choice)
                }
            } catch (failure: Exception) {
                PermissionConflictDecisionAnswer.NotSent("internal-error")
            }
            runOnUiThread {
                status = describeDecision(answer)
                refresh()
            }
        }.start()
    }

    /** The text of the outcome of one decision. An unconfirmed state is shown as a fact and never as a success. */
    private fun describeDecision(answer: PermissionConflictDecisionAnswer): PolicyStatus = when (answer) {
        is PermissionConflictDecisionAnswer.Accepted -> PolicyStatus(
            "控制面已写入裁决（修订 ${answer.revision}，" +
                (if (answer.replayed) "重放同一裁决" else "首次生效") + "）。",
            WorkState.Live,
            "控制面已写入",
        )
        is PermissionConflictDecisionAnswer.Refused -> PolicyStatus(
            "控制面拒绝该裁决，未写入任何内容：${answer.code}。请刷新后重新选择。",
            WorkState.Stopped,
            "控制面已拒绝",
        )
        PermissionConflictDecisionAnswer.Unreachable -> PolicyStatus(
            "未确认：裁决未到达控制面或应答丢失，控制面是否已写入未知；可再次确认同一裁决。",
            WorkState.Unconfirmed,
            "未证实",
        )
        is PermissionConflictDecisionAnswer.NotSent -> PolicyStatus(
            "未发送任何裁决：${answer.code}。",
            WorkState.Stopped,
            "未发送",
        )
    }

    /**
     * Asks the user to confirm, and does nothing at all when the user does not.
     *
     * A cancel closes the dialog and calls nothing, so a cancel is never a write.
     */
    private fun confirm(title: String, message: String, onConfirmed: () -> Unit) {
        dialog = PolicyDialog.Confirm(title, message) {
            dialog = null
            onConfirmed()
        }
    }

    /** The text of the outcome of a confirmed mutation. */
    private fun describe(outcome: PolicyMutationOutcome, done: String): PolicyStatus = when (outcome) {
        is PolicyMutationOutcome.Recorded -> PolicyStatus(
            "$done（修订 ${outcome.change.revision}）。",
            WorkState.Live,
            "已在本机记录",
        )
        is PolicyMutationOutcome.Refused -> PolicyStatus(
            "未做任何更改：${outcome.code}",
            WorkState.Stopped,
            "未做任何更改",
        )
    }

    // ---------------------------------------------------------------- helpers

    /**
     * The scope of this device right now.
     *
     * The account scope is read from the pairing of the device again, so a pairing that was
     * replaced is a different scope and the confirmation of the old one no longer holds.
     */
    private fun currentScope(scope: PolicyAppScope): PolicyAppScope? =
        if (scope.kind == PolicyScopeKind.LOCAL) PolicyAppScope.local() else PolicyManagement.accountScope(this)

    private fun syncBaseRevision(scope: PolicyAppScope): Long? {
        if (scope.kind != PolicyScopeKind.ACCOUNT) return null
        return runCatching {
            PermissionSyncStore.open(this, scope.endpointOrigin, scope.nodeId).pullCursor()
        }.getOrNull()
    }

    /**
     * The sessions of one scope.
     *
     * The sessions of the store and the sessions of the directory are joined, so a session
     * that never had a change is shown as well. The sessions of the other namespace are never
     * shown here, so the local tasks and the sessions of the control plane stay apart.
     */
    private fun sessionsOf(scope: PolicyAppScope, store: PolicyStore): List<PolicySessionKey> {
        val namespace = if (scope.kind == PolicyScopeKind.LOCAL) {
            PolicySessionNamespace.LOCAL
        } else {
            PolicySessionNamespace.CANONICAL
        }
        val sessions = LinkedHashSet<PolicySessionKey>()
        for (session in store.knownSessions()) {
            if (session.namespace == namespace) sessions += session
        }
        for (descriptor in PolicySessionDirectory.sessions(scope)) {
            if (descriptor.session.namespace == namespace) sessions += descriptor.session
        }
        return sessions.toList()
    }

    /** The name of a namespace, for the screen. */
    private fun namespaceName(namespace: PolicySessionNamespace): String = when (namespace) {
        PolicySessionNamespace.CANONICAL -> "控制台会话"
        PolicySessionNamespace.LOCAL -> "本机会话"
    }
}

/** The line of the page that tells what happened, as a line and a word and a text. */
private data class PolicyStatus(
    val text: String = "",
    val state: WorkState? = null,
    val word: String? = null,
)

/** The dialog that is open on the screen, or null when no dialog is open. */
private sealed interface PolicyDialog {

    /** The confirmation of one change. Nothing is written until the user says yes. */
    class Confirm(val title: String, val message: String, val onConfirmed: () -> Unit) : PolicyDialog

    /** The new term of one allow of this device. */
    class Expiry(val scope: PolicyAppScope, val grant: PolicyLocalGrant) : PolicyDialog

    /** One resource that is added to the scope of a capability. */
    class Expand(val scope: PolicyAppScope, val grant: PolicyLocalGrant) : PolicyDialog
}

/** The page of every scope of this device, as it was read. */
private data class PolicyPage(
    val scopes: List<PolicyScopePage> = emptyList(),
)

/** The page of one scope of this device. */
private data class PolicyScopePage(
    val scope: PolicyAppScope,
    val sessions: List<PolicySessionPage> = emptyList(),
    val sync: PolicySyncPage? = null,
)

/** The page of one session of one scope. */
private data class PolicySessionPage(
    val session: PolicySessionKey,
    val title: String,
    val entries: List<PolicyEntryPage> = emptyList(),
    val grants: List<PolicyGrantPage> = emptyList(),
)

/** One entry of the effective policy of one session. */
private data class PolicyEntryPage(
    val title: String,
    val allowed: Boolean,
    val detail: String,
    val expiresAt: String?,
)

/** One allow of this device that the user may take back. */
private data class PolicyGrantPage(
    val grant: PolicyLocalGrant,
    val title: String,
    val expiry: String,
    val state: WorkState,
) {
    /** The word of the state of the term, beside the line that draws it. */
    val word: String get() = when (state) {
        WorkState.Live -> "有效"
        WorkState.Unconfirmed -> "未知 · 不可用"
        else -> "已到期"
    }
}

/**
 * The read only view of the sync of one account.
 *
 * The text of [unknown] is not null when the durable state of the sync could not be read: then
 * nothing below is known and the page says so instead of guessing.
 */
private data class PolicySyncPage(
    val unknown: String?,
    val view: PolicySyncView?,
    val conflicts: List<PermissionConflictView> = emptyList(),
)

// ------------------------------------------------------------------ the page

/**
 * The page of the policy: the refresh, the line that tells what happened, and every scope of
 * this device.
 */
@Composable
private fun PolicyScreen(
    padding: PaddingValues,
    page: PolicyPage,
    status: PolicyStatus,
    typedSessionIds: Map<String, String>,
    targetDrafts: Map<Pair<String, PolicySessionKey>, String>,
    scrollHome: Int,
    onRefresh: () -> Unit,
    onRevokeSession: (PolicyAppScope, PolicySessionKey) -> Unit,
    onRevokeGrant: (PolicyAppScope, PolicyLocalGrant) -> Unit,
    onEditExpiry: (PolicyAppScope, PolicyLocalGrant) -> Unit,
    onExpandScope: (PolicyAppScope, PolicyLocalGrant) -> Unit,
    onAllowTarget: (PolicyAppScope, PolicySessionKey, String) -> Unit,
    onRevokeTyped: (PolicyAppScope, String) -> Unit,
    onDecide: (PolicyAppScope, PermissionConflictView, PermissionConflictChoice) -> Unit,
    onTypedSessionChanged: (String, String) -> Unit,
    onTargetDraftChanged: (Pair<String, PolicySessionKey>, String) -> Unit,
) {
    val scroll = rememberScrollState()
    // A change of the user puts the top of the page back in sight, so the line that tells what
    // happened is never left below the fold.
    LaunchedEffect(scrollHome) { scroll.scrollTo(0) }
    Column(
        Modifier.fillMaxSize().padding(padding).verticalScroll(scroll)
            .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        OutlinedButton(
            onClick = onRefresh,
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("刷新权限和同步状态") }
        StatusBlock(status, page.scopes.size)
        page.scopes.forEach { scope ->
            ScopeBlock(
                scope = scope,
                typedSessionIds = typedSessionIds,
                targetDrafts = targetDrafts,
                onRevokeSession = onRevokeSession,
                onRevokeGrant = onRevokeGrant,
                onEditExpiry = onEditExpiry,
                onExpandScope = onExpandScope,
                onAllowTarget = onAllowTarget,
                onRevokeTyped = onRevokeTyped,
                onDecide = onDecide,
                onTypedSessionChanged = onTypedSessionChanged,
                onTargetDraftChanged = onTargetDraftChanged,
            )
        }
    }
}

/**
 * The line that tells what happened.
 *
 * The line of the page carries a state, so the state is drawn as a line and a word together.
 * A page without a state yet only carries a quiet note.
 */
@Composable
private fun StatusBlock(status: PolicyStatus, scopeCount: Int) {
    val text = when {
        status.text.isNotEmpty() -> status.text
        scopeCount == 1 -> "此设备尚未接入账号，只有本机会话的权限。"
        else -> ""
    }
    if (text.isEmpty()) return
    if (status.state == null || status.word == null) {
        TrialNote(text)
        return
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            StateMark(status.state, status.word)
            Text(text, style = MaterialTheme.typography.bodyMedium)
        }
    }
}

/** One scope of this device: its sessions, and what an account of it may do. */
@Composable
private fun ScopeBlock(
    scope: PolicyScopePage,
    typedSessionIds: Map<String, String>,
    targetDrafts: Map<Pair<String, PolicySessionKey>, String>,
    onRevokeSession: (PolicyAppScope, PolicySessionKey) -> Unit,
    onRevokeGrant: (PolicyAppScope, PolicyLocalGrant) -> Unit,
    onEditExpiry: (PolicyAppScope, PolicyLocalGrant) -> Unit,
    onExpandScope: (PolicyAppScope, PolicyLocalGrant) -> Unit,
    onAllowTarget: (PolicyAppScope, PolicySessionKey, String) -> Unit,
    onRevokeTyped: (PolicyAppScope, String) -> Unit,
    onDecide: (PolicyAppScope, PermissionConflictView, PermissionConflictChoice) -> Unit,
    onTypedSessionChanged: (String, String) -> Unit,
    onTargetDraftChanged: (Pair<String, PolicySessionKey>, String) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (scope.sessions.isEmpty()) {
            // An empty scope still gets its sheet of paper, so the page never falls back to a bare
            // title on the desk.
            TrialSection(title = "范围：${scope.scope.label}") {
                TrialNote("此范围内还没有会话。")
            }
        } else {
            Text("范围：${scope.scope.label}", style = MaterialTheme.typography.titleMedium)
        }
        scope.sessions.forEach { session ->
            SessionBlock(
                scope = scope.scope,
                session = session,
                targetDrafts = targetDrafts,
                onRevokeSession = onRevokeSession,
                onRevokeGrant = onRevokeGrant,
                onEditExpiry = onEditExpiry,
                onExpandScope = onExpandScope,
                onAllowTarget = onAllowTarget,
                onTargetDraftChanged = onTargetDraftChanged,
            )
        }
        if (scope.scope.kind == PolicyScopeKind.ACCOUNT) {
            RevokeByIdBlock(
                typed = typedSessionIds[scope.scope.digest].orEmpty(),
                onTypedChanged = { value -> onTypedSessionChanged(scope.scope.digest, value) },
                onRevokeTyped = { value -> onRevokeTyped(scope.scope, value) },
            )
            SyncBlock(scope = scope.scope, sync = scope.sync, onDecide = onDecide)
        }
    }
}

/** One session of one scope: what holds for it, and what this device may take back. */
@Composable
private fun SessionBlock(
    scope: PolicyAppScope,
    session: PolicySessionPage,
    targetDrafts: Map<Pair<String, PolicySessionKey>, String>,
    onRevokeSession: (PolicyAppScope, PolicySessionKey) -> Unit,
    onRevokeGrant: (PolicyAppScope, PolicyLocalGrant) -> Unit,
    onEditExpiry: (PolicyAppScope, PolicyLocalGrant) -> Unit,
    onExpandScope: (PolicyAppScope, PolicyLocalGrant) -> Unit,
    onAllowTarget: (PolicyAppScope, PolicySessionKey, String) -> Unit,
    onTargetDraftChanged: (Pair<String, PolicySessionKey>, String) -> Unit,
) {
    TrialSection(title = session.title) {
        if (session.entries.isNotEmpty()) {
            Ledger {
                session.entries.forEachIndexed { index, entry ->
                    LedgerRow(
                        title = entry.title,
                        state = if (entry.allowed) WorkState.Live else WorkState.Stopped,
                        word = if (entry.allowed) "允许" else "拒绝",
                        facts = listOfNotNull(entry.detail, entry.expiresAt?.let { "有效期至 $it" }),
                        rule = index > 0,
                    )
                }
            }
        }
        if (session.grants.isEmpty()) {
            TrialNote("此会话没有可收回的本机允许条目。")
        } else {
            Ledger {
                session.grants.forEachIndexed { index, grant ->
                    LedgerRow(
                        title = grant.title,
                        state = grant.state,
                        word = grant.word,
                        facts = listOf(grant.expiry),
                        rule = index > 0,
                        actions = {
                            // The term of an allow is edited here and nowhere else: the screen
                            // takes no value from an intent, a model, a plugin or a command, so
                            // nothing but the hand of the user can set, shorten, extend or take
                            // away a term.
                            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                TextButton(
                                    onClick = { onRevokeGrant(scope, grant.grant) },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                ) { Text("收回此条") }
                                TextButton(
                                    onClick = { onEditExpiry(scope, grant.grant) },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                ) { Text("修改有效期") }
                                TextButton(
                                    onClick = { onExpandScope(scope, grant.grant) },
                                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                ) { Text("向此能力增加一个资源") }
                            }
                        },
                    )
                }
            }
        }
        OutlinedButton(
            onClick = { onRevokeSession(scope, session.session) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("撤销此会话的权限") }
        if (session.session.namespace == PolicySessionNamespace.CANONICAL) {
            val draftKey = scope.digest to session.session
            OutlinedTextField(
                value = targetDrafts[draftKey].orEmpty(),
                onValueChange = { value -> onTargetDraftChanged(draftKey, value) },
                label = { Text("允许此会话使用的应用包名") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = { onAllowTarget(scope, session.session, targetDrafts[draftKey].orEmpty()) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("允许此会话使用该应用") }
        }
    }
}

/** The part of the page of an account that revokes a session by its id. */
@Composable
private fun RevokeByIdBlock(
    typed: String,
    onTypedChanged: (String) -> Unit,
    onRevokeTyped: (String) -> Unit,
) {
    TrialSection(title = "按会话 ID 撤销") {
        OutlinedTextField(
            value = typed,
            onValueChange = onTypedChanged,
            label = { Text("控制台会话 ID") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedButton(
            onClick = { onRevokeTyped(typed) },
            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
        ) { Text("撤销该会话") }
    }
}

/**
 * The read only view of the sync of the permissions of the account of this scope.
 *
 * The view never claims that something is synced: a change that waits in the durable queue is
 * waiting and is not synced, and a change that left the queue has no record of a sign-off here,
 * so it is shown as what it is.
 */
@Composable
private fun SyncBlock(
    scope: PolicyAppScope,
    sync: PolicySyncPage?,
    onDecide: (PolicyAppScope, PermissionConflictView, PermissionConflictChoice) -> Unit,
) {
    if (sync == null) return
    TrialSection(title = "控制面账号同步（只读）") {
        val unknown = sync.unknown
        if (unknown != null) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                StateMark(WorkState.Unconfirmed, "未证实")
                Text(unknown, style = MaterialTheme.typography.bodyMedium)
            }
            return@TrialSection
        }
        val view = sync.view ?: return@TrialSection
        TrialNote(
            "控制面已收敛版本（本机已知）：${view.pullCursor}；" +
                "同步客户端已读取的本机日志修订：${view.policyCursor}。",
        )
        SyncList("尚未被同步读取的本机决定", view.unprocessed, view.unprocessedTotal)
        SyncList("本机持久队列（等待控制面签收，未同步）", view.outbox, view.outboxTotal)
        SyncList("本机操作与同步处理结果", view.settled, view.settledTotal)
        TrialNote("日志中不属于本页决定的条目：${view.historyTotal} 条（同步不会读取它们）。")
        ScopeViews(view)
        ConflictViews(scope, sync.conflicts, onDecide)
    }
}

/** One list of the view of the sync, with its real total. */
@Composable
private fun SyncList(title: String, lines: List<PolicySyncLine>, total: Int) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            "$title：共 $total 条" + (if (total > lines.size) "，显示前 ${lines.size} 条" else ""),
            style = MaterialTheme.typography.bodyMedium,
        )
        if (lines.isNotEmpty()) {
            Ledger {
                lines.forEachIndexed { index, line ->
                    LedgerRow(
                        title = syncLineTitle(line),
                        state = standingState(line.standing),
                        word = line.standing.label,
                        facts = listOf(line.detail),
                        rule = index > 0,
                    )
                }
            }
        }
    }
}

/**
 * One line of the view of the sync.
 *
 * A subtraction of one exact resource names the resource that is to go away, so it is never
 * shown as a reach the capability keeps.
 */
private fun syncLineTitle(line: PolicySyncLine): String {
    val resources = when {
        line.resources.isNotEmpty() -> line.resources.joinToString(", ")
        line.outboxChangeId != null -> "无保留资源"
        else -> PolicyManagementModel.subjectLabel(null)
    }
    return "会话 ${line.sessionId ?: "（非会话对象）"} · ${line.capability} · " +
        (if (line.removesResource) "拟删除资源：$resources" else resources) +
        " · ${line.effect} · 修订 ${line.revision}" +
        (line.expiry?.let { " · 有效期至 $it" } ?: "")
}

/** Where one line of the view of the sync stands, as a line and a word. */
private fun standingState(standing: PolicySyncStanding): WorkState = when (standing) {
    PolicySyncStanding.UNPROCESSED -> WorkState.Waiting
    PolicySyncStanding.OUTBOX -> WorkState.Waiting
    PolicySyncStanding.NOT_CARRIED -> WorkState.Stopped
    PolicySyncStanding.LEFT_THE_QUEUE -> WorkState.Unconfirmed
}

/** The permission objects of the control plane, as this device knows them. */
@Composable
private fun ScopeViews(view: PolicySyncView) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            "上次拉取的控制面权限：共 ${view.scopesTotal} 个" +
                (if (view.scopesTotal > view.scopes.size) "，显示前 ${view.scopes.size} 个" else ""),
            style = MaterialTheme.typography.bodyMedium,
        )
        view.scopes.forEach { scope ->
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    "${scope.scopeKey}（${scope.kind}）· 会话 ${scope.sessionId ?: "（非会话对象）"}" +
                        " · 修订 ${scope.revision}" +
                        (scope.conflictId?.let { " · 冲突 $it" } ?: ""),
                    style = MaterialTheme.typography.bodyMedium,
                )
                GrantLines(scope.grants)
            }
        }
    }
}

/**
 * The open conflicts of the control plane, as this device knows them, and the one place a decision is made.
 *
 * The screen shows the details of both sides, the stricter state that is in force while the conflict waits, and
 * three explicit choices: side A, side B, or keeping the stricter state. Nothing else decides: a passive sync, a
 * push of a permission, a command of the shell and a model never reach this, because none of them can open this
 * screen and none of them holds the sender of a decision.
 */
@Composable
private fun ConflictViews(
    scope: PolicyAppScope,
    conflicts: List<PermissionConflictView>,
    onDecide: (PolicyAppScope, PermissionConflictView, PermissionConflictChoice) -> Unit,
) {
    val shown = conflicts.take(PolicyManagementModel.LIST_LIMIT)
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            "上次拉取的未决冲突：共 ${conflicts.size} 个" +
                (if (conflicts.size > shown.size) "，显示前 ${shown.size} 个" else "") +
                "。裁决只在这里由本人作出；被动同步、普通权限推送、ADB 与模型都不能发起。",
            style = MaterialTheme.typography.bodyMedium,
        )
        shown.forEach { conflict ->
            val line = PolicySyncConflictLine(
                conflictId = conflict.conflictId,
                scopeKey = conflict.scopeKey,
                revision = conflict.revision,
                capability = conflict.capability,
                grants = conflict.effective.map { grant ->
                    PolicySyncGrantLine(grant.capability, grant.resourceScope, grant.app, grant.appGroup, grant.expiry,grant.resourceExpiries)
                },
                branches = PolicyManagementSync.branchLines(conflict),
            )
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "冲突 ${line.conflictId} · 对象 ${line.scopeKey}" +
                        " · 能力 ${line.capability ?: "控制面未给出"} · 修订 ${line.revision}",
                    style = MaterialTheme.typography.bodyMedium,
                )
                TrialNote("裁决前的较严临时状态：")
                GrantLines(line.grants)
                if (line.branches.isEmpty()) {
                    TrialAlarm(
                        "本机未持有该冲突的两侧详情（较早的本机记录）：此处不作任何裁决，" +
                            "请先刷新同步状态，由控制面给出两侧后再选择。",
                    )
                } else {
                    line.branches.forEachIndexed { index, branch ->
                        BranchBlock(branch, index)
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        PermissionConflictChoice.BRANCH_A to line.branches.getOrNull(0),
                        PermissionConflictChoice.BRANCH_B to line.branches.getOrNull(1),
                    ).forEachIndexed { index, entry ->
                        val choice = entry.first
                        val branch = entry.second
                        OutlinedButton(
                            onClick = { onDecide(scope, conflict, choice) },
                            // A side whose real state is not known may not be chosen; only the
                            // stricter state can be kept.
                            enabled = branch != null && branch.selectable,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) { Text("选择侧 ${PolicyManagementModel.branchName(index)}") }
                    }
                    TextButton(
                        onClick = { onDecide(scope, conflict, PermissionConflictChoice.KEEP_STRICTER) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) { Text("保留现行较严状态") }
                }
            }
        }
    }
}

/** One side of a conflict: what it is, and what this device knows about its real state. */
@Composable
private fun BranchBlock(branch: PolicySyncBranchLine, index: Int) {
    val state = branch.state
    val workState = when {
        state == null -> WorkState.Unconfirmed
        state.isEmpty() -> WorkState.Stopped
        else -> WorkState.Live
    }
    val word = when {
        state == null -> "未证实"
        state.isEmpty() -> "无生效能力"
        else -> "实际状态已知"
    }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        StateMark(workState, word)
        Text(
            PolicyManagementModel.branchText(branch, index),
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

/** The capabilities that are in force, exactly as the control plane wrote them. */
@Composable
private fun GrantLines(grants: List<PolicySyncGrantLine>) {
    if (grants.isEmpty()) {
        TrialNote("（无生效能力）")
        return
    }
    grants.forEach { grant ->
        TrialNote(PolicyManagementModel.grantLine(grant), Modifier.padding(start = 12.dp))
    }
}

// ---------------------------------------------------------------- the dialogs

/**
 * The one dialog that is open, if any.
 *
 * A confirmation of a change, a term of an allow and a resource of a capability are all
 * sensitive, so all of them are shown in the sheet of the trial: it protects the window and it
 * refuses a touch that is covered by another window.
 */
@Composable
private fun PolicyDialogHost(
    dialog: PolicyDialog?,
    expiryDraft: String,
    expandDraft: String,
    onExpiryDraft: (String) -> Unit,
    onExpandDraft: (String) -> Unit,
    onDismiss: () -> Unit,
    onSetExpiry: (PolicyAppScope, PolicyLocalGrant, String) -> Unit,
    onSetPermanent: (PolicyAppScope, PolicyLocalGrant) -> Unit,
    onExpandResource: (PolicyAppScope, PolicyLocalGrant, String) -> Unit,
) {
    when (dialog) {
        null -> Unit
        is PolicyDialog.Confirm -> TrialSheet(
            title = dialog.title,
            dismiss = onDismiss,
            actionLabel = "确认",
            action = dialog.onConfirmed,
        ) {
            Text(dialog.message, style = MaterialTheme.typography.bodyMedium)
        }
        is PolicyDialog.Expiry -> TrialSheet(
            title = "修改有效期",
            dismiss = onDismiss,
            actionLabel = "设定到期时间",
            action = { onSetExpiry(dialog.scope, dialog.grant, expiryDraft) },
        ) {
            Text(
                "当前：${PolicyManagementModel.expiryState(dialog.grant)}\n" +
                    "填写到期时间（设备本地时间），或选择“设为永久”。",
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedTextField(
                value = expiryDraft,
                onValueChange = onExpiryDraft,
                label = { Text("到期时间 yyyy-MM-dd HH:mm（设备本地时间）") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            TextButton(
                onClick = { onSetPermanent(dialog.scope, dialog.grant) },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text("设为永久") }
        }
        is PolicyDialog.Expand -> TrialSheet(
            title = "向此能力增加一个资源",
            dismiss = onDismiss,
            actionLabel = "继续",
            action = { onExpandResource(dialog.scope, dialog.grant, expandDraft) },
        ) {
            Text(
                "会话：${dialog.grant.session.storageKey}\n能力：${dialog.grant.capability.wire}",
                style = MaterialTheme.typography.bodyMedium,
            )
            OutlinedTextField(
                value = expandDraft,
                onValueChange = onExpandDraft,
                label = {
                    Text(
                        if (dialog.grant.capability == PolicyCapability.PHONE_USE) {
                            "应用包名"
                        } else {
                            "工具的限定名"
                        },
                    )
                },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

