package superagent.android.worker

import kotlin.io.encoding.Base64
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The binding of a session of the control plane that owns a credential.
 *
 * The binding is the identity of the work the credential belongs to: the session, the
 * assignment, the ticket and the three generations of the control plane. The binding is
 * carried by every exchange of a credential, so the control plane knows which credential it
 * issues and the node knows which credential it received.
 */
internal data class AndroidWorkerCredentialBinding(
    /** The canonical session id of the control plane. */
    val sessionId: String,
    /** The canonical assignment id of the control plane. */
    val assignmentId: String,
    /** The canonical ticket id of the control plane. */
    val ticketId: String,
    /** The epoch of the assignment the session belongs to. */
    val assignmentEpoch: Long,
    /** The epoch of the lifecycle of the session. */
    val sessionLifecycleEpoch: Long,
    /** The version of the tool token of the session. */
    val toolTokenVersion: Long,
)

/** Token claims are used only to schedule renewal of a credential from the pinned control plane. */
internal class AndroidWorkerTokenMetadata(
    val nodeId: String,
    val sessionId: String,
    val assignmentId: String,
    val toolTokenVersion: Long,
    val expiresAtMillis: Long,
) {
    fun matches(nodeId: String, binding: AndroidWorkerCredentialBinding): Boolean =
        this.nodeId == nodeId && sessionId == binding.sessionId && assignmentId == binding.assignmentId
}

internal object AndroidWorkerSessionToken {
    const val MAX_LENGTH = 8 * 1024
    private val encodedPart = Regex("[A-Za-z0-9_-]+")
    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L

    fun metadata(token: String): AndroidWorkerTokenMetadata? {
        if (token.length > MAX_LENGTH) return null
        val parts = token.split('.')
        if (parts.size != 2 || parts.any { !encodedPart.matches(it) }) return null
        val claims = runCatching {
            val bytes = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT).decode(parts.first())
            Json.parseToJsonElement(bytes.decodeToString(throwOnInvalidSequence = true)) as? JsonObject
        }.getOrNull() ?: return null
        if (claims.number("v") != 1L || claims.text("role") != "worker" || claims.text("backend") != "android") return null
        val seconds = claims.number("exp")?.takeIf { it in 1L..Long.MAX_VALUE / 1_000L } ?: return null
        return AndroidWorkerTokenMetadata(
            nodeId = claims.text("nodeId") ?: return null,
            sessionId = claims.text("sid") ?: return null,
            assignmentId = claims.text("aid") ?: return null,
            toolTokenVersion = claims.number("tv") ?: return null,
            expiresAtMillis = seconds * 1_000L,
        )
    }

    private fun JsonObject.text(name: String): String? =
        (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf { it.isNotEmpty() }

    private fun JsonObject.number(name: String): Long? =
        (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.content
            ?.toLongOrNull()?.takeIf { it in 0L..MAX_SAFE_INTEGER }
}
