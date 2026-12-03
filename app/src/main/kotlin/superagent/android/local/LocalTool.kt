package superagent.android.local

import cc.noharry.agent.spi.ToolProvider

/** The first local task surface exposes one explicitly granted backend tool. */
internal data class LocalTool(
    val qualifiedName: String,
    val provider: ToolProvider,
) {
    init {
        require(qualifiedName.matches(Regex("mcp__[A-Za-z0-9_]+__[A-Za-z0-9_]+"))) {
            "A local tool must name a qualified backend tool"
        }
    }
}
