package superagent.android.policy

import android.app.Activity
import android.app.AlertDialog
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import superagent.android.BuildConfig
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
class PolicyManagementActivity : Activity() {

    /** The column of the screen. */
    private lateinit var column: LinearLayout

    /** The part of the screen that is rebuilt on every refresh. */
    private lateinit var content: LinearLayout

    /** The scroll of the whole screen. */
    private lateinit var scroll: ScrollView

    /** The line that tells what happened. */
    private lateinit var statusLabel: TextView

    /** The line that tells what happened, kept over a rebuild of the page. */
    private var statusText: String = ""

    /** The session id the user typed, kept over a rebuild of the page. */
    private val typedSessionIds = LinkedHashMap<String, String>()

    /** The package names the user typed for the sessions, kept over a rebuild of the page. */
    private val targetDrafts = LinkedHashMap<Pair<String, PolicySessionKey>, String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        // The page is read again when the screen comes back to the front and after a change the
        // user made. Nothing refreshes the page on its own, so nothing takes the field the user
        // is typing in away from them.
        refresh(keepPosition = true)
    }

    // ------------------------------------------------------------------- ui

    private fun buildUi() {
        val padding = dp(20)
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(column)
        }
        setContentView(scroll)

        column.addView(TextView(this).apply {
            text = "权限管理"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(0, 0, 0, dp(8))
        })
        column.addView(Button(this).apply {
            text = "刷新权限和同步状态"
            setOnClickListener { refresh(keepPosition = true) }
        })

        statusLabel = TextView(this).apply {
            text = ""
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(0, 0, 0, dp(8))
        }
        column.addView(statusLabel)

        content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(8))
        }
        column.addView(content)
    }

    /** Builds the page of every scope of this device again. */
    private fun refresh(keepPosition: Boolean = false) {
        val position = scroll.scrollY
        content.removeAllViews()
        val scopes = PolicyManagement.scopes(this)
        for (scope in scopes) {
            content.addView(scopeSection(scope))
        }
        statusLabel.text = if (statusText.isNotEmpty()) {
            statusText
        } else if (scopes.size == 1) {
            "此设备尚未接入账号，只有本机会话的权限。"
        } else {
            ""
        }
        if (keepPosition) {
            scroll.post { scroll.scrollTo(0, position) }
        } else {
            scroll.post { scroll.scrollTo(0, 0) }
        }
    }

    /** The page of one scope of this device. */
    private fun scopeSection(scope: PolicyAppScope): LinearLayout {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        page.addView(TextView(this).apply {
            text = "范围：${scope.label}"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(0, 0, 0, dp(4))
        })

        val store = PolicyStore.open(this, scope)
        val sessions = sessionsOf(scope, store)
        if (sessions.isEmpty()) {
            page.addView(TextView(this).apply {
                text = "此范围内还没有会话。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                setPadding(0, 0, 0, dp(8))
            })
        }
        for (session in sessions) {
            page.addView(sessionSection(scope, store, session))
        }

        if (scope.kind == PolicyScopeKind.ACCOUNT) {
            page.addView(revokeByIdSection(scope))
            page.addView(syncSection(scope, store))
        }

        return page
    }

    /** The page of one session of one scope. */
    private fun sessionSection(
        scope: PolicyAppScope,
        store: PolicyStore,
        session: PolicySessionKey,
    ): LinearLayout {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val name = PolicySessionDirectory.sessions(scope).firstOrNull { it.session == session }?.label
            ?.takeUnless { it == session.sessionId }
        page.addView(TextView(this).apply {
            text = "会话 ${session.sessionId}（${namespaceName(session.namespace)}）" +
                (if (name.isNullOrEmpty()) "" else " · $name")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        })
        val snapshot = store.effectivePolicy(session)
        for (entry in snapshot.entries) {
            page.addView(TextView(this).apply {
                text = "  ${entry.capability.wire}" +
                    (entry.subject?.let { " · $it" } ?: "") +
                    " → ${if (entry.decision.allowed) "允许" else "拒绝"}" +
                    "（${entry.decision.reason}，修订 ${entry.decision.revision ?: 0}，" +
                    "来源：${PolicyManagementModel.sourceLabel(entry)}）" +
                    (entry.change?.expiresAt?.let { " · 有效期至 $it" } ?: "")
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            })
        }

        // Only an allow of the user of this device may be taken back here. A permission that
        // came down from the control plane is shown above as it is and is never offered as
        // something this device may grant or widen.
        val grants = PolicyManagementModel.localGrants(snapshot)
        if (grants.isEmpty()) {
            page.addView(TextView(this).apply {
                text = "此会话没有可收回的本机允许条目。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, dp(4), 0, 0)
            })
        }
        for (grant in grants) {
            page.addView(grantSection(scope, grant))
        }

        val revoke = Button(this).apply { text = "撤销此会话的权限" }
        revoke.setOnClickListener { onRevoke(scope, session) }
        page.addView(revoke)
        if (session.namespace == PolicySessionNamespace.CANONICAL) {
            page.addView(allowTargetSection(scope, session))
        }
        return page
    }

    /** The row of one allow of this device that the user may take back. */
    private fun grantSection(scope: PolicyAppScope, grant: PolicyLocalGrant): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        row.addView(TextView(this).apply {
            text = "本机允许：${grant.capability.wire} · " +
                PolicyManagementModel.subjectLabel(grant.subject) +
                "（修订 ${grant.revision}）\n" +
                "  " + PolicyManagementModel.expiryState(grant)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        })
        val revoke = Button(this).apply { text = "收回此条" }
        revoke.setOnClickListener { onRevokeGrant(scope, grant) }
        row.addView(revoke)
        // The term of an allow is edited here and nowhere else: the screen takes no value from
        // an intent, a model, a plugin or a command, so nothing but the hand of the user can
        // set, shorten, extend or take away a term.
        val expiry = Button(this).apply { text = "修改有效期" }
        expiry.setOnClickListener { onEditExpiry(scope, grant) }
        row.addView(expiry)
        val expand = Button(this).apply { text = "向此能力增加一个资源" }
        expand.setOnClickListener { onExpandScope(scope, grant) }
        row.addView(expand)
        return row
    }

    /**
     * The part of a session of the control plane that allows one target of the phone use.
     *
     * The allow is written for the identity the platform resolved, so the entry of the
     * allowlist names the app that was really looked at and not the name that was typed.
     */
    private fun allowTargetSection(scope: PolicyAppScope, session: PolicySessionKey): LinearLayout {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val draftKey = scope.digest to session
        val field = EditText(this).apply {
            hint = "允许此会话使用的应用包名"
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(0, dp(6), 0, dp(6))
            setText(targetDrafts[draftKey].orEmpty())
            addTextChangedListener(draftWatcher { targetDrafts[draftKey] = it })
        }
        page.addView(field)
        val allow = Button(this).apply { text = "允许此会话使用该应用" }
        allow.setOnClickListener { onAllowTarget(scope, session, field.text?.toString().orEmpty()) }
        page.addView(allow)
        return page
    }

    /** The part of the page of an account that revokes a session by its id. */
    private fun revokeByIdSection(scope: PolicyAppScope): LinearLayout {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        page.addView(TextView(this).apply {
            text = "按会话 ID 撤销："
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        })
        val draftKey = scope.digest
        val field = EditText(this).apply {
            hint = "控制台会话 ID"
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(0, dp(6), 0, dp(6))
            setText(typedSessionIds[draftKey].orEmpty())
            addTextChangedListener(draftWatcher { typedSessionIds[draftKey] = it })
        }
        page.addView(field)
        val revoke = Button(this).apply { text = "撤销该会话" }
        revoke.setOnClickListener { onRevokeTyped(scope, field.text?.toString().orEmpty()) }
        page.addView(revoke)
        return page
    }

    /**
     * The read only view of the sync of the permissions of the account of this scope.
     *
     * The view is read from the durable state of the permission sync of the paired endpoint and
     * node of this scope, and from the change log of this scope. It never reads a counter of
     * the process, so a sync of another account never shows up here, and it never writes.
     */
    private fun syncSection(scope: PolicyAppScope, store: PolicyStore): LinearLayout {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(4))
        }
        page.addView(TextView(this).apply {
            text = "控制面账号同步（只读）："
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        })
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
            page.addView(TextView(this).apply {
                text = "未知：本机的同步状态或策略日志无法读取，此处不作任何判断。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            })
            return page
        }
        val view = PolicyManagementSync.view(changes, snapshot)
        if (!view.readable) {
            page.addView(TextView(this).apply {
                text = "未知：本机的同步状态无法完整读取，此处不作任何判断。"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            })
            return page
        }
        page.addView(TextView(this).apply {
            text = "控制面已收敛版本（本机已知）：${view.pullCursor}；" +
                "同步客户端已读取的本机日志修订：${view.policyCursor}。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        })
        page.addView(syncLines("尚未被同步读取的本机决定", view.unprocessed, view.unprocessedTotal))
        page.addView(syncLines("本机持久队列（等待控制面签收，未同步）", view.outbox, view.outboxTotal))
        page.addView(syncLines("本机操作与同步处理结果", view.settled, view.settledTotal))
        page.addView(TextView(this).apply {
            text = "日志中不属于本页决定的条目：${view.historyTotal} 条（同步不会读取它们）。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        })
        page.addView(scopeViewsSection(view))
        page.addView(conflictViewsSection(scope, snapshot.conflicts))
        return page
    }

    /** One list of the view of the sync, with its real total. */
    private fun syncLines(title: String, lines: List<PolicySyncLine>, total: Int): LinearLayout {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        page.addView(TextView(this).apply {
            text = "$title：共 $total 条" + (if (total > lines.size) "，显示前 ${lines.size} 条" else "")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        })
        for (line in lines) {
            val resources = when {
                line.resources.isNotEmpty() -> line.resources.joinToString(", ")
                line.outboxChangeId != null -> "无保留资源"
                else -> PolicyManagementModel.subjectLabel(null)
            }
            page.addView(TextView(this).apply {
                // A subtraction of one exact resource names the resource that is to go away, so
                // it is never shown as a reach the capability keeps.
                text = "  会话 ${line.sessionId ?: "（非会话对象）"} · ${line.capability} · " +
                    (if (line.removesResource) "拟删除资源：$resources" else resources) +
                    " · ${line.effect} · 修订 ${line.revision}" +
                    (line.expiry?.let { " · 有效期至 $it" } ?: "") + "\n" +
                    "    ${line.standing.label}（${line.detail}）"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            })
        }
        return page
    }

    /** The permission objects of the control plane, as this device knows them. */
    private fun scopeViewsSection(view: PolicySyncView): LinearLayout {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        page.addView(TextView(this).apply {
            text = "上次拉取的控制面权限：共 ${view.scopesTotal} 个" +
                (if (view.scopesTotal > view.scopes.size) "，显示前 ${view.scopes.size} 个" else "")
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        })
        for (scope in view.scopes) {
            page.addView(TextView(this).apply {
                text = "  ${scope.scopeKey}（${scope.kind}）· 会话 ${scope.sessionId ?: "（非会话对象）"}" +
                    " · 修订 ${scope.revision}" +
                    (scope.conflictId?.let { " · 冲突 $it" } ?: "") + "\n" +
                    grantLines(scope.grants)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            })
        }
        return page
    }

    /**
     * The open conflicts of the control plane, as this device knows them, and the one place a decision is made.
     *
     * The screen shows the details of both sides, the stricter state that is in force while the conflict waits, and
     * three explicit choices: side A, side B, or keeping the stricter state. Nothing else decides: a passive sync, a
     * push of a permission, a command of the shell and a model never reach this, because none of them can open this
     * screen and none of them holds the sender of a decision.
     */
    private fun conflictViewsSection(scope: PolicyAppScope, conflicts: List<PermissionConflictView>): LinearLayout {
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val shown = conflicts.take(PolicyManagementModel.LIST_LIMIT)
        page.addView(TextView(this).apply {
            text = "上次拉取的未决冲突：共 ${conflicts.size} 个" +
                (if (conflicts.size > shown.size) "，显示前 ${shown.size} 个" else "") +
                "。裁决只在这里由本人作出；被动同步、普通权限推送、ADB 与模型都不能发起。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        })
        for (conflict in shown) {
            val line = PolicySyncConflictLine(
                conflictId = conflict.conflictId,
                scopeKey = conflict.scopeKey,
                revision = conflict.revision,
                capability = conflict.capability,
                grants = conflict.effective.map { grant ->
                    PolicySyncGrantLine(grant.capability, grant.resourceScope, grant.app, grant.appGroup, grant.expiry)
                },
                branches = PolicyManagementSync.branchLines(conflict),
            )
            page.addView(TextView(this).apply {
                text = "  冲突 ${line.conflictId} · 对象 ${line.scopeKey}" +
                    " · 能力 ${line.capability ?: "控制面未给出"} · 修订 ${line.revision}\n" +
                    "    裁决前的较严临时状态：\n" + grantLines(line.grants)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            })
            if (line.branches.isEmpty()) {
                page.addView(TextView(this).apply {
                    text = "    本机未持有该冲突的两侧详情（较早的本机记录）：此处不作任何裁决，" +
                        "请先刷新同步状态，由控制面给出两侧后再选择。"
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                })
                continue
            }
            line.branches.forEachIndexed { index, branch ->
                page.addView(TextView(this).apply {
                    text = PolicyManagementModel.branchText(branch, index)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                })
            }
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            listOf(
                PermissionConflictChoice.BRANCH_A to line.branches.getOrNull(0),
                PermissionConflictChoice.BRANCH_B to line.branches.getOrNull(1),
            ).forEachIndexed { index, entry ->
                val choice = entry.first
                val branch = entry.second
                val button = Button(this).apply {
                    text = "选择侧 ${PolicyManagementModel.branchName(index)}"
                    // A side whose real state is not known may not be chosen; only the stricter state can be kept.
                    isEnabled = branch != null && branch.selectable
                    setOnClickListener { onDecide(scope, conflict, choice) }
                }
                row.addView(button)
            }
            row.addView(Button(this).apply {
                text = "保留现行较严状态"
                setOnClickListener { onDecide(scope, conflict, PermissionConflictChoice.KEEP_STRICTER) }
            })
            page.addView(row)
        }
        return page
    }

    /** The capabilities that are in force, exactly as the control plane wrote them. */
    private fun grantLines(grants: List<PolicySyncGrantLine>): String {
        if (grants.isEmpty()) return "    （无生效能力）"
        return grants.joinToString(separator = "\n") { grant ->
            val parts = ArrayList<String>()
            parts += grant.capability
            if (grant.app != null) parts += "app=${grant.app}"
            if (grant.appGroup != null) parts += "appGroup=${grant.appGroup}"
            parts += "资源=" + (if (grant.resources.isEmpty()) "（空）" else grant.resources.joinToString(separator = ","))
            if (grant.expiry != null) parts += "到期=${grant.expiry}"
            "    " + parts.joinToString(separator = " · ")
        }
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
            statusText = describe(outcome, if (pending) "已在本机收回，待同步" else "已在本机收回")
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
        val field = EditText(this).apply {
            hint = "到期时间 yyyy-MM-dd HH:mm（设备本地时间）"
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this)
            .setTitle("修改有效期")
            .setMessage(
                "当前：${PolicyManagementModel.expiryState(grant)}\n" +
                    "填写到期时间（设备本地时间），或选择“设为永久”。",
            )
            .setView(field)
            .setNegativeButton("取消") { dialog, _ -> dialog.dismiss() }
            .setNeutralButton("设为永久") { dialog, _ ->
                dialog.dismiss()
                confirmExpiry(scope, grant, null)
            }
            .setPositiveButton("设定到期时间") { dialog, _ ->
                dialog.dismiss()
                val instant = PolicyExpiry.fromLocalDateTime(field.text?.toString().orEmpty())
                if (instant == null) {
                    statusText = "时间格式无效，未做任何更改。"
                    refresh()
                    return@setPositiveButton
                }
                confirmExpiry(scope, grant, instant)
            }
            .show()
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
            statusText = describe(
                outcome,
                if (expiresAt == null) "已取消有效期，该允许恢复为永久" else "已设置有效期至 $expiresAt",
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
        val phoneUse = grant.capability == PolicyCapability.PHONE_USE
        val field = EditText(this).apply {
            hint = if (phoneUse) "应用包名" else "工具的限定名"
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            inputType = InputType.TYPE_CLASS_TEXT
        }
        AlertDialog.Builder(this)
            .setTitle("向此能力增加一个资源")
            .setMessage("会话：${grant.session.storageKey}\n能力：${grant.capability.wire}")
            .setView(field)
            .setNegativeButton("取消") { dialog, _ -> dialog.dismiss() }
            .setPositiveButton("继续") { dialog, _ ->
                dialog.dismiss()
                val typed = field.text?.toString().orEmpty().trim()
                if (typed.isEmpty()) {
                    statusText = "请先填写资源名称。"
                    refresh()
                    return@setPositiveButton
                }
                val identity = if (phoneUse) AndroidPhoneUseTargetResolver(this).resolve(typed)?.token else typed
                if (identity == null) {
                    statusText = "无法解析该资源，未做任何更改。"
                    refresh()
                    return@setPositiveButton
                }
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
                                AndroidPhoneUseTargetResolver(this).resolve(typed)?.token
                            } else {
                                field.text?.toString().orEmpty().trim()
                            }
                        },
                        syncBaseRevision = { syncBaseRevision(it) },
                    )
                    statusText = describe(outcome, "已在该能力的范围内增加此资源")
                    refresh()
                }
            }
            .show()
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
            statusText = describe(outcome, "已撤销该会话的权限")
            refresh()
        }
    }

    /** Revokes the session whose id the user typed. */
    private fun onRevokeTyped(scope: PolicyAppScope, typed: String) {
        val trimmed = typed.trim()
        if (trimmed.isEmpty()) {
            statusText = "请先填写会话 ID。"
            refresh()
            return
        }
        val session = PolicySessionKey.canonicalOrNull(trimmed)
        if (session == null) {
            statusText = "会话 ID 无效。"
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
            statusText = "请先填写应用包名。"
            refresh()
            return
        }
        val identity = AndroidPhoneUseTargetResolver(this).resolve(trimmed)
        if (identity == null) {
            statusText = "无法解析该应用，未做任何更改。"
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
            statusText = describe(outcome, "已允许该会话使用此应用")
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
                PolicySyncGrantLine(grant.capability, grant.resourceScope, grant.app, grant.appGroup, grant.expiry)
            },
            branches = PolicyManagementSync.branchLines(conflict),
        )
        confirm(
            title = "确认权限冲突裁决",
            message = PolicyManagementModel.conflictDecisionText(line, choice),
        ) {
            if (!PolicyManagementMutations.scopeHolds(scope, currentScope(scope))) {
                statusText = "配对已变更，未发送任何裁决。"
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
                statusText = "该冲突的视图已过期或已不处于未决状态，未发送任何裁决；请刷新后重新选择。"
                refresh()
                return@confirm
            }
            sendDecision(fresh, choice)
        }
    }

    /** Builds, signs and sends one decision, on a thread of its own, and shows what really happened. */
    private fun sendDecision(conflict: PermissionConflictView, choice: PermissionConflictChoice) {
        statusText = "正在发送裁决……"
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
                statusText = describeDecision(answer)
                refresh()
            }
        }.start()
    }

    /** The text of the outcome of one decision. An unconfirmed state is shown as a fact and never as a success. */
    private fun describeDecision(answer: PermissionConflictDecisionAnswer): String = when (answer) {
        is PermissionConflictDecisionAnswer.Accepted ->
            "控制面已写入裁决（修订 ${answer.revision}，" + (if (answer.replayed) "重放同一裁决" else "首次生效") + "）。"
        is PermissionConflictDecisionAnswer.Refused ->
            "控制面拒绝该裁决，未写入任何内容：${answer.code}。请刷新后重新选择。"
        PermissionConflictDecisionAnswer.Unreachable ->
            "未确认：裁决未到达控制面或应答丢失，控制面是否已写入未知；可再次确认同一裁决。"
        is PermissionConflictDecisionAnswer.NotSent ->
            "未发送任何裁决：${answer.code}。"
    }

    /**
     * Asks the user to confirm, and does nothing at all when the user does not.
     *
     * A cancel closes the dialog and calls nothing, so a cancel is never a write.
     */
    private fun confirm(title: String, message: String, onConfirmed: () -> Unit) {
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("取消") { dialog, _ -> dialog.dismiss() }
            .setPositiveButton("确认") { dialog, _ ->
                dialog.dismiss()
                onConfirmed()
            }
            .show()
    }

    /** The text of the outcome of a confirmed mutation. */
    private fun describe(outcome: PolicyMutationOutcome, done: String): String = when (outcome) {
        is PolicyMutationOutcome.Recorded -> "$done（修订 ${outcome.change.revision}）。"
        is PolicyMutationOutcome.Refused -> "未做任何更改：${outcome.code}"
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

    /** A watcher that keeps what the user typed over a rebuild of the page. */
    private fun draftWatcher(onChanged: (String) -> Unit): TextWatcher = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            onChanged(s?.toString().orEmpty())
        }
    }

    /** The name of a namespace, for the screen. */
    private fun namespaceName(namespace: PolicySessionNamespace): String = when (namespace) {
        PolicySessionNamespace.CANONICAL -> "控制台会话"
        PolicySessionNamespace.LOCAL -> "本机会话"
    }

    /** The size of a value in the density of the screen. */
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
