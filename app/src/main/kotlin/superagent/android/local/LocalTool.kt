package superagent.android.local

import cc.noharry.agent.spi.ToolProvider

/**
 * The gate of a local tool that does real work on this device.
 *
 * The runtime of a local task never holds the code that touches the device. It holds the
 * provider, and the provider only hands back the result the gate prepared. The gate runs in the
 * hook of the controller, right before the tool of the runtime runs, so the check of the
 * operating system permission and the check of the grant of the user are made at the moment of
 * the call and not at the moment the turn started.
 */
internal interface LocalToolGate : AutoCloseable {
    /** Device operations can retain temporary handles for a turn, never beyond revoke or close. */
    override fun close() = Unit


    /** Binds the gate to the one session that may use it. */
    fun bind(sessionId: String)

    /** Does the work of one call and keeps the result the tool of the runtime returns. */
    fun invoke(sessionId: String, argumentsJson: String): String
}

/** The first local task surface exposes one explicitly granted backend tool. */
internal data class LocalTool(
    val qualifiedName: String,
    val provider: ToolProvider,
    /** The gate of a tool that reads this device. Null for a tool that does no device work. */
    val gate: LocalToolGate? = null,
) {
    init {
        require(qualifiedName.matches(Regex("mcp__[A-Za-z0-9_]+__[A-Za-z0-9_]+"))) {
            "A local tool must name a qualified backend tool"
        }
    }
}
