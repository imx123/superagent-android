package superagent.android.permission

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import superagent.android.node.NodeConnectionConfig
import superagent.android.node.NodeTls
import superagent.android.node.NodeUrls

/**
 * The answer of the control plane to one call of the permission sync.
 *
 * The answer says what happened and nothing else. A refusal carries the stable code of the
 * contract and never the text of the control plane, so a refusal never carries a text of
 * another program into a log or into the state of this device.
 */
internal sealed interface PermissionSyncAnswer<out T> {

    /** The control plane answered the call. */
    data class Ok<T>(val value: T) : PermissionSyncAnswer<T>

    /** The control plane refused the call with a stable code. */
    data class Refused(val code: String) : PermissionSyncAnswer<Nothing>

    /** The call did not reach the control plane, or the control plane could not answer. */
    data object Unreachable : PermissionSyncAnswer<Nothing>
}

/**
 * The transport of the permission sync.
 *
 * The transport is an interface, so the client of the sync can be driven without a network.
 */
internal interface PermissionSyncTransport {

    /**
     * Reads the state of the permissions of the control plane.
     *
     * The pull is the reconciliation: it hands out the whole state, the changes since the
     * cursor of this device and every open conflict.
     */
    fun pull(
        nodeId: String,
        epoch: String,
        after: Long,
        knownChangeIds: List<String>,
    ): PermissionSyncAnswer<PermissionPullResponse>

    /**
     * Sends a batch of changes of this device.
     *
     * The batch is answered part by part: an answer of the batch holds one result per change.
     */
    fun push(
        nodeId: String,
        submissions: List<PermissionSyncSubmission>,
    ): PermissionSyncAnswer<List<PermissionChangeOutcome>>

    fun cancel() {}
}

/**
 * The HTTPS transport of the permission sync.
 *
 * The transport uses the endpoint of the node, the credential of the node and the transport
 * security of the node, so the permission sync leaves the device the same way the commands of
 * the node do and reaches the same deployment. Redirects are refused, so a credential never
 * reaches another origin.
 *
 * The transport carries the credential of the node and nothing else: the token of the
 * operator, the token of a viewer and the token of a Session open nothing here, and this
 * client never holds one of them.
 */
internal class OkHttpPermissionSyncTransport(private val config: NodeConnectionConfig) : PermissionSyncTransport {

    private val engine = lazy { buildClient(config) }
    private val client by engine

    override fun cancel() {
        if (engine.isInitialized()) client.dispatcher.cancelAll()
    }

    override fun pull(
        nodeId: String,
        epoch: String,
        after: Long,
        knownChangeIds: List<String>,
    ): PermissionSyncAnswer<PermissionPullResponse> {
        val url = permissionsUrl(nodeId).newBuilder()
            .addQueryParameter("epoch", epoch)
            .addQueryParameter("after", after.toString())
            // This client speaks the restrict-only operation, so it always asks for its
            // increments. A control plane that does not know the parameter ignores it and does
            // not declare the capability in its answer, and this client then never sends such a
            // change to it.
            .addQueryParameter("exactResourceRevoke", "1")
            .addQueryParameter("exactResourceExpiry", "1")
            .apply {
                for (id in knownChangeIds) addQueryParameter("changeId", id)
            }
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.credential}")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .get()
            .build()
        return execute(request) { body ->
            PermissionSyncWire.decodePull(body)?.let { PermissionSyncAnswer.Ok(it) }
                ?: PermissionSyncAnswer.Refused(CODE_PROTOCOL)
        }
    }

    override fun push(
        nodeId: String,
        submissions: List<PermissionSyncSubmission>,
    ): PermissionSyncAnswer<List<PermissionChangeOutcome>> {
        if (submissions.isEmpty()) {
            return PermissionSyncAnswer.Ok(emptyList())
        }
        if (submissions.size > PermissionSyncWire.MAX_CHANGES) {
            return PermissionSyncAnswer.Refused(CODE_BATCH_TOO_LARGE)
        }
        val body = PermissionSyncWire.encodeBatch(submissions)
        val bytes = body.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BODY_BYTES) {
            return PermissionSyncAnswer.Refused(CODE_BATCH_TOO_LARGE)
        }
        val request = Request.Builder()
            .url(changesUrl(nodeId))
            .header("Authorization", "Bearer ${config.credential}")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Content-Type", "application/json")
            .post(bytes.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return execute(request) { answer ->
            PermissionSyncWire.decodeBatch(answer)?.let { PermissionSyncAnswer.Ok(it) }
                ?: PermissionSyncAnswer.Refused(CODE_PROTOCOL)
        }
    }

    /** The endpoint of the state of the permissions of one node. */
    private fun permissionsUrl(nodeId: String): HttpUrl = NodeUrls.base(config).newBuilder()
        .addPathSegment("v1")
        .addPathSegment("nodes")
        .addPathSegment(nodeId)
        .addPathSegment("permissions")
        .build()

    /** The endpoint of the changes of one node. */
    private fun changesUrl(nodeId: String): HttpUrl = NodeUrls.base(config).newBuilder()
        .addPathSegment("v1")
        .addPathSegment("nodes")
        .addPathSegment(nodeId)
        .addPathSegment("permissions")
        .addPathSegment("changes")
        .build()

    /**
     * Runs one call and reads the answer.
     *
     * A status of the control plane is classified by its own rules: the answer of a call that
     * was refused for good is a refusal with a code, and a failure of the network or a status
     * that may pass is a failure that may pass. A refusal of the credential is a refusal and
     * not a failure, because a failure that may pass would keep the client trying a call the
     * control plane will never open.
     */
    private fun <T> execute(
        request: Request,
        read: (String) -> PermissionSyncAnswer<T>,
    ): PermissionSyncAnswer<T> {
        val call = client.newCall(request)
        return try {
            call.execute().use { response ->
                val body = readBody(response)
                when {
                    response.code == 200 -> body?.let(read) ?: PermissionSyncAnswer.Refused(CODE_PROTOCOL)
                    response.code == 401 || response.code == 403 -> PermissionSyncAnswer.Refused(CODE_UNAUTHORIZED)
                    response.code == 404 -> PermissionSyncAnswer.Refused(CODE_NOT_FOUND)
                    response.code == 409 -> PermissionSyncAnswer.Refused(codeOf(body.orEmpty()))
                    response.code == 400 -> PermissionSyncAnswer.Refused(CODE_INVALID_REQUEST)
                    response.code == 413 -> PermissionSyncAnswer.Refused(CODE_BATCH_TOO_LARGE)
                    response.code == 408 || response.code == 429 || response.code >= 500 ->
                        PermissionSyncAnswer.Unreachable
                    else -> PermissionSyncAnswer.Refused(CODE_REFUSED)
                }
            }
        } catch (failure: IOException) {
            PermissionSyncAnswer.Unreachable
        }
    }

    /** The stable code of a refusal of the control plane. */
    private fun codeOf(body: String): String {
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
        val code = (root?.get("code") as? JsonPrimitive)?.takeIf { it.isString }?.content
        return code?.takeIf { it.matches(Regex("[a-z][a-z0-9_-]{0,79}")) } ?: CODE_REFUSED
    }

    /** Reads a complete response within the bound. Partial bodies are never applied. */
    private fun readBody(response: Response): String? {
        val source = response.body?.source() ?: return ""
        val limit = if (response.code == 200) SNAPSHOT_BODY_LIMIT else ERROR_BODY_LIMIT
        if (source.request(limit.toLong() + 1L)) return null
        return source.readUtf8()
    }

    companion object {
        /** The code of a refusal of the credential of the node. */
        const val CODE_UNAUTHORIZED = "unauthorized"

        /** The code of a route the control plane does not know. */
        const val CODE_NOT_FOUND = "route-not-found"

        /** The code of a request the control plane refused as malformed. */
        const val CODE_INVALID_REQUEST = "invalid-request"

        /** The code of a batch that is too large. */
        const val CODE_BATCH_TOO_LARGE = "batch-too-large"

        /** The code of an answer the client cannot read. */
        const val CODE_PROTOCOL = "protocol-error"

        /** The code of a refusal the control plane did not name. */
        const val CODE_REFUSED = "refused"

        /** The largest body of a call of the sync. */
        const val MAX_BODY_BYTES = 256 * 1024

        private const val ERROR_BODY_LIMIT = 64 * 1024
        private const val SNAPSHOT_BODY_LIMIT = 16 * 1024 * 1024
        private const val CONNECT_TIMEOUT_SECONDS = 15L
        private const val READ_TIMEOUT_SECONDS = 20L
        private const val WRITE_TIMEOUT_SECONDS = 20L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /** Builds the client of the sync. It is the client of the node, with the same trust. */
        private fun buildClient(config: NodeConnectionConfig): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val fingerprint = config.tlsFingerprint?.trim()
            if (!fingerprint.isNullOrEmpty()) {
                val trustManager = NodeTls.pinnedTrustManager(fingerprint)
                val context = NodeTls.sslContext(trustManager)
                builder.sslSocketFactory(context.socketFactory, trustManager)
            }
            return builder.build()
        }
    }
}
