package superagent.android.policy

import superagent.android.permission.PermissionSyncStore
import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import superagent.android.BuildConfig

/**
 * The private screen of the policy of this device.
 *
 * The screen shows the exact effective policy of every session this device knows and it lets
 * the user revoke one session. A revoke stops the next call of that session right away, even
 * when the control plane allows the session, and it never touches another session.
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
 */
class PolicyManagementActivity : Activity() {

    /** The column of the screen. */
    private lateinit var column: LinearLayout

    /** The part of the screen that is rebuilt on every refresh. */
    private lateinit var content: LinearLayout

    /** The line that tells what happened. */
    private lateinit var statusLabel: TextView

    /** The field that names a session of the control plane. */
    private lateinit var sessionInput: EditText

    /** The line that tells what happened, kept over a rebuild of the page. */
    private var statusText: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!BuildConfig.DEBUG) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    // ------------------------------------------------------------------- ui

    private fun buildUi() {
        val padding = dp(20)
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            addView(column)
        }
        setContentView(scroll)

        column.addView(TextView(this).apply {
            text = "权限管理"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(0, 0, 0, dp(8))
        })
        column.addView(TextView(this).apply {
            text = "此页面只在本机内可用。模型、插件、MCP 服务与外部命令都无法读取或修改这里的内容。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, 0, 0, dp(12))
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
    private fun refresh() {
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
        }

        val pending = store.pendingChanges()
        page.addView(TextView(this).apply {
            text = "待同步的本机变更：${pending.size} 条（本机的同步客户端会把它们交给控制端）。"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(8), 0, 0)
        })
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
        val name = PolicySessionDirectory.sessions().firstOrNull { it.session == session }?.label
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
                    "（${entry.decision.reason}，修订 ${entry.decision.revision ?: 0}）"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            })
        }
        val revoke = Button(this).apply { text = "撤销此会话的权限" }
        revoke.setOnClickListener { onRevoke(scope, session) }
        page.addView(revoke)
        if (session.namespace == PolicySessionNamespace.CANONICAL) {
            page.addView(allowTargetSection(scope, session))
        }
        return page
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
        val field = EditText(this).apply {
            hint = "允许此会话使用的应用包名"
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(0, dp(6), 0, dp(6))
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
        sessionInput = EditText(this).apply {
            hint = "控制台会话 ID"
            setSingleLine(true)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_TEXT
            setPadding(0, dp(6), 0, dp(6))
        }
        page.addView(sessionInput)
        val revoke = Button(this).apply { text = "撤销该会话" }
        revoke.setOnClickListener { onRevokeTyped(scope) }
        page.addView(revoke)
        return page
    }

    // --------------------------------------------------------------- actions

    /** Revokes one session of one scope. */
    private fun onRevoke(scope: PolicyAppScope, session: PolicySessionKey) {
        val store = PolicyStore.open(this, scope)
        val result = store.policyOperator().revokeByUser(
            session = session,
            capability = PolicyCapability.SESSION,
            note = "用户在设备上撤销",
            syncBaseRevision = syncBaseRevision(scope),
        )
        statusText = when (result) {
            is PolicyWriteResult.Recorded -> "已撤销该会话的权限（修订 ${result.change.revision}）。"
            is PolicyWriteResult.Refused -> "撤销被拒绝：${result.reason}"
        }
        refresh()
    }

    /** Revokes the session whose id the user typed. */
    private fun onRevokeTyped(scope: PolicyAppScope) {
        val typed = sessionInput.text?.toString()?.trim().orEmpty()
        if (typed.isEmpty()) {
            statusText = "请先填写会话 ID。"
            refresh()
            return
        }
        val session = PolicySessionKey.canonicalOrNull(typed)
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
     * allowlist.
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
        val store = PolicyStore.open(this, scope)
        val result = try {
            store.policyOperator().allowByUser(
                session = session,
                capability = PolicyCapability.PHONE_USE,
                subject = identity.token,
                note = "用户在设备上允许",
                syncBaseRevision = syncBaseRevision(scope),
            )
        } catch (failure: IllegalArgumentException) {
            // The identity of the target does not fit into a change, so nothing was written.
            PolicyWriteResult.Refused("subject-too-long")
        }
        statusText = when (result) {
            is PolicyWriteResult.Recorded -> "已允许该会话使用此应用（修订 ${result.change.revision}）。"
            is PolicyWriteResult.Refused -> "允许被拒绝：${result.reason}"
        }
        refresh()
    }

    private fun syncBaseRevision(scope: PolicyAppScope): Long? {
        if (scope.kind != PolicyScopeKind.ACCOUNT) return null
        return runCatching {
            PermissionSyncStore.open(this, scope.endpointOrigin, scope.nodeId).pullCursor()
        }.getOrNull()
    }

    // ---------------------------------------------------------------- helpers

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
        for (descriptor in PolicySessionDirectory.sessions()) {
            if (descriptor.session.namespace == namespace) sessions += descriptor.session
        }
        return sessions.toList()
    }

    /** The name of a namespace, for the screen. */
    private fun namespaceName(namespace: PolicySessionNamespace): String = when (namespace) {
        PolicySessionNamespace.CANONICAL -> "控制台会话"
        PolicySessionNamespace.LOCAL -> "本机会话"
    }

    /** The size of a value in the density of the screen. */
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()
}
