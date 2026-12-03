package superagent.android.node

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/** Values that stay stable for the whole process. */
internal object NodeProcess {
    /** Stable for the lifetime of the process, so a restart of the app is visible to the server. */
    val bootId: String = UUID.randomUUID().toString()

    /**
     * The identity of a configuration.
     *
     * A configuration is identified by everything that names it, so a different endpoint, a
     * different node or a rotated credential starts a clean run. The salt keeps the digest from
     * revealing anything about the credential it covers.
     */
    fun identityOf(config: NodeConnectionConfig): String = NodeDigest.sha256Hex(
        listOf(
            IDENTITY_SALT,
            config.endpoint.trim().trimEnd('/'),
            config.nodeId.trim(),
            config.credential,
            config.tlsFingerprint?.trim().orEmpty(),
        ).joinToString(separator = "|")
    )

    /** The current time as an ISO instant, in UTC. */
    fun now(): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date())
    }

    /**
     * The moment of an instant of the control plane, as a number of milliseconds.
     *
     * The control plane writes its instants in UTC, with or without milliseconds. The result
     * is null when the text is not an instant of the control plane, so a text that is not an
     * instant never becomes a moment.
     */
    fun instantMillis(text: String): Long? {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return null
        for (pattern in INSTANT_PATTERNS) {
            val format = SimpleDateFormat(pattern, Locale.US)
            format.timeZone = TimeZone.getTimeZone("UTC")
            format.isLenient = false
            val parsed = runCatching { format.parse(trimmed) }.getOrNull() ?: continue
            return parsed.time
        }
        return null
    }

    /** The shapes of an instant of the control plane. */
    private val INSTANT_PATTERNS = arrayOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
    )

    private val IDENTITY_SALT: String = UUID.randomUUID().toString()
}
