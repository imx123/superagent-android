package superagent.android.node

import java.net.URI
import java.util.Locale

/** Serialize trust mutations and the person authorizing a source for that trust. */
internal object NodeEnrollmentMutation {
    private val lock = Any()
    fun <T> run(action: () -> T): T = synchronized(lock, action)
}

internal enum class NodeEnrollmentWriteResult { Unchanged, Changed }

/** Only a verified prior enrollment can prove that an ordinary settings save is a no-op. */
internal fun applyNodeEnrollmentWrite(
    previous: NodeEnrollment?,
    desired: NodeEnrollment,
    rePair: Boolean,
    replace: () -> Unit,
): NodeEnrollmentWriteResult {
    if (!rePair && previous != null && previous.sameTrustAs(desired)) return NodeEnrollmentWriteResult.Unchanged
    replace()
    return NodeEnrollmentWriteResult.Changed
}

private fun NodeEnrollment.sameTrustAs(other: NodeEnrollment): Boolean =
    nodeId == other.nodeId && credential == other.credential &&
        (endpoint == other.endpoint || connectionUri(endpoint)?.let { it == connectionUri(other.endpoint) } == true) &&
        (tlsFingerprint == other.tlsFingerprint || normalizedPin(tlsFingerprint)?.let { it == normalizedPin(other.tlsFingerprint) } == true)

private data class ConnectionUri(val host: String, val port: Int, val rawPath: String)

private fun connectionUri(raw: String): ConnectionUri? = runCatching {
    val uri = URI(raw)
    val host = uri.host?.lowercase(Locale.ROOT) ?: return null
    if (!uri.scheme.equals("https", ignoreCase = true) || uri.rawUserInfo != null ||
        uri.rawQuery != null || uri.rawFragment != null) return null
    val port = if (uri.port == -1) 443 else uri.port
    if (port !in 1..65535) return null
    val path = uri.rawPath.orEmpty().takeUnless { it == "/" }.orEmpty()
    ConnectionUri(host, port, path)
}.getOrNull()

private fun normalizedPin(raw: String?): String? =
    raw?.replace(":", "")?.replace("-", "")?.replace(" ", "")?.lowercase(Locale.ROOT)
        ?.takeIf { it.length == 64 && it.all { ch -> ch in '0'..'9' || ch in 'a'..'f' } }