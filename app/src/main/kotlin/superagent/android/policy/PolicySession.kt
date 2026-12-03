package superagent.android.policy

import superagent.android.node.NodeDigest

/**
 * The namespace of a session in the policy store.
 *
 * The namespace is part of the identity of a session in the store, so a local task and a
 * session of the control plane never share a policy, even when they carry the same id. The
 * namespaces are separate on purpose: a local task is a task of this device and a canonical
 * session is work of an account, and neither of them may borrow the authority of the other.
 */
internal enum class PolicySessionNamespace(val wire: String) {
    /** A session of the control plane. Its id is the canonical session id. */
    CANONICAL("canonical"),

    /** A local task of this device. Its id is the local session id. */
    LOCAL("local"),
    ;

    companion object {
        /** The namespace of a wire value, or null when the value is not a namespace. */
        fun of(wire: String): PolicySessionNamespace? = values().firstOrNull { it.wire == wire }
    }
}

/**
 * The identity of a session in the policy store.
 *
 * The identity is the namespace and the id of the session. The id alone is never enough: a
 * local task and a canonical session may carry the same id, and the policy of one of them must
 * never be read for the other one.
 */
internal data class PolicySessionKey(
    val namespace: PolicySessionNamespace,
    val sessionId: String,
) {
    init {
        require(sessionId.isNotBlank()) { "A session of the policy needs an id" }
        require(sessionId.length <= MAX_SESSION_ID_LENGTH) { "The id of a session of the policy is too long" }
        require(sessionId.none { it.isISOControl() }) { "The id of a session of the policy carries a control character" }
    }

    /** The key under which the session is stored. The namespace is part of it. */
    val storageKey: String get() = namespace.wire + ":" + sessionId

    companion object {
        /** The largest accepted length of the id of a session. */
        const val MAX_SESSION_ID_LENGTH = 512

        /** The key of a session of the control plane. */
        fun canonical(sessionId: String): PolicySessionKey =
            PolicySessionKey(PolicySessionNamespace.CANONICAL, sessionId)

        /** The key of a local task of this device. */
        fun local(sessionId: String): PolicySessionKey =
            PolicySessionKey(PolicySessionNamespace.LOCAL, sessionId)

        /** The key of a local task of this device, or null when the id is not a usable one. */
        fun localOrNull(sessionId: String): PolicySessionKey? = try {
            local(sessionId)
        } catch (failure: IllegalArgumentException) {
            null
        }

        /** The key of a session of the control plane, or null when the id is not a usable one. */
        fun canonicalOrNull(sessionId: String): PolicySessionKey? = try {
            canonical(sessionId)
        } catch (failure: IllegalArgumentException) {
            null
        }
    }
}

/**
 * The thing a decision is about.
 *
 * The blanket of a session applies to every other capability of that session, so a revoke of
 * the blanket stops everything the session may do, whatever the control plane allows.
 */
internal enum class PolicyCapability(val wire: String) {
    /** The blanket of a session. A change of it reaches every other capability. */
    SESSION("session"),

    /** The backend tool of a local task. */
    LOCAL_TOOL("local-tool"),

    /** The backend tool of a session of the control plane. */
    TOOL("tool"),

    /** The phone use actions of a session. */
    PHONE_USE("phone-use"),
    ;

    companion object {
        /** The capability of a wire value, or null when the value is not a capability. */
        fun of(wire: String): PolicyCapability? = values().firstOrNull { it.wire == wire }
    }
}

/**
 * The authority a change was made under.
 *
 * The authority of this device is the authority of the user of this device. The authority of
 * the control plane is the authority of an account. A change of the local authority never
 * carries the authority of the control plane, unless the scope of this device says so.
 */
internal enum class PolicyAuthority(val wire: String) {
    /** The authority of this device, given by the user. */
    LOCAL("local"),

    /** The authority of the control plane over a canonical session. */
    CANONICAL("canonical"),
    ;

    companion object {
        /** The authority of a wire value, or null when the value is not an authority. */
        fun of(wire: String): PolicyAuthority? = values().firstOrNull { it.wire == wire }
    }
}

/** The effect of a change of the policy. */
internal enum class PolicyEffect(val wire: String) {
    /** The change allows what it is about. */
    ALLOW("allow"),

    /** The change denies what it is about. */
    DENY("deny"),
    ;

    companion object {
        /** The effect of a wire value, or null when the value is not an effect. */
        fun of(wire: String): PolicyEffect? = values().firstOrNull { it.wire == wire }
    }
}

/**
 * The kind of a scope of the policy store.
 *
 * The local scope holds the policy of the local tasks of this device. The account scope holds
 * the policy of the canonical sessions of one account. The two scopes never share a file, so a
 * policy of one of them is never read for the other one.
 */
internal enum class PolicyScopeKind(val wire: String) {
    /** The scope of the local tasks of this device. */
    LOCAL("local"),

    /** The scope of the canonical sessions of one account. */
    ACCOUNT("account"),
}

/**
 * The scope of the policy store.
 *
 * The scope names the deployment and the node a policy belongs to. Two accounts never share a
 * scope, so the grant of one account is never read for another one, and the revoke of one
 * account never reaches the sessions of another one.
 *
 * The scope is the discriminator of the directory of the store on the disk, and it is written
 * into every change, so a change of a foreign scope is never read as a change of this one.
 */
internal data class PolicyAppScope(
    val kind: PolicyScopeKind,
    val endpointOrigin: String,
    val nodeId: String,
) {
    init {
        require(endpointOrigin.isNotBlank()) { "A scope of the policy needs an origin" }
        require(nodeId.isNotBlank()) { "A scope of the policy needs a node" }
        require(endpointOrigin.length <= MAX_ORIGIN_LENGTH) { "The origin of a scope of the policy is too long" }
        require(nodeId.length <= MAX_NODE_ID_LENGTH) { "The node of a scope of the policy is too long" }
    }

    /**
     * The digest that scopes the directory of the store.
     *
     * The digest hides the origin, which may be a private address, and it is stable, so the
     * same scope always names the same directory.
     */
    val digest: String get() = NodeDigest.sha256Hex(
        listOf(
            SCOPE_SALT,
            kind.wire,
            endpointOrigin.lowercase(),
            nodeId.trim(),
        ).joinToString(separator = "|"),
    )

    /** A short name of the scope, for the screen. */
    val label: String get() = when (kind) {
        PolicyScopeKind.LOCAL -> "本机"
        PolicyScopeKind.ACCOUNT -> "$endpointOrigin / $nodeId"
    }

    companion object {
        /** The salt of the digest of a scope. It is a constant, so the scope is stable. */
        private const val SCOPE_SALT = "superagent.policy.scope.v1"

        /** The largest accepted length of the origin of a scope. */
        const val MAX_ORIGIN_LENGTH = 512

        /** The largest accepted length of the node of a scope. */
        const val MAX_NODE_ID_LENGTH = 256

        /** The scope of the local tasks of this device. */
        fun local(): PolicyAppScope = PolicyAppScope(PolicyScopeKind.LOCAL, "local", "local")

        /** The scope of the canonical sessions of one account. */
        fun account(endpointOrigin: String, nodeId: String): PolicyAppScope =
            PolicyAppScope(PolicyScopeKind.ACCOUNT, endpointOrigin.trim().trimEnd('/'), nodeId.trim())

        /**
         * The origin of an endpoint, in one canonical form.
         *
         * The origin is the part of the endpoint that names the deployment, so two nodes of one
         * deployment share a scope. The path, the query and the fragment never belong to it,
         * and the credential is never part of it.
         */
        fun originOf(endpoint: String): String {
            val trimmed = endpoint.trim().trimEnd('/')
            val uri = try {
                java.net.URI(trimmed)
            } catch (failure: Exception) {
                return trimmed.lowercase()
            }
            val scheme = uri.scheme?.lowercase()?.takeIf { it.isNotEmpty() } ?: return trimmed.lowercase()
            val host = uri.host?.lowercase()?.takeIf { it.isNotEmpty() } ?: return trimmed.lowercase()
            val port = if (uri.port > 0) ":" + uri.port else ""
            return scheme + "://" + host + port
        }
    }
}
