package superagent.android.nativecapability

import java.security.MessageDigest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Only these fixed metadata fields survive the platform callback. Never retain a StatusBarNotification or its key. */
internal data class ExternalNotice(val eventId: String, val packageName: String, val postedAt: String) {
    fun isFresh(now: Long): Boolean = postedAt.toLongOrNull()?.let {
        postedAt.length == 13 && it in (now - 120_000L)..(now + 30_000L)
    } ?: false
    fun signingInput(node: String, installation: String, key: String, content: NoticeContent? = null): String =
        if (content == null) frame("superagent.android.external-notification.v1", node, installation, key, eventId, packageName, postedAt)
        else frame("superagent.android.external-notification.v2", node, installation, key, eventId, packageName, postedAt,
            content.mode.wire, content.title, content.body)
    fun wireBody(installationId: String, keyId: String, signature: String, content: NoticeContent? = null) = buildJsonObject {
        put("installationId", installationId); put("keyId", keyId); put("eventId", eventId)
        put("packageName", packageName); put("postedAt", postedAt); put("signature", signature)
        if (content != null) {
            put("contentMode", content.mode.wire); put("title", content.title); put("body", content.body)
        }
    }
    companion object {
        private val pkg = Regex("[A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z][A-Za-z0-9_]*)+")
        fun create(app: String, own: String, rawKey: String?, time: Long, summary: Boolean): ExternalNotice? {
            if (summary || time <= 0 || app == own || app.length > 223 || !pkg.matches(app) ||
                rawKey.isNullOrEmpty() || rawKey.length > 4096) return null
            return ExternalNotice(digest(frame(rawKey, time.toString())), app, time.toString())
        }
        fun frame(vararg fields: String) = fields.joinToString("") { "${it.toByteArray(Charsets.UTF_8).size}:$it" }
        fun digest(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
            .joinToString("") { ((it.toInt() and 255) + 256).toString(16).substring(1) }
    }
}

/** Re-check authorization before every retry. Unknown delivery is retried only with the same logical event. */
internal fun deliverNotice(allowed: () -> Boolean, send: () -> Int, delay: (Long) -> Unit) {
    for (attempt in 0..2) {
        if (!allowed()) return
        val status = send()
        if (status !in 500..599 && status != 429 && status != 0) return
        if (attempt < 2) delay(1_000L shl attempt)
    }
}

/** Bounds distinct notices admitted to the in-memory network queue, including retries, without storing content. */
internal class NoticeRateGate(private val max: Int = 24) {
    private val times = ArrayDeque<Long>()
    @Synchronized fun take(now: Long): Boolean {
        while (times.isNotEmpty() && now - times.first() >= 60_000L) times.removeFirst()
        if (times.size >= max) return false
        times.addLast(now)
        return true
    }
}
