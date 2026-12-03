package superagent.android.memory.downlink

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
 * The answer of the control plane to one call of the downlink.
 *
 * The answer says what happened and nothing else. A refusal carries the stable code of the
 * contract and never the text of the control plane, so a refusal never carries a text of
 * another program into a log or into the state of this device.
 */
internal sealed interface ApprovedMemoryAnswer<out T> {

    /** The control plane answered the call. */
    data class Ok<T>(val value: T) : ApprovedMemoryAnswer<T>

    /** The control plane refused the call with a stable code. */
    data class Refused(val code: String) : ApprovedMemoryAnswer<Nothing>

    /**
     * The view of the control plane changed between two calls of the round.
     *
     * The client starts the round again with a new manifest, and it keeps the last complete
     * view of the cache until a whole round succeeds.
     */
    data object SnapshotChanged : ApprovedMemoryAnswer<Nothing>

    /** The call did not reach the control plane, or the control plane could not answer. */
    data object Unreachable : ApprovedMemoryAnswer<Nothing>
}

/**
 * The transport of the downlink of the approved memories.
 *
 * The transport is an interface, so the round of the sync can be driven without a network.
 */
internal interface ApprovedMemoryTransport {

    /**
     * Reads one page of the manifest.
     *
     * The first page of a round carries no snapshot and no cursor. Every later page carries
     * the snapshot of the round and the id of the last entry of the page before it, so the
     * control plane reads the same view for the whole round.
     */
    fun manifest(
        nodeId: String,
        snapshot: String?,
        after: String?,
    ): ApprovedMemoryAnswer<ApprovedMemoryManifestPage>

    /**
     * Reads the bodies of a batch of memories.
     *
     * The batch carries the snapshot of the round, so the control plane hands out the bodies
     * of the very view the manifest named, and it refuses the whole batch when one of the ids
     * is unknown or out of scope.
     */
    fun bodies(
        nodeId: String,
        snapshot: String,
        memoryIds: List<String>,
    ): ApprovedMemoryAnswer<ApprovedMemoryBodyBatch>

    /** Cancels the calls that are in flight. */
    fun cancel() {}
}

/**
 * The value of an answer, or null when the answer carries none.
 *
 * The cast is written out on purpose: the value keeps the type of the call it belongs to,
 * so a page of the manifest is never read as a batch of bodies and a batch of bodies is
 * never read as a page of the manifest.
 */
@Suppress("UNCHECKED_CAST")
internal fun <T> ApprovedMemoryAnswer<T>.valueOrNull(): T? {
    if (this !is ApprovedMemoryAnswer.Ok) return null
    return (this as ApprovedMemoryAnswer.Ok<T>).value
}

/** The code of a refusal, or null when the answer is not a refusal. */
internal fun <T> ApprovedMemoryAnswer<T>.refusalCode(): String? = (this as? ApprovedMemoryAnswer.Refused)?.code

/** True when the control plane said that the view of the round changed. */
internal fun <T> ApprovedMemoryAnswer<T>.viewChanged(): Boolean = this is ApprovedMemoryAnswer.SnapshotChanged

/**
 * The HTTPS transport of the downlink of the approved memories.
 *
 * The transport uses the endpoint of the node, the credential of the node and the transport
 * security of the node, so the downlink leaves the device the same way the commands of the
 * node do and reaches the same deployment. Redirects are refused, so a credential never
 * reaches another origin and a request never escapes to a host nobody named.
 *
 * The transport carries the credential of the node and nothing else. The token of the operator,
 * the token of a viewer and the token of a session open nothing here, and this client never
 * holds one of them.
 */
internal class OkHttpApprovedMemoryTransport(private val config: NodeConnectionConfig) : ApprovedMemoryTransport {

    private val engine = lazy { buildClient(config) }
    private val client by engine

    override fun cancel() {
        if (engine.isInitialized()) client.dispatcher.cancelAll()
    }

    override fun manifest(
        nodeId: String,
        snapshot: String?,
        after: String?,
    ): ApprovedMemoryAnswer<ApprovedMemoryManifestPage> {
        val url = manifestUrl(nodeId).newBuilder().apply {
            if (!snapshot.isNullOrEmpty()) addQueryParameter("snapshot", snapshot)
            if (!after.isNullOrEmpty()) addQueryParameter("after", after)
        }.build()
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer ${config.credential}")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .get()
            .build()
        return execute(request) { body ->
            ApprovedMemoryWire.decodeManifestPage(body)?.let { ApprovedMemoryAnswer.Ok(it) }
                ?: ApprovedMemoryAnswer.Refused(CODE_PROTOCOL)
        }
    }

    override fun bodies(
        nodeId: String,
        snapshot: String,
        memoryIds: List<String>,
    ): ApprovedMemoryAnswer<ApprovedMemoryBodyBatch> {
        if (memoryIds.size > ApprovedMemoryWire.MAX_BODY_RECORDS) {
            return ApprovedMemoryAnswer.Refused(CODE_BATCH_TOO_LARGE)
        }
        val body = ApprovedMemoryWire.encodeBodiesRequest(snapshot, memoryIds)
        val bytes = body.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BODY_BYTES) {
            return ApprovedMemoryAnswer.Refused(CODE_BATCH_TOO_LARGE)
        }
        val request = Request.Builder()
            .url(bodiesUrl(nodeId))
            .header("Authorization", "Bearer ${config.credential}")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Content-Type", "application/json")
            .post(bytes.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return execute(request) { answer ->
            ApprovedMemoryWire.decodeBodies(answer)?.let { ApprovedMemoryAnswer.Ok(it) }
                ?: ApprovedMemoryAnswer.Refused(CODE_PROTOCOL)
        }
    }

    /** The endpoint of the manifest of one node. */
    private fun manifestUrl(nodeId: String): HttpUrl = NodeUrls.base(config).newBuilder()
        .addPathSegment("v1")
        .addPathSegment("nodes")
        .addPathSegment(nodeId)
        .addPathSegment("memory")
        .addPathSegment("manifest")
        .build()

    /** The endpoint of the bodies of one node. */
    private fun bodiesUrl(nodeId: String): HttpUrl = NodeUrls.base(config).newBuilder()
        .addPathSegment("v1")
        .addPathSegment("nodes")
        .addPathSegment(nodeId)
        .addPathSegment("memory")
        .addPathSegment("bodies")
        .build()

    /**
     * Runs one call and reads the answer.
     *
     * A status of the control plane is classified by its own rules: the answer of a call that
     * was refused for good is a refusal with a code, a view that changed is the signal to
     * start the round again, and a failure of the network or a status that may pass is a
     * failure that may pass.
     */
    private fun <T> execute(
        request: Request,
        read: (String) -> ApprovedMemoryAnswer<T>,
    ): ApprovedMemoryAnswer<T> {
        val call = client.newCall(request)
        return try {
            call.execute().use { response ->
                val body = readBody(response)
                when {
                    response.code == 200 -> body?.let(read) ?: ApprovedMemoryAnswer.Refused(CODE_PROTOCOL)
                    response.code == 401 || response.code == 403 -> ApprovedMemoryAnswer.Refused(CODE_UNAUTHORIZED)
                    // A body that is not there and a route the control plane does not know are
                    // both answered with a code of the contract, so the code is read and kept.
                    response.code == 404 -> ApprovedMemoryAnswer.Refused(codeOf(body.orEmpty()))
                    response.code == 409 -> if (isSnapshotChanged(body.orEmpty())) {
                        ApprovedMemoryAnswer.SnapshotChanged
                    } else {
                        ApprovedMemoryAnswer.Refused(codeOf(body.orEmpty()))
                    }
                    response.code == 400 -> ApprovedMemoryAnswer.Refused(CODE_INVALID_REQUEST)
                    response.code == 413 -> ApprovedMemoryAnswer.Refused(CODE_BATCH_TOO_LARGE)
                    response.code == 408 || response.code == 429 || response.code >= 500 ->
                        ApprovedMemoryAnswer.Unreachable
                    else -> ApprovedMemoryAnswer.Refused(CODE_REFUSED)
                }
            }
        } catch (failure: IOException) {
            ApprovedMemoryAnswer.Unreachable
        }
    }

    /** True when the control plane said that the view of the round changed. */
    private fun isSnapshotChanged(body: String): Boolean = codeOf(body) == CODE_SNAPSHOT_CHANGED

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

        /** The code the control plane uses when the view of the round changed. */
        const val CODE_SNAPSHOT_CHANGED = "snapshot_changed"

        /** The largest body of a call of the downlink. */
        const val MAX_BODY_BYTES = 8 * 1024 * 1024

        private const val ERROR_BODY_LIMIT = 64 * 1024
        private const val SNAPSHOT_BODY_LIMIT = 8 * 1024 * 1024
        private const val CONNECT_TIMEOUT_SECONDS = 15L
        private const val READ_TIMEOUT_SECONDS = 30L
        private const val WRITE_TIMEOUT_SECONDS = 30L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /** Builds the client of the downlink. It is the client of the node, with the same trust. */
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
