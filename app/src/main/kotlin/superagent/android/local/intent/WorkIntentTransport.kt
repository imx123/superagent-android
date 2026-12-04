package superagent.android.local.intent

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
 * What the control plane answered to one intent.
 *
 * The outcome is what this device may do with the intent it sent. It never carries the words and
 * never the answer of the control plane itself, so a failure never leaks the reason of a refusal
 * into a log line, an event or an exception.
 */
internal enum class WorkIntentOutcome {
    /** The control plane holds the intent and told how far it got. */
    ACCEPTED,

    /** The control plane does not hold this intent, so it was never taken. */
    NOT_FOUND,

    /** The answer was lost or the control plane is busy; the same intent may be sent again. */
    RETRYABLE,

    /** The credential of the node was refused. The intent stays in the queue. */
    CREDENTIAL_REFUSED,

    /** The control plane refused the intent for good; the person has to confirm it again. */
    NEEDS_CONFIRMATION,
}

/**
 * The answer of the control plane to one intent.
 *
 * The answer carries how far the intent got and nothing else: never the words, never a Ticket
 * that does not exist, never a state this device would have to guess.
 */
internal data class WorkIntentAnswer(
    val outcome: WorkIntentOutcome,
    /** How far it got: `pending`, `dispatched`, `failed`, `unconfirmed` or `unknown`. */
    val dispatch: String = "",
    /** Which way it went: `fast`, `model` or `unknown`. */
    val path: String = "",
    /** The durable state word of the control plane, or `unknown`. */
    val queue: String = "",
    /** The Ticket the control plane's own rules created or addressed, when there really is one. */
    val ticketId: String = "",
    /** The name of the refusal of the control plane, when there was one. */
    val code: String = "",
    /** Whether the answer came from the ledger of the control plane instead of a fresh acceptance. */
    val replayed: Boolean = false,
)

/**
 * Reads the answer of the control plane to an intent.
 *
 * The reading is a pure function of the status and the body of the answer, so it can be checked
 * without a network and without a control plane.
 *
 * **The name of the refusal decides, and the status only decides when there is no name.** The
 * control plane answers a refusal with the name of the refusal, and the status alone is ambiguous:
 * a 404 is a node the control plane does not know, a key it does not know, an intent it does not
 * hold and a door that is not there. The name is the more precise fact, so it is read first and
 * the status is only the fallback for the answers that carry no name.
 */
internal object WorkIntentResponse {

    /** The names of the refusals that end an intent: the person has to confirm it again under a new UUID. */
    private val NEEDS_CONFIRMATION = setOf(
        "intent_conflict",
        "key_revoked",
        "installation_retired",
        "signature_invalid",
        "invalid_request",
    )

    /**
     * The names of the refusals that may pass.
     *
     * `key_unknown` is one of them: it says that the control plane does not hold the key of this
     * installation **yet**. The operator registers the key of an installation after the app has
     * shown the material of it, so an intent that is made before that registration waits for it.
     * Throwing the words of the person away would not help: the next intent would be signed by
     * the very same key and would be refused in the very same way.
     */
    private val RETRYABLE = setOf(
        "key_unknown",
        "node_unknown",
        "node_not_android",
        "router_refused",
        "router_failed",
        "internal_error",
    )

    /** The answer of the control plane to an intent that was sent. */
    fun classifySubmit(status: Int, body: String): WorkIntentAnswer {
        val code = codeOf(body)
        if (code.isNotEmpty()) {
            val outcome = outcomeOf(code)
            if (outcome != null) return WorkIntentAnswer(outcome, code = code)
        }
        return when {
            status == 200 || status == 201 -> receiptOf(body, WorkIntentOutcome.RETRYABLE)
            status == 401 || status == 403 -> WorkIntentAnswer(WorkIntentOutcome.CREDENTIAL_REFUSED)
            // A conflict without a name is not a fact about the words of the person: nothing is thrown away, and the
            // next round asks for the receipt of the intent first.
            status == 400 -> WorkIntentAnswer(WorkIntentOutcome.NEEDS_CONFIRMATION)
            else -> WorkIntentAnswer(WorkIntentOutcome.RETRYABLE)
        }
    }

    /** The answer of the control plane to a question about one intent. */
    fun classifyReceipt(status: Int, body: String): WorkIntentAnswer {
        val code = codeOf(body)
        if (code.isNotEmpty()) {
            val outcome = outcomeOf(code)
            if (outcome != null) return WorkIntentAnswer(outcome, code = code)
        }
        return when {
            status == 200 -> receiptOf(body, WorkIntentOutcome.RETRYABLE)
            status == 404 -> WorkIntentAnswer(WorkIntentOutcome.NOT_FOUND)
            status == 401 || status == 403 -> WorkIntentAnswer(WorkIntentOutcome.CREDENTIAL_REFUSED)
            else -> WorkIntentAnswer(WorkIntentOutcome.RETRYABLE)
        }
    }

    /** The outcome of a named refusal, or null when the name is not one of this protocol. */
    private fun outcomeOf(code: String): WorkIntentOutcome? = when {
        code == "intent_not_found" -> WorkIntentOutcome.NOT_FOUND
        code in NEEDS_CONFIRMATION -> WorkIntentOutcome.NEEDS_CONFIRMATION
        code in RETRYABLE -> WorkIntentOutcome.RETRYABLE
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
    private fun receiptOf(body: String, fallback: WorkIntentOutcome): WorkIntentAnswer {
        val root = root(body) ?: return WorkIntentAnswer(fallback)
        val accepted = (root["accepted"] as? JsonPrimitive)?.takeUnless { it.isString }?.content
            ?.toBooleanStrictOrNull()
        val intentId = (root["intentId"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        if (accepted != true || intentId.isNullOrEmpty()) return WorkIntentAnswer(fallback)
        return WorkIntentAnswer(
            outcome = WorkIntentOutcome.ACCEPTED,
            // A receipt that does not say how far the intent got is not a receipt this device may round to a nicer
            // word: the state is unknown, and it is shown as unknown.
            dispatch = root.text("dispatch") ?: "unknown",
            path = root.text("path") ?: "unknown",
            queue = root.text("queue") ?: "unknown",
            ticketId = root.text("ticketId").orEmpty(),
            replayed = (root["replayed"] as? JsonPrimitive)?.takeUnless { it.isString }?.content
                ?.toBooleanStrictOrNull() ?: false,
        )
    }

    /** The body of an answer, when it is an object. */
    private fun root(body: String): JsonObject? =
        runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()

    /** The text of a field, or null when the field is not a text. */
    private fun JsonObject.text(name: String): String? {
        val element = this[name] as? JsonPrimitive ?: return null
        if (!element.isString) return null
        return element.content
    }
}

/**
 * The door a device hands its intents through.
 *
 * The transport is an interface, so the queue and the recovery of it can be exercised without a
 * network and without a control plane.
 */
internal interface WorkIntentTransport : java.io.Closeable {
    /** Sends one intent and returns the answer of the control plane. */
    fun submit(body: String): WorkIntentAnswer

    /** Asks for the receipt of one intent and returns the answer of the control plane. */
    fun receipt(intentId: String): WorkIntentAnswer

    override fun close() {}
}

/**
 * The HTTPS door of the intents of this device.
 *
 * The door carries the credential of the node and nothing else: the credential of the node proves
 * that this device is this device, and the key of the installation proves that the person of this
 * device confirmed these words. The two never travel together.
 *
 * The endpoint is the origin of the configuration of the node and nothing else, so an intent can
 * never reach another origin. Redirects are refused, so the credential never reaches another
 * host, and the certificate of the deployment is verified against the platform trust store or
 * against the leaf the operator pinned.
 */
internal class OkHttpWorkIntentTransport(private val config: NodeConnectionConfig) : WorkIntentTransport {

    private val client: OkHttpClient by lazy { buildClient(config) }

    override fun submit(body: String): WorkIntentAnswer {
        val bytes = body.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BODY_BYTES) {
            // A body that is too large is never accepted, so it is not sent again and again.
            return WorkIntentAnswer(WorkIntentOutcome.NEEDS_CONFIRMATION, code = "local_request_too_large")
        }
        val request = Request.Builder()
            .url(intentsUrl())
            .header("Authorization", "Bearer ${config.credential}")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Content-Type", "application/json")
            .post(bytes.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return execute(request) { status, text -> WorkIntentResponse.classifySubmit(status, text) }
    }

    override fun receipt(intentId: String): WorkIntentAnswer {
        val request = Request.Builder()
            .url(intentUrl(intentId))
            .header("Authorization", "Bearer ${config.credential}")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .get()
            .build()
        return execute(request) { status, text -> WorkIntentResponse.classifyReceipt(status, text) }
    }

    override fun close() {
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    /** The door of the intents of this node. */
    private fun intentsUrl(): HttpUrl = NodeUrls.base(config).newBuilder()
        .addPathSegment("v1")
        .addPathSegment("nodes")
        .addPathSegment(config.nodeId)
        .addPathSegment("work-intents")
        .build()

    /** The door of the receipt of one intent of this node. */
    private fun intentUrl(intentId: String): HttpUrl = intentsUrl().newBuilder()
        .addPathSegment(intentId)
        .build()

    /** Runs one request and reads the answer of the control plane. */
    private fun execute(
        request: Request,
        classify: (Int, String) -> WorkIntentAnswer,
    ): WorkIntentAnswer = try {
        client.newCall(request).execute().use { response ->
            classify(response.code, readPrefix(response))
        }
    } catch (failure: IOException) {
        // The network failed or the answer was lost. The state of the control plane is unknown, so
        // the intent stays in the queue and is asked about again.
        WorkIntentAnswer(WorkIntentOutcome.RETRYABLE)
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
        /** The largest body of an intent. */
        const val MAX_BODY_BYTES = 64 * 1024

        private const val ERROR_BODY_LIMIT = 8 * 1024
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * The waits are short: an intent that waits for a long time is an intent that blocks the
         * queue behind it, and the queue is retried anyway.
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
