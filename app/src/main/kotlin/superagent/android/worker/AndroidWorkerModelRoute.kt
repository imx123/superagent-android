package superagent.android.worker

import java.net.URI
import java.util.Locale
import superagent.android.node.NodeCredentialStore
import superagent.android.node.NodeTls

/**
 * The validation of a provisioned worker model.
 *
 * Every value that reaches the store passes through these checks, so the store only ever
 * holds a route that the app is able to use: an https endpoint of a host that is not the
 * control plane, a logical provider name, a logical model name and a bearer that can be
 * used as a header value.
 */
internal object AndroidWorkerModelRouteValidator {

    /** The longest accepted base url. */
    private const val MAX_BASE_URL = 512

    /** The longest accepted bearer. */
    private const val MAX_API_KEY = 4096

    /** The longest accepted logical name. */
    private const val MAX_NAME = 128

    /** A logical provider name is a lower case name without spaces. */
    private val PROVIDER = Regex("^[a-z0-9][a-z0-9._-]{0,63}$")

    /**
     * A logical model name. The names of the vendors carry slashes, dots, colons and
     * dashes, so only the characters that would break a header or a json document are
     * rejected.
     */
    private val MODEL = Regex("^[A-Za-z0-9][A-Za-z0-9._:/-]{0,127}$")

    /**
     * Accepts a logical provider name, or null when the name is not usable.
     */
    fun normalizeProvider(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > MAX_NAME) return null
        if (!PROVIDER.matches(trimmed)) return null
        return trimmed
    }

    /**
     * Accepts a logical model name, or null when the name is not usable.
     */
    fun normalizeModel(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > MAX_NAME) return null
        if (!MODEL.matches(trimmed)) return null
        if (superagent.android.BuildConfig.BUILD_TYPE == "trial" && trimmed != "MiniMax-M4") return null
        return trimmed
    }

    /**
     * Accepts an https origin of an OpenAI compatible endpoint.
     *
     * The url may carry a path, because the compatible endpoints are often mounted
     * below a prefix. It may not carry credentials, a query or a fragment, because the
     * bearer is the only secret of the request and a query would put a second one into
     * the log of the endpoint.
     */
    fun normalizeBaseUrl(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > MAX_BASE_URL) return null
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
        if (!trimmed.startsWith("https://", ignoreCase = true)) return null
        if (trimmed.contains('@') || trimmed.contains('?') || trimmed.contains('#')) return null
        val uri = try {
            URI(trimmed)
        } catch (failure: Exception) {
            return null
        }
        if (!uri.isAbsolute || uri.scheme == null) return null
        if (!uri.scheme.equals("https", ignoreCase = true)) return null
        if (uri.rawUserInfo != null || uri.userInfo != null) return null
        if (uri.rawQuery != null || uri.rawFragment != null) return null
        val host = uri.host ?: return null
        if (host.isEmpty() || host.any { it.isWhitespace() }) return null
        val port = uri.port
        if (port != -1 && (port < 1 || port > 65535)) return null
        val path = uri.rawPath.orEmpty()
        val normalized = buildString {
            append("https://").append(host.lowercase(Locale.US))
            if (port != -1) append(':').append(port)
            append(path.trimEnd('/'))
        }
        return normalized
    }

    /**
     * Accepts a bearer of the endpoint.
     *
     * The bearer ends up in a header, so control characters are rejected. Everything
     * else is left to the endpoint.
     */
    fun normalizeApiKey(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > MAX_API_KEY) return null
        if (trimmed.any { it.isISOControl() }) return null
        return trimmed
    }

    /**
     * Accepts an optional SHA-256 fingerprint of the leaf certificate and normalises it
     * to lower case hex, or null when the fingerprint is not a SHA-256 digest.
     */
    fun normalizeFingerprint(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        return NodeTls.normalizeFingerprint(trimmed)
    }

    /**
     * True when the endpoint is the control plane of the node connection.
     *
     * The worker model is an outbound call to a model endpoint. A route that points at
     * the control plane would turn the model credential into a credential of the control
     * plane, so such a route is refused before it is stored.
     */
    fun isControlPlane(context: android.content.Context, baseUrl: String): Boolean {
        val host = hostOf(baseUrl) ?: return false
        val endpoint = try {
            NodeCredentialStore(context).readMeta()?.endpoint
        } catch (failure: Exception) {
            null
        } ?: return false
        val controlHost = hostOf(endpoint) ?: return false
        return host == controlHost
    }

    /** The lower case host of an url, or null when the url carries no host. */
    fun hostOf(url: String): String? {
        val uri = try {
            URI(url)
        } catch (failure: Exception) {
            return null
        }
        return uri.host?.lowercase(Locale.US)
    }
}
