package superagent.android.node

/**
 * The connection settings of one node.
 *
 * The credential is a long lived bearer secret. It is never logged, never serialized into a
 * payload and never persisted, so [toString] redacts it and the endpoint, which may be a private
 * address.
 */
internal data class NodeConnectionConfig(
    val endpoint: String,
    val nodeId: String,
    val credential: String,
    val tlsFingerprint: String? = null,
) {
    override fun toString(): String =
        "NodeConnectionConfig(endpoint=<redacted>, nodeId=$nodeId, credential=<redacted>, " +
            "tlsPinned=${!tlsFingerprint.isNullOrBlank()})"
}
