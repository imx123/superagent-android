package superagent.android.node

import java.io.IOException
import java.util.Collections
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.ResponseBody

/**
 * The wire used by the node.
 *
 * The transport is an interface so the command state machine can be exercised without a network.
 */
internal interface NodeTransport : java.io.Closeable {
    /** Opens the command stream. [lastEventId] resumes a previous stream when it is not null. */
    fun open(lastEventId: String?): NodeStream

    /** Posts one observation body under the given lease. */
    fun postObservation(connectionId: String, body: String): NodePostResult

    /**
     * Posts one terminal receipt of a worker session.
     *
     * The receipt survives the stream it was produced under, so it carries no lease of its own.
     * A transport that does not post receipts answers [NodeReceiptPostResult.RETRYABLE], so a
     * transport written before the receipts existed keeps working and never claims that a receipt
     * was accepted.
     */
    fun postWorkerTerminalReceipt(body: String): NodeReceiptPostResult = NodeReceiptPostResult.RETRYABLE

    /**
     * Exchanges the credential of a worker session at the control plane.
     *
     * The exchange uses the long lived credential of the node and carries no lease of a
     * connection and no short lived credential of its own. A transport that does not exchange
     * credentials answers a temporary failure, so a transport written before the exchange
     * existed keeps working and never claims that a credential was issued.
     */
    fun exchangeWorkerToken(body: String): NodeTokenExchangeResult =
        NodeTokenExchangeResult(NodeTokenExchangeOutcome.RETRYABLE)

    /**
     * Posts one report of a worker session.
     *
     * The report is posted with the bearer of the session it belongs to, so the control plane
     * can match it with the work of that session. A transport that does not post reports
     * answers an unknown delivery, so a transport written before the reports existed keeps
     * working and never claims that a report was taken.
     */
    fun postWorkerReport(body: String, sessionBearer: String): NodeWorkerReportResult =
        NodeWorkerReportResult(NodeWorkerReportOutcome.AMBIGUOUS)

    /**
     * Confirms the delivery of a report at the control plane.
     *
     * The confirmation carries the long lived credential of the node, because it outlives the
     * session of the report. A transport that does not confirm reports answers an unknown
     * delivery, so a report is never given up because of a transport that cannot answer.
     */
    fun confirmWorkerReport(body: String): NodeWorkerReportResult =
        NodeWorkerReportResult(NodeWorkerReportOutcome.AMBIGUOUS)

    /** Cancels the calls that are in flight. */
    fun cancel()

    override fun close() {}
}

/** Builds the transport of one session. */
internal fun interface NodeTransportFactory {
    fun create(config: NodeConnectionConfig): NodeTransport
}

/** An open command stream. */
internal interface NodeStream : java.io.Closeable {
    /** The lease this stream belongs to, taken from `X-Superagent-Connection-Id`. */
    val connectionId: String

    /** Reads the next frame, or null when the stream ended. */
    fun readFrame(): NodeFrame?

    override fun close() {}
}

/** The outcome of posting an observation. */
internal enum class NodePostResult {
    /** The control plane accepted the observation. */
    ACCEPTED,

    /** The lease is no longer current; the node has to register again. */
    STALE_LEASE,

    /** A temporary failure; the same observation may be sent again under the same lease. */
    RETRYABLE,

    /** The control plane refused the observation for a reason that will not change. */
    FATAL,
}

/** The outcome of posting a terminal receipt of a worker session. */
internal enum class NodeReceiptPostResult {
    /** The control plane accepted the receipt. The receipt can be removed from the outbox. */
    ACCEPTED,

    /**
     * A temporary failure; the same receipt may be sent again.
     *
     * The receipt stays in the outbox, so nothing is lost when the failure passes.
     */
    RETRYABLE,

    /**
     * The control plane refused the receipt for a reason that will not change.
     *
     * The receipt is moved into the dead letters of the outbox, so it stops being sent.
     */
    PERMANENT_REFUSAL,

    /**
     * The control plane refused the receipt because the receipt itself does not match the
     * contract, for example because the session was not terminal or because the identity of the
     * receipt does not follow from its values.
     *
     * The receipt is moved into the dead letters of the outbox, so it stops being sent.
     */
    INVALID_RECEIPT,

    /**
     * The credential was refused.
     *
     * The receipt stays in the outbox, because a receipt that is not sent yet can still be sent
     * once the device is enrolled again.
     */
    CREDENTIAL,
}

/**
 * The outcome of one delivery of a report of a worker session.
 *
 * The outcome tells the node what it may do with the report it holds. The outcome never carries
 * the answer of the control plane, so a failure never leaks the reason of a refusal into a log
 * line, an event or an exception.
 */
internal enum class NodeWorkerReportOutcome {
    /** The control plane took the report. */
    ACCEPTED,

    /** The control plane does not hold the report, so it may be sent again. */
    NOT_ACCEPTED,

    /**
     * The control plane refused the report for a reason that will not change.
     *
     * The report is moved into the dead letters of the outbox, so it stops being sent and is
     * never counted as a delivery.
     */
    REJECTED,

    /**
     * The delivery failed in a way that may pass.
     *
     * The state of the control plane is unknown: the request may have arrived and the answer
     * may have been lost. The report is confirmed before it is sent again, so a lost answer
     * never applies a report twice.
     */
    AMBIGUOUS,

    /**
     * The credential of the session was refused.
     *
     * The report stays in the outbox, because a session that is enrolled again can still
     * report.
     */
    CREDENTIAL,
}

/** The result of one delivery of a report of a worker session. */
internal class NodeWorkerReportResult(val outcome: NodeWorkerReportOutcome)

/** Why a stream could not be opened. */
internal enum class NodeFailureReason {
    /** The credential was refused. */
    CREDENTIAL,

    /** The endpoint or the node identity was refused. */
    CONFIGURATION,
    TRUST,

    /** The control plane answered something this client cannot use. */
    PROTOCOL,

    /** The network failed. */
    NETWORK,
}

/** A failure while opening the command stream. */
internal class NodeTransportException(
    val reason: NodeFailureReason,
    /** The cursor the control plane asked to resume from, when it supplied one. */
    val resumeFrom: String? = null,
) : IOException("The node command stream could not be opened")

/** Builds the URLs of the control plane. */
internal object NodeUrls {
    const val CONNECTION_ID_HEADER = "X-Superagent-Connection-Id"

    fun commands(config: NodeConnectionConfig): HttpUrl = base(config).newBuilder()
        .addPathSegment("v1")
        .addPathSegment("nodes")
        .addPathSegment(config.nodeId)
        .addPathSegment("commands")
        .build()

    fun observations(config: NodeConnectionConfig): HttpUrl = base(config).newBuilder()
        .addPathSegment("v1")
        .addPathSegment("nodes")
        .addPathSegment(config.nodeId)
        .addPathSegment("observations")
        .build()

    /**
     * The endpoint of the receipts of the terminal sessions of the workers.
     *
     * The endpoint is the same for every node of a deployment and the body of a receipt names the
     * node it belongs to, so there is no node id in the path. A receipt outlives the stream it
     * was produced under, so it is posted to the origin of the deployment and never to a url
     * that carries the identity of a connection.
     */
    fun receipts(config: NodeConnectionConfig): HttpUrl = base(config).newBuilder()
        .addPathSegment("v1")
        .addPathSegment("nodes")
        .addPathSegment("receipts")
        .build()

    /**
     * The endpoint of the exchange of the credentials of the workers.
     *
     * The endpoint is the same origin as the commands and the receipts of the node, so a
     * credential never leaves the deployment of the node. The path names no node, because the
     * body of the request names the node it belongs to.
     */
    fun tokenExchange(config: NodeConnectionConfig): HttpUrl = base(config).newBuilder()
        .addPathSegment("v1")
        .addPathSegment("nodes")
        .addPathSegment("token")
        .addPathSegment("exchange")
        .build()

    /**
     * The endpoint of the reports of the worker sessions.
     *
     * The endpoint is the same origin as the commands and the receipts of the node, so a report
     * never leaves the deployment of the node. The path names no node, because the body of the
     * request names the work it belongs to.
     */
    fun workerReport(config: NodeConnectionConfig): HttpUrl = base(config).newBuilder()
        .addPathSegment("v1")
        .addPathSegment("tools")
        .addPathSegment("worker")
        .addPathSegment("report")
        .build()

    /**
     * The endpoint of the confirmation of a report.
     *
     * The endpoint is the same origin as the reports themselves, so a confirmation never
     * leaves the deployment of the node. The path names no node, because the body of the
     * request names the node it belongs to.
     */
    fun workerReportConfirm(config: NodeConnectionConfig): HttpUrl = base(config).newBuilder()
        .addPathSegment("v1")
        .addPathSegment("nodes")
        .addPathSegment("reports")
        .addPathSegment("confirm")
        .build()

    /** The endpoint must be an HTTPS origin without embedded credentials. */
    fun base(config: NodeConnectionConfig): HttpUrl {
        val parsed = config.endpoint.trim().toHttpUrlOrNull()
            ?: throw IllegalArgumentException("The endpoint is not a valid URL")
        require(parsed.isHttps) { "The endpoint must use HTTPS" }
        require(parsed.username.isEmpty() && parsed.password.isEmpty()) {
            "The endpoint must not carry credentials"
        }
        require(parsed.query == null && parsed.fragment == null) {
            "The endpoint must not carry a query or a fragment"
        }
        require(parsed.pathSegments.size == 1 && parsed.pathSegments[0].isEmpty()) {
            "The endpoint must be an origin without a path"
        }
        return parsed
    }
}

/**
 * Reads the answer of the control plane to a receipt.
 *
 * The reading is a pure function of the status and the body of the answer, so it can be checked
 * without a network and without a control plane.
 *
 * Only the statuses and the codes the control plane names are read as a refusal that will not
 * change. Everything else stays a temporary failure, because a receipt that is sent again can
 * still be accepted, while a receipt that is given up on is lost for good.
 */
internal object NodeReceiptResponse {
    fun classify(status: Int, body: String): NodeReceiptPostResult {
        if (status == 401) return NodeReceiptPostResult.CREDENTIAL
        val root = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject
            ?: return NodeReceiptPostResult.RETRYABLE
        if (status == 200) {
            return if (root.flag("accepted") == true && root.flag("applied") != null) {
                NodeReceiptPostResult.ACCEPTED
            } else {
                NodeReceiptPostResult.RETRYABLE
            }
        }
        val code = (root["code"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return when {
            status == 400 && code == "NOT_TERMINAL" -> NodeReceiptPostResult.INVALID_RECEIPT
            status == 403 && code == "PERMISSION_REVOKED" -> NodeReceiptPostResult.PERMANENT_REFUSAL
            status == 404 && code == "TARGET_NOT_FOUND" -> NodeReceiptPostResult.PERMANENT_REFUSAL
            status == 409 && (code == "STALE_GENERATION" || code == "PAYLOAD_CONFLICT") ->
                NodeReceiptPostResult.PERMANENT_REFUSAL
            else -> NodeReceiptPostResult.RETRYABLE
        }
    }

    private fun JsonObject.flag(name: String): Boolean? =
        (this[name] as? JsonPrimitive)?.takeUnless { it.isString }?.content?.toBooleanStrictOrNull()
}

/**
 * Reads the answer of the control plane to a report.
 *
 * The reading is a pure function of the status and the body of the answer, so it can be checked
 * without a network and without a control plane.
 *
 * A report is only a delivery when the control plane answers with the ticket of the work. An
 * answer that carries no ticket is an unknown delivery, because the control plane may have
 * taken the report and lost the answer on the way back.
 *
 * A refusal of the control plane never changes, so a report that was refused for good is never
 * sent again. The credential of a session is the one thing that may change, so a refused
 * credential keeps the report in the outbox.
 */
internal object NodeWorkerReportResponse {

    /** The result of the answer of the control plane to a report. */
    fun classifyReport(status: Int, body: String): NodeWorkerReportResult = when {
        status == 200 -> if (carriesTicket(body)) {
            NodeWorkerReportResult(NodeWorkerReportOutcome.ACCEPTED)
        } else {
            NodeWorkerReportResult(NodeWorkerReportOutcome.AMBIGUOUS)
        }
        status == 401 -> NodeWorkerReportResult(NodeWorkerReportOutcome.CREDENTIAL)
        status == 408 || status == 429 || status >= 500 ->
            NodeWorkerReportResult(NodeWorkerReportOutcome.AMBIGUOUS)
        status in 400..499 -> NodeWorkerReportResult(NodeWorkerReportOutcome.REJECTED)
        else -> NodeWorkerReportResult(NodeWorkerReportOutcome.AMBIGUOUS)
    }

    /** The result of the answer of the control plane to a confirmation. */
    fun classifyConfirm(status: Int, body: String): NodeWorkerReportResult = when {
        status == 200 -> when (acceptance(body)) {
            true -> NodeWorkerReportResult(NodeWorkerReportOutcome.ACCEPTED)
            false -> NodeWorkerReportResult(NodeWorkerReportOutcome.NOT_ACCEPTED)
            null -> NodeWorkerReportResult(NodeWorkerReportOutcome.AMBIGUOUS)
        }
        status == 401 -> NodeWorkerReportResult(NodeWorkerReportOutcome.CREDENTIAL)
        status == 408 || status == 429 || status >= 500 ->
            NodeWorkerReportResult(NodeWorkerReportOutcome.AMBIGUOUS)
        status in 400..499 -> NodeWorkerReportResult(NodeWorkerReportOutcome.REJECTED)
        else -> NodeWorkerReportResult(NodeWorkerReportOutcome.AMBIGUOUS)
    }

    /** True when the answer carries the ticket of the control plane. */
    private fun carriesTicket(body: String): Boolean {
        val root = root(body) ?: return false
        return root["ticket"] is JsonObject
    }

    /** The acceptance of a confirmation, or null when the answer does not carry one. */
    private fun acceptance(body: String): Boolean? {
        val root = root(body) ?: return null
        val value = root["accepted"] as? JsonPrimitive ?: return null
        if (value.isString) return null
        return value.content.toBooleanStrictOrNull()
    }

    /** The body of an answer, when it is an object. */
    private fun root(body: String): JsonObject? =
        runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
}

/**
 * The HTTPS transport of the node.
 *
 * The connection uses the default network of the device, so the traffic travels over the tunnel
 * the node is expected to use. No socket is bound to a physical network, which would take the
 * traffic around the tunnel. Redirects are refused, so a credential never reaches another origin,
 * and TLS is verified against the platform trust store unless the operator pinned the leaf
 * certificate of the deployment.
 */
internal class OkHttpNodeTransport(private val config: NodeConnectionConfig) : NodeTransport {
    private val client: OkHttpClient by lazy { buildClient(config) }
    private val calls: MutableSet<Call> = Collections.synchronizedSet(mutableSetOf())

    override fun open(lastEventId: String?): NodeStream {
        val request = Request.Builder()
            .url(NodeUrls.commands(config))
            .header("Authorization", "Bearer ${config.credential}")
            .header("Accept", "text/event-stream")
            .header("Cache-Control", "no-store")
            .apply { if (!lastEventId.isNullOrEmpty()) header("Last-Event-ID", lastEventId) }
            .get()
            .build()
        val call = client.newCall(request)
        calls.add(call)
        val response = try {
            call.execute()
        } catch (failure: IOException) {
            calls.remove(call)
            throw NodeTransportException(if (NodeTls.trustFailure(failure)) NodeFailureReason.TRUST else NodeFailureReason.NETWORK)
        }
        if (!response.isSuccessful) {
            val body = readPrefix(response)
            response.close()
            calls.remove(call)
            throw classify(response.code, body)
        }
        val connectionId = response.header(NodeUrls.CONNECTION_ID_HEADER)?.trim()
        val body = response.body
        if (connectionId.isNullOrEmpty() || body == null) {
            response.close()
            calls.remove(call)
            throw NodeTransportException(NodeFailureReason.PROTOCOL)
        }
        return HttpNodeStream(response, body, connectionId) { calls.remove(call) }
    }

    override fun postObservation(connectionId: String, body: String): NodePostResult {
        val request = Request.Builder()
            .url(NodeUrls.observations(config))
            .header("Authorization", "Bearer ${config.credential}")
            .header(NodeUrls.CONNECTION_ID_HEADER, connectionId)
            .header("Content-Type", "application/json")
            .post(body.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val call = client.newCall(request)
        calls.add(call)
        val response = try {
            call.execute()
        } catch (failure: IOException) {
            calls.remove(call)
            return NodePostResult.RETRYABLE
        }
        calls.remove(call)
        response.use {
            return when {
                it.code == 204 || it.code == 200 -> NodePostResult.ACCEPTED
                it.code == 409 -> {
                    // A conflicting observation is not a lease revocation. Never tear down a healthy stream for it.
                    val obj=runCatching{Json.parseToJsonElement(readPrefix(it)) as? JsonObject}.getOrNull()
                    if((obj?.get("code") as? JsonPrimitive)?.content=="STALE_CONNECTION")NodePostResult.STALE_LEASE else NodePostResult.FATAL
                }
                it.code == 401 || it.code == 403 -> NodePostResult.FATAL
                it.code == 408 || it.code == 429 || it.code >= 500 -> NodePostResult.RETRYABLE
                else -> NodePostResult.FATAL
            }
        }
    }

    /**
     * Posts one terminal receipt of a worker session.
     *
     * The receipt is posted to the origin of the deployment with the credential of the device,
     * because a receipt outlives the stream it was produced under: the stream may already be
     * expired or replaced, so no lease of a connection is sent with it. The endpoint is the one
     * of the configuration and nothing else, so the receipt cannot be posted to another origin,
     * and the body is bounded, so a broken caller cannot send an endless body.
     */
    override fun postWorkerTerminalReceipt(body: String): NodeReceiptPostResult {
        val bytes = body.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_RECEIPT_BODY_BYTES) {
            // A body that is too large is never accepted, so it is refused as an invalid receipt
            // instead of being sent again for ever.
            return NodeReceiptPostResult.INVALID_RECEIPT
        }
        val request = Request.Builder()
            .url(NodeUrls.receipts(config))
            .header("Authorization", "Bearer ${config.credential}")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Content-Type", "application/json")
            .post(bytes.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val call = client.newCall(request)
        calls.add(call)
        return try {
            call.execute().use { response ->
                NodeReceiptResponse.classify(response.code, readPrefix(response))
            }
        } catch (failure: IOException) {
            NodeReceiptPostResult.RETRYABLE
        } finally {
            calls.remove(call)
        }
    }

    /**
     * Posts one report of a worker session.
     *
     * The report carries the bearer of the session it belongs to, so the control plane can
     * match it with the work of that session. The endpoint is the one of the configuration and
     * nothing else, so the report cannot be posted to another origin, and the body is bounded,
     * so a broken caller cannot send an endless body.
     */
    override fun postWorkerReport(body: String, sessionBearer: String): NodeWorkerReportResult {
        val bytes = body.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_REPORT_BODY_BYTES) {
            // A body that is too large is never accepted, so it is refused instead of being
            // sent again for ever.
            return NodeWorkerReportResult(NodeWorkerReportOutcome.REJECTED)
        }
        val request = Request.Builder()
            .url(NodeUrls.workerReport(config))
            .header("Authorization", "Bearer $sessionBearer")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Content-Type", "application/json")
            .post(bytes.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val call = client.newCall(request)
        calls.add(call)
        return try {
            call.execute().use { response ->
                NodeWorkerReportResponse.classifyReport(response.code, readPrefix(response))
            }
        } catch (failure: IOException) {
            // The state of the control plane is unknown, so the report is confirmed before it
            // is sent again.
            NodeWorkerReportResult(NodeWorkerReportOutcome.AMBIGUOUS)
        } finally {
            calls.remove(call)
        }
    }

    /**
     * Confirms the delivery of a report at the control plane.
     *
     * The confirmation carries the long lived credential of the node, because it outlives the
     * session of the report. The endpoint is the one of the configuration, so the confirmation
     * cannot reach another origin, and the body is bounded, so a broken caller cannot send an
     * endless body.
     */
    override fun confirmWorkerReport(body: String): NodeWorkerReportResult {
        val bytes = body.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_REPORT_BODY_BYTES) {
            return NodeWorkerReportResult(NodeWorkerReportOutcome.REJECTED)
        }
        val request = Request.Builder()
            .url(NodeUrls.workerReportConfirm(config))
            .header("Authorization", "Bearer ${config.credential}")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Content-Type", "application/json")
            .post(bytes.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val call = client.newCall(request)
        calls.add(call)
        return try {
            call.execute().use { response ->
                NodeWorkerReportResponse.classifyConfirm(response.code, readPrefix(response))
            }
        } catch (failure: IOException) {
            NodeWorkerReportResult(NodeWorkerReportOutcome.AMBIGUOUS)
        } finally {
            calls.remove(call)
        }
    }

    /**
     * Exchanges the credential of a worker session at the control plane.
     *
     * The request carries the long lived credential of the node and nothing else that could
     * identify a connection: no lease of the command stream and no short lived credential of a
     * session. The endpoint is the one of the configuration, so the request cannot reach
     * another origin, and the body is bounded, so a broken caller cannot send an endless body.
     *
     * The answer of the control plane is classified by its status only. The text of a refusal is
     * never read into a message, so a failure never carries the reason of the refusal out of
     * this class.
     */
    override fun exchangeWorkerToken(body: String): NodeTokenExchangeResult {
        val bytes = body.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_EXCHANGE_BODY_BYTES) {
            // A body that is too large is never accepted, so it is refused instead of being
            // sent again for ever.
            return NodeTokenExchangeResult(NodeTokenExchangeOutcome.REFUSED)
        }
        val request = Request.Builder()
            .url(NodeUrls.tokenExchange(config))
            .header("Authorization", "Bearer ${config.credential}")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Content-Type", "application/json")
            .post(bytes.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        val call = client.newCall(request)
        calls.add(call)
        return try {
            call.execute().use { response ->
                NodeTokenExchangeResponse.classify(response.code, readPrefix(response))
            }
        } catch (failure: IOException) {
            NodeTokenExchangeResult(NodeTokenExchangeOutcome.RETRYABLE)
        } finally {
            calls.remove(call)
        }
    }

    override fun cancel() {
        val inFlight = synchronized(calls) { calls.toList() }
        inFlight.forEach { it.cancel() }
    }

    override fun close() {
        cancel()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
    }

    private fun classify(code: Int, body: String): NodeTransportException = when {
        code == 401 || code == 403 -> NodeTransportException(NodeFailureReason.CREDENTIAL)
        code == 409 && NodeCursorError.isCursorGap(body) -> {
            val resume = NodeCursorError.resumeFrom(body)
            if (resume.isNullOrBlank()) {
                NodeTransportException(NodeFailureReason.PROTOCOL)
            } else {
                NodeTransportException(NodeFailureReason.PROTOCOL, resumeFrom = resume)
            }
        }
        code == 400 || code == 404 || code == 405 || code == 410 || code == 422 ->
            NodeTransportException(NodeFailureReason.CONFIGURATION)
        code == 409 -> NodeTransportException(NodeFailureReason.PROTOCOL)
        else -> NodeTransportException(NodeFailureReason.NETWORK)
    }

    companion object {
        private const val ERROR_BODY_LIMIT = 8 * 1024
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        /**
         * The largest body of a receipt.
         *
         * A receipt carries a fixed set of short values, so a body that is larger than this is
         * not a receipt of the contract and is refused before it is sent.
         */
        const val MAX_RECEIPT_BODY_BYTES = 64 * 1024

        /**
         * The largest body of an exchange of a credential.
         *
         * A request of the exchange names a fixed set of short values, so a body that is larger
         * than this is not a request of the contract and is refused before it is sent.
         */
        const val MAX_EXCHANGE_BODY_BYTES = 64 * 1024

        /**
         * The largest body of a report of a worker session.
         *
         * A report carries a fixed set of short values and a bounded summary, so a body that
         * is larger than this is not a report of the contract and is refused before it is sent.
         */
        const val MAX_REPORT_BODY_BYTES = 64 * 1024

        /**
         * The read timeout bounds a half open connection.
         *
         * The control plane pushes work to the node, so a stream that stays silent for this long
         * is treated as broken and the node reconnects instead of waiting forever.
         */
        const val READ_TIMEOUT_SECONDS = 90L
        private const val CONNECT_TIMEOUT_SECONDS = 15L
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
    }
}

/** Reads server sent events out of an HTTP response. */
private class HttpNodeStream(
    private val response: Response,
    body: ResponseBody,
    override val connectionId: String,
    private val onClose: () -> Unit,
) : NodeStream {
    private val reader = body.charStream().buffered()
    private val parser = NodeFrameReader()

    override fun readFrame(): NodeFrame? {
        while (true) {
            val line = reader.readLine() ?: return null
            val frame = parser.accept(line) ?: continue
            return frame
        }
    }

    override fun close() {
        try {
            reader.close()
        } catch (failure: IOException) {
            // The stream is being dropped; the caller already knows the connection is gone.
        }
        response.close()
        onClose()
    }
}
