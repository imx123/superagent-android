package superagent.android.memory.downlink

/**
 * The scopes a reader of the approved memories may read.
 *
 * **The access is always named by the caller.** A reader never reads a scope it did not ask
 * for, and the cache of the approved memories is not readable as a whole by accident: the
 * reader has to say which scopes it may see.
 *
 * The daily work of this device asks for the facts of the user and for the facts of this
 * device, and for nothing else. A fact of another project belongs to the control plane, so a
 * reader of a project names that project itself; the control plane decides which projects a
 * task of the control plane may read, and this device only carries out what it was given.
 *
 * The access never widens itself: a reader that asks for nothing reads nothing.
 */
internal data class ApprovedMemoryAccess(
    /** True when the facts of the user as a whole may be read. */
    val userGlobal: Boolean = false,
    /** The node scopes that may be read, for example `node:phone-1`. */
    val nodeEnvScopeIds: Set<String> = emptySet(),
    /** The project scopes that may be read. */
    val projectScopeIds: Set<String> = emptySet(),
) {
    /** True when the access covers the scope of a record. */
    fun allows(scopeType: ApprovedMemoryScopeType, scopeId: String): Boolean = when (scopeType) {
        ApprovedMemoryScopeType.USER_GLOBAL -> userGlobal && scopeId == "global"
        ApprovedMemoryScopeType.NODE_ENV -> covers(nodeEnvScopeIds, scopeId)
        ApprovedMemoryScopeType.PROJECT -> covers(projectScopeIds, scopeId)
    }

    /** True when the set of scopes covers the scope of a record. */
    private fun covers(scopes: Set<String>, scopeId: String): Boolean =
        scopes.contains(scopeId) || scopes.contains(ANY_SCOPE)

    companion object {
        /** The marker of every scope of a kind. */
        const val ANY_SCOPE = "*"

        /**
         * The access of the daily work of this device.
         *
         * The daily work reads the facts of the user and the facts of this device. It reads no
         * fact of another machine and no fact of another project, so a local task never carries
         * the memory of a project into its context.
         */
        fun localTask(nodeId: String): ApprovedMemoryAccess = ApprovedMemoryAccess(
            userGlobal = true,
            nodeEnvScopeIds = setOf(nodeScopeId(nodeId)),
        )

        /**
         * The access of the screen of the user.
         *
         * The screen shows the approved memories the control plane sent to this node, so it
         * covers every scope the local cache holds. The control plane already decided which
         * scopes this node may read when it built the manifest.
         */
        fun account(): ApprovedMemoryAccess = ApprovedMemoryAccess(
            userGlobal = true,
            nodeEnvScopeIds = setOf(ANY_SCOPE),
            projectScopeIds = setOf(ANY_SCOPE),
        )

        /** The scope id of the facts of one node. */
        fun nodeScopeId(nodeId: String): String = "node:" + nodeId.trim()
    }
}
