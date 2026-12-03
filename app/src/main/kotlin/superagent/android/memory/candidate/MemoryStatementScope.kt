package superagent.android.memory.candidate

/**
 * The scope a statement of this device may be about.
 *
 * The list is the list of the control plane and it is closed: a fact of the person, a fact of
 * the machine that stated it and a fact of a Project. A Ticket is not a scope of its own and
 * this device never offers one.
 *
 * **This device never guesses a permission.** The scope says what the person of this device
 * wants to say something about; whether the device may say it is decided by the control plane,
 * which knows the records that tie a device to a Project and nobody else.
 */
internal enum class MemoryStatementScope(val wire: String) {

    /** A fact of the person of this device. */
    USER_GLOBAL("user_global"),

    /** A fact of the machine that stated it. */
    NODE_ENV("node_env"),

    /** A fact of a Project this device may name. */
    PROJECT("project"),
    ;

    companion object {

        /** The scope of the person. Its id is always the global one. */
        const val GLOBAL_ID = "global"

        /** The longest scope id the control plane reads. */
        const val MAX_SCOPE_ID = 160

        /** The longest project id that still fits into a scope id. */
        const val MAX_PROJECT_ID = 140

        /**
         * The scope and the id of a scope of this device.
         *
         * The id of the person and the id of the machine follow from the node, so they are
         * never typed by the user. The id of a Project is typed by the user and it is only
         * checked for its shape here: whether the device may speak about that Project is
         * decided by the control plane, which holds the records of that Project.
         */
        fun resolve(
            scope: MemoryStatementScope,
            nodeId: String,
            projectId: String,
        ): Pair<String, String>? = when (scope) {
            MemoryStatementScope.USER_GLOBAL -> scope.wire to GLOBAL_ID
            MemoryStatementScope.NODE_ENV -> {
                val node = nodeId.trim()
                if (node.isEmpty()) null else scope.wire to "node:$node"
            }
            MemoryStatementScope.PROJECT -> {
                val project = projectId.trim()
                if (project.isEmpty() || project.length > MAX_PROJECT_ID) null
                else if (project.any { it.isWhitespace() || it.isISOControl() }) null
                else scope.wire to "project:$project"
            }
        }
    }
}

/**
 * True when the text is a name the control plane accepts.
 *
 * The control plane reads an id of a node, of an installation, of a key, of an intent and of
 * a disposition as a short name of printable characters without a space, so the id of an
 * observation is checked the same way here: a name that the control plane would refuse is
 * never sent to it.
 */
internal fun isMemoryToken(value: String): Boolean =
    value.isNotEmpty() && value.length <= 128 && value.all { character ->
        character.isLetterOrDigit() && character.code < 128 ||
            character == '_' || character == '.' || character == ':' || character == '@' || character == '-'
    }
