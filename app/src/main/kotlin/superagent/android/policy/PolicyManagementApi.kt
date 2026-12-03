package superagent.android.policy

import android.content.Context
import android.content.Intent
import superagent.android.node.NodeCredentialStore

/**
 * The integration point of the policy of this device.
 *
 * The API is the door of the policy for the code of the app. It opens the private screen of
 * the policy, it reads the exact effective policy of a session and it reads the pending local
 * changes of a scope.
 *
 * The API is not a door for anything else. It is not reachable from a model, it is not
 * reachable from a plugin or from an MCP server, and it is not reachable from a generic intent
 * of the system: the screen of the policy is not exported and it takes no parameter from the
 * intent that opens it. A caller of this API runs inside the app, so the code of the app is
 * the only thing that can reach the policy of this device.
 */
internal object PolicyManagement {

    /** The store of the local scope of this device. */
    fun localStore(context: Context): PolicyStore = PolicyStore.open(context, PolicyAppScope.local())

    /**
     * The scope of the account of this device.
     *
     * The result is null when the device is not enrolled with an account or when the
     * enrollment of this device cannot be read. The scope names the deployment and the node,
     * so it is never the scope of another account.
     */
    fun accountScope(context: Context): PolicyAppScope? {
        val meta = try {
            NodeCredentialStore(context.applicationContext).readMeta()
        } catch (failure: Exception) {
            null
        } ?: return null
        if (meta.nodeId.isBlank() || meta.endpoint.isBlank()) return null
        return PolicyAppScope.account(PolicyAppScope.originOf(meta.endpoint), meta.nodeId)
    }

    /** The store of the account of this device, or null when the device is not enrolled. */
    fun accountStore(context: Context): PolicyStore? {
        val scope = accountScope(context) ?: return null
        return PolicyStore.open(context, scope)
    }

    /** The scopes of this device: the local one and the one of the account, when there is one. */
    fun scopes(context: Context): List<PolicyAppScope> {
        val scopes = ArrayList<PolicyAppScope>(2)
        scopes += PolicyAppScope.local()
        accountScope(context)?.let { scopes += it }
        return scopes
    }

    /**
     * The exact effective policy of one session of one scope.
     *
     * The result is null when the scope is not a scope of this device, so a policy of another
     * account is never read for this one.
     */
    fun effectivePolicy(
        context: Context,
        scope: PolicyAppScope,
        session: PolicySessionKey,
    ): PolicySnapshot? = storeOf(context, scope)?.effectivePolicy(session)

    /** The pending local changes of one scope. */
    fun pendingChanges(context: Context, scope: PolicyAppScope): List<PolicyChange> =
        storeOf(context, scope)?.pendingChanges().orEmpty()

    /**
     * Opens the private screen of the policy.
     *
     * The screen is not exported and it takes no parameter from the intent, so the only way
     * into the policy of this device is the code of the app.
     */
    fun openScreen(context: Context) {
        context.startActivity(Intent(context, PolicyManagementActivity::class.java))
    }

    /** The store of one scope of this device, or null when the scope is a foreign one. */
    private fun storeOf(context: Context, scope: PolicyAppScope): PolicyStore? {
        if (scope.kind == PolicyScopeKind.LOCAL) return PolicyStore.open(context, scope)
        val current = accountScope(context) ?: return null
        if (current.digest != scope.digest) return null
        return PolicyStore.open(context, scope)
    }
}

/**
 * The sessions that the trusted code of this device knows about.
 *
 * The directory holds the identity of a session and a label for the screen. It holds no
 * decision and it is never written to the disk, so the directory can never become a second
 * source of authority: the truth of the policy is always the store.
 *
 * Only the trusted code of the user fills the directory. A runtime of a session does not
 * register itself here, so a session can never put itself in front of the user.
 */
internal object PolicySessionDirectory {

    private val lock = Any()
    private val sessions = LinkedHashMap<PolicySessionKey, String>()

    /** Adds one session to the directory, or replaces its label. */
    fun register(session: PolicySessionKey, label: String) {
        synchronized(lock) {
            sessions[session] = label.take(PolicySessionKey.MAX_SESSION_ID_LENGTH)
        }
    }

    /** Removes one session from the directory. */
    fun unregister(session: PolicySessionKey) {
        synchronized(lock) {
            sessions.remove(session)
        }
    }

    /** The sessions of the directory, in the order they were added. */
    fun sessions(): List<PolicySessionDescriptor> = synchronized(lock) {
        sessions.map { (session, label) -> PolicySessionDescriptor(session, label) }
    }

    /** The sessions of the directory of one namespace. */
    fun sessions(namespace: PolicySessionNamespace): List<PolicySessionDescriptor> =
        sessions().filter { it.session.namespace == namespace }
}

/** One session of the directory of the sessions. */
internal data class PolicySessionDescriptor(
    /** The session. */
    val session: PolicySessionKey,
    /** A label for the screen. */
    val label: String,
)
