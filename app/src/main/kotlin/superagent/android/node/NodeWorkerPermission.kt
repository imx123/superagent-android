package superagent.android.node

/**
 * The permission modes of a worker session.
 *
 * A permission is a mode of the protocol, not a name of a tool. The modes this node knows form
 * a ladder: the narrowest mode first. A session may be moved down the ladder, and it is never
 * moved up, because the authority of a session is the one the control plane gave it when the
 * session was created.
 *
 * A mode that is not on the ladder is not read as another mode. It is refused, so a command that
 * names a mode of another vocabulary never changes a session of this node.
 */
internal object NodeWorkerPermission {

    /** The mode of a session that may only read. */
    const val READ_ONLY = "read-only"

    /** The mode of a session that may write inside the workspace of its assignment. */
    const val WORKSPACE_WRITE = "workspace-write"

    /** The modes this node supports, the narrowest one first. */
    val SUPPORTED: List<String> = listOf(READ_ONLY, WORKSPACE_WRITE)

    /** The longest accepted text of a mode. A mode is a short word of the protocol. */
    const val MAX_PERMISSION_LENGTH = 64

    /**
     * The place of a mode on the ladder, or null when the mode is not one this node knows.
     *
     * The place is the number of the mode, so a smaller place is a narrower mode.
     */
    fun rank(mode: String): Int? = when (mode.trim()) {
        READ_ONLY -> 0
        WORKSPACE_WRITE -> 1
        else -> null
    }

    /** True when the mode is one of the modes of the protocol this node supports. */
    fun isSupported(mode: String): Boolean = rank(mode) != null

    /**
     * True when the requested mode is the mode of the session or a narrower one.
     *
     * The result is false when one of the two modes is not on the ladder, because a mode this
     * node does not know can neither be narrowed nor compared.
     */
    fun narrows(current: String, requested: String): Boolean {
        val from = rank(current) ?: return false
        val to = rank(requested) ?: return false
        return to <= from
    }
}
