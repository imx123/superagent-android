package superagent.android.memory.candidate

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
 * What the control plane answered to one candidate.
 *
 * The outcome is what this device may do with the candidate it sent. It never carries the
 * text of the candidate and never the answer of the control plane itself, so a failure never
 * leaks the reason of a refusal into a log line, an event or an exception.
 */
internal enum class MemoryIngressOutcome {
    /** The control plane took the candidate and told where it waits. */
    ACCEPTED,

    /** The control plane does not hold this intent, so it was never taken. */
    NOT_FOUND,

    /** The answer was lost or the control plane is busy; the same candidate may be sent again. */
    RETRYABLE,

    /** The credential of the node was refused. The candidate stays in the queue. */
    CREDENTIAL_REFUSED,

    /** The intent was closed; the person has to confirm the statement again. */
    CLOSED,

    /** The control plane refused the candidate for good; the person has to confirm again. */
    NEEDS_CONFIRMATION,

    /** The control plane does not offer this door. */
    ROUTE_MISSING,
}

/**
 * The answer of the control plane to one candidate.
 *
 * The answer carries the place where the candidate waits and whether the very same fact was
 * already in the queue. It never carries the text of the candidate.
 */
internal data class MemoryIngressAnswer(
    val outcome: MemoryIngressOutcome,
    /** Where the candidate waits at the control plane. */
    val status: String = "",
    /** Whether the very same fact was already in the queue. */
    val duplicate: Boolean = false,
    /** The name of the refusal of the control plane, when there was one. */
    val code: String = "",
    /**
     * What became of the review of the intent, when the control plane said.
     *
     * It is one of [MemoryIngressReview] and nothing else, and it is empty when the control plane
     * was not asked about the review or did not answer. **A receipt is not a review**: [status]
     * says that the candidate was received and where it waits, and only this says what was
     * decided about it.
     */
    val review: String = "",
)

/**
 * What became of the review of one intent, as the control plane names it.
 *
 * The list is closed. `unknown` is a real answer: the control plane cannot say what was decided
 * about that intent, and this device shows that it does not know instead of guessing.
 */
internal object MemoryIngressReview {
    /** The candidate still waits for a decision. */
    const val PENDING = "pending"

    /** A person decided for the candidate and it became a memory. */
    const val APPROVED = "approved"

    /** A person decided against the candidate. */
    const val REJECTED = "rejected"

    /** The control plane cannot say what was decided about the intent. */
    const val UNKNOWN = "unknown"

    /** The states of the list. */
    val VALUES = setOf(PENDING, APPROVED, REJECTED, UNKNOWN)

    /** True when the control plane will never say more about this intent than it said. */
    fun isFinal(review: String): Boolean = review == APPROVED || review == REJECTED || review == UNKNOWN

    /** The state, when it is one of the list, and an empty text otherwise. */
    fun of(value: String?): String = if (value != null && value in VALUES) value else ""
}

/**
 * Reads the answer of the control plane to a candidate.
 *
 * The reading is a pure function of the status and the body of the answer, so it can be
 * checked without a network and without a control plane.
 *
 * **The name of the refusal decides, and the status only decides when there is no name.**
 * The control plane answers a refusal of the ingress with the name of the refusal, and the
 * status alone is ambiguous: a 404 is a node the control plane does not know, a key it does
 * not know and a door that is not there. The name is the more precise fact, so it is read
 * first and the status is only the fallback for the answers that carry no name.
 */
internal object MemoryIngressResponse {

    /** The names of the refusals of the ingress. The list is closed. */
    private val NEEDS_CONFIRMATION = setOf(
        "intent_conflict",
        "key_conflict",
        "key_revoked",
        "installation_retired",
        "signature_invalid",
        "scope_not_permitted",
        "source_not_owned",
        "invalid_request",
        "submit_refused",
    )

    /**
     * The names of the refusals that may pass.
     *
     * `key_unknown` is one of them: it says that the control plane does not hold the key of this
     * installation **yet**. The operator registers the key of an installation after the app has
     * shown the material of it, so a statement that is made before that registration waits for
     * it. Throwing the statement of the person away would not help: the next statement would be
     * signed by the very same key and would be refused in the very same way.
     */
    private val RETRYABLE = setOf(
        "key_unknown",
        "node_unknown",
        "node_not_android",
        "internal_error",
    )

    /** The answer of the control plane to a candidate that was sent. */
    fun classifySubmit(status: Int, body: String): MemoryIngressAnswer {
        val code = codeOf(body)
        if (code.isNotEmpty()) {
            val outcome = outcomeOf(code)
            if (outcome != null) return MemoryIngressAnswer(outcome, code = code)
        }
        return when {
            status == 200 || status == 201 -> receiptOf(body, MemoryIngressOutcome.RETRYABLE)
            status == 401 || status == 403 -> MemoryIngressAnswer(MemoryIngressOutcome.CREDENTIAL_REFUSED)
            status == 404 -> MemoryIngressAnswer(MemoryIngressOutcome.ROUTE_MISSING)
            status == 409 -> MemoryIngressAnswer(MemoryIngressOutcome.NEEDS_CONFIRMATION)
            status == 410 -> MemoryIngressAnswer(MemoryIngressOutcome.CLOSED)
            status == 400 -> MemoryIngressAnswer(MemoryIngressOutcome.NEEDS_CONFIRMATION)
            else -> MemoryIngressAnswer(MemoryIngressOutcome.RETRYABLE)
        }
    }

    /** The answer of the control plane to a question about one intent. */
    fun classifyReceipt(status: Int, body: String): MemoryIngressAnswer {
        val code = codeOf(body)
        if (code.isNotEmpty()) {
            val outcome = outcomeOf(code)
            if (outcome != null) return MemoryIngressAnswer(outcome, code = code)
        }
        return when {
            status == 200 -> receiptOf(body, MemoryIngressOutcome.RETRYABLE)
            status == 404 -> MemoryIngressAnswer(MemoryIngressOutcome.NOT_FOUND)
            status == 401 || status == 403 -> MemoryIngressAnswer(MemoryIngressOutcome.CREDENTIAL_REFUSED)
            status == 410 -> MemoryIngressAnswer(MemoryIngressOutcome.CLOSED)
            status == 408 || status == 429 || status >= 500 -> MemoryIngressAnswer(MemoryIngressOutcome.RETRYABLE)
            else -> MemoryIngressAnswer(MemoryIngressOutcome.RETRYABLE)
        }
    }

    /**
     * The answer of the control plane to a question about the review of one intent.
     *
     * The door of the review answers with the state of the review and with nothing else, so the
     * body is read for that one field. A state that is not one of the closed list is not read as
     * a state at all: the answer is then treated as one that may be asked again, and this device
     * keeps saying that it does not know.
     */
    fun classifyReview(status: Int, body: String): MemoryIngressAnswer {
        val root = root(body)
        val state = MemoryIngressReview.of(
            (root?.get("state") as? JsonPrimitive)?.takeIf { it.isString }?.content,
        )
        return when {
            status == 200 && state.isNotEmpty() ->
                MemoryIngressAnswer(MemoryIngressOutcome.ACCEPTED, review = state)
            status == 200 -> MemoryIngressAnswer(MemoryIngressOutcome.RETRYABLE)
            status == 404 -> MemoryIngressAnswer(MemoryIngressOutcome.NOT_FOUND)
            status == 401 || status == 403 -> MemoryIngressAnswer(MemoryIngressOutcome.CREDENTIAL_REFUSED)
            else -> MemoryIngressAnswer(MemoryIngressOutcome.RETRYABLE)
        }
    }

    /** The outcome of a named refusal, or null when the name is not one of this protocol. */
    private fun outcomeOf(code: String): MemoryIngressOutcome? = when {
        code == "intent_closed" -> MemoryIngressOutcome.CLOSED
        code == "intent_not_found" -> MemoryIngressOutcome.NOT_FOUND
        code in NEEDS_CONFIRMATION -> MemoryIngressOutcome.NEEDS_CONFIRMATION
        code in RETRYABLE -> MemoryIngressOutcome.RETRYABLE
        else -> null
    }

    /** The name of the refusal in the body of an answer, or an empty text when there is none. */
    private fun codeOf(body: String): String {
        val root = root(body) ?: return ""
        val element = root["code"] as? JsonPrimitive ?: return ""
        if (!element.isString) return ""
        return element.content
    }

    /** The receipt in the body of an answer. */
    private fun receiptOf(body: String, fallback: MemoryIngressOutcome): MemoryIngressAnswer {
        val root = root(body) ?: return MemoryIngressAnswer(fallback)
        val status = (root["status"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: return MemoryIngressAnswer(fallback)
        val duplicate = (root["duplicate"] as? JsonPrimitive)?.takeUnless { it.isString }?.content
            ?.toBooleanStrictOrNull() ?: false
        return MemoryIngressAnswer(MemoryIngressOutcome.ACCEPTED, status = status, duplicate = duplicate)
    }

    /** The body of an answer, when it is an object. */
    private fun root(body: String): JsonObject? =
        runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
}

/**
 * The door a device sends its memory candidates through.
 *
 * The transport is an interface, so the queue and the recovery of it can be exercised
 * without a network and without a control plane.
 */
internal interface MemoryCandidateTransport : java.io.Closeable {
    /** Sends one candidate and returns the answer of the control plane. */
    fun submit(body: String): MemoryIngressAnswer

    /** Asks for the receipt of one intent and returns the answer of the control plane. */
    fun receipt(intentId: String): MemoryIngressAnswer

    /**
     * Asks what was decided about one intent of one installation of this device.
     *
     * The question names the installation that sent the intent, so the control plane may check
     * that the intent really belongs to it. A door that does not know this question answers with
     * the receipt, which carries no review: the caller then keeps saying that it does not know.
     */
    fun review(intentId: String, installationId: String): MemoryIngressAnswer = receipt(intentId)

    override fun close() {}
}

/**
 * The HTTPS door of the memory candidates of this device.
 *
 * The door carries the credential of the node and nothing else: the credential of the node
 * proves that this device is this device, and the key of the installation proves that the
 * person of this device confirmed the statement. The two never travel together.
 *
 * The endpoint is the origin of the configuration of the node and nothing else, so a
 * candidate can never reach another origin. Redirects are refused, so the credential never
 * reaches another host, and the certificate of the deployment is verified against the
 * platform trust store or against the leaf the operator pinned.
 */
internal class OkHttpMemoryCandidateTransport(private val config: NodeConnectionConfig) :
    MemoryCandidateTransport {

    private val client: OkHttpClient by lazy { buildClient(config) }

    override fun submit(body: String): MemoryIngressAnswer {
        val bytes = body.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BODY_BYTES) {
            // A body that is too large is never accepted, so it is not sent again and again.
            return MemoryIngressAnswer(
                MemoryIngressOutcome.NEEDS_CONFIRMATION,
                code = "local_request_too_large",
            )
        }
        val request = Request.Builder()
            .url(candidatesUrl())
            .header("Authorization", "Bearer ${config.credential}")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Content-Type", "application/json")
            .post(bytes.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return execute(request) { status, text -> MemoryIngressResponse.classifySubmit(status, text) }
    }

    override fun receipt(intentId: String): MemoryIngressAnswer {
        val request = Request.Builder()
            .url(intentUrl(intentId))
            .header("Authorization", "Bearer ${config.credential}")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .get()
            .build()
        return execute(request) { status, text -> MemoryIngressResponse.classifyReceipt(status, text) }
    }

    override fun review(intentId: String, installationId: String): MemoryIngressAnswer {
        if (!isMemoryToken(intentId) || !isMemoryToken(installationId)) {
            // A name that is not an id of this protocol never reaches the network.
            return MemoryIngressAnswer(MemoryIngressOutcome.RETRYABLE, code = "invalid_request")
        }
        val request = Request.Builder()
            .url(reviewUrl(intentId, installationId))
            .header("Authorization", "Bearer ${config.credential}")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .get()
            .build()
        return execute(request) { status, text -> MemoryIngressResponse.classifyReview(status, text) }
    }

    override fun close() {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    /** The door of the candidates of this node. */
    private fun candidatesUrl(): HttpUrl = NodeUrls.base(config).newBuilder()
        .addPathSegment("v1")
        .addPathSegment("nodes")
        .addPathSegment(config.nodeId)
        .addPathSegment("memory")
        .addPathSegment("candidates")
        .build()

    /** The door of the receipt of one intent of this node. */
    private fun intentUrl(intentId: String): HttpUrl = candidatesUrl().newBuilder()
        .addPathSegment(intentId)
        .build()

    /** The door of the review of one intent of one installation of this node. */
    private fun reviewUrl(intentId: String, installationId: String): HttpUrl = candidatesUrl().newBuilder()
        .addPathSegment(intentId)
        .addPathSegment("review")
        .addQueryParameter("installationId", installationId)
        .build()

    /** Runs one request and reads the answer of the control plane. */
    private fun execute(
        request: Request,
        classify: (Int, String) -> MemoryIngressAnswer,
    ): MemoryIngressAnswer = try {
        client.newCall(request).execute().use { response ->
            classify(response.code, readPrefix(response))
        }
    } catch (failure: IOException) {
        // The network failed or the answer was lost. The state of the control plane is
        // unknown, so the candidate stays in the queue and is asked about again.
        MemoryIngressAnswer(MemoryIngressOutcome.RETRYABLE)
    }

    /** Reads a bounded prefix of a response body, so a huge error page cannot exhaust memory. */
    private fun readPrefix(response: Response): String {
        val body = response.body ?: return ""
        return try {
            val stream = body.byteStream()
            val buffer = ByteArray(ERROR_BODY_LIMIT)
            var read = 0
            while (read < buffer.size) {
                val count = stream.read(buffer, read, buffer.size - read)
                if (count < 0) break
                read += count
            }
            String(buffer, 0, read, Charsets.UTF_8)
        } catch (failure: IOException) {
            ""
        }
    }

    companion object {
        /** The largest body of a candidate. */
        const val MAX_BODY_BYTES = 64 * 1024

        private const val ERROR_BODY_LIMIT = 8 * 1024
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * The waits are short: a candidate that waits for a long time is a candidate that
         * blocks the queue behind it, and the queue is retried anyway.
         */
        private const val CONNECT_TIMEOUT_SECONDS = 10L
        private const val READ_TIMEOUT_SECONDS = 20L
        private const val WRITE_TIMEOUT_SECONDS = 15L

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
