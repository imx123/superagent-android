package superagent.android.debug.acceptance

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import superagent.android.node.NodeTls

/**
 * The client of the status of an acceptance run.
 *
 * The status is read from the origin of the node, under the fixed path `/acceptance/v1/status`.
 * The request carries the bearer of the node and the id of the run in the header
 * `X-Superagent-Acceptance-Run`, so the host can tell the runs apart. Nothing else is sent and
 * nothing else is asked for: the client never posts, never follows a redirect and never reads
 * a second url.
 *
 * The transport is the pinned one of the node: the leaf certificate of the host has to match
 * the fingerprint of the pairing code, the validity of the certificate is checked and the
 * hostname is still verified by the HTTP stack. The certificate is never trusted blindly, the
 * trust store of the platform is not used for this connection and the global TLS settings of the
 * app are not touched. A host that shows another certificate ends the run at once.
 */
internal class AcceptanceStatusClient(
    /** The origin of the node, `https://<tailnet ipv4>:<port>`. */
    private val endpoint: String,
    /** The SHA-256 fingerprint of the leaf certificate of the host. */
    private val fingerprint: String,
    /** The bearer of the node. */
    private val credential: String,
    /** The id of the run. */
    private val runId: String,
) : AutoCloseable {

    private val url: HttpUrl = buildUrl(endpoint)

    private val client: OkHttpClient = buildClient(fingerprint)
    private val cancelled = AtomicBoolean()
    private val activeCall = AtomicReference<Call?>()

    /**
     * Reads the status of the run.
     *
     * A refusal that may pass later carries the retryable mark, so the runner waits and asks
     * again. A refusal that cannot pass, for example a certificate that does not match the
     * fingerprint, ends the run.
     */
    fun fetch(): AcceptanceStatus {
        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $credential")
            .header(ACCEPTANCE_RUN_HEADER, runId)
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .get()
            .build()
        val call = client.newCall(request)
        activeCall.set(call)
        if (cancelled.get()) call.cancel()
        return try {
            call.execute().use { response -> readResponse(response) }
        } catch (failure: SSLException) {
            // The handshake did not get through the pinned leaf certificate.
            throw AcceptanceError(
                "tls_pin_mismatch",
                "与主机的 TLS 握手失败：证书和验收码里的指纹不符，或者证书本身已经无效。",
            )
        } catch (failure: IOException) {
            throw AcceptanceError(
                "network_error",
                "连不上主机（${failure.javaClass.simpleName}），正在重试。",
                retryable = true,
            )
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    fun cancel() {
        cancelled.set(true)
        activeCall.get()?.cancel()
    }

    override fun close() {
        cancel()
        try {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        } catch (failure: Exception) {
            // The client is gone either way.
        }
    }

    // --------------------------------------------------------------- inner

    private fun readResponse(response: Response): AcceptanceStatus {
        when {
            response.code == 401 || response.code == 403 -> throw AcceptanceError(
                "credential_rejected",
                "主机拒绝了节点凭据（HTTP ${response.code}）。",
            )
            response.code == 404 || response.code == 405 -> throw AcceptanceError(
                "status_endpoint_missing",
                "主机没有验收状态接口（HTTP ${response.code}）。",
            )
            response.code >= 500 -> throw AcceptanceError(
                "host_error",
                "主机返回 HTTP ${response.code}，正在重试。",
                retryable = true,
            )
            !response.isSuccessful -> throw AcceptanceError(
                "host_error",
                "主机返回 HTTP ${response.code}。",
            )
        }
        val body = response.body
            ?: throw AcceptanceError("protocol_violation", "主机没有返回内容。")
        val text = readBounded(body)
            ?: throw AcceptanceError("protocol_violation", "主机返回的内容太大了。")
        return AcceptanceStatusProtocol.parse(text, runId)
    }

    /** Reads the body of an answer, refusing a body that is larger than the contract allows. */
    private fun readBounded(body: ResponseBody): String? {
        val source = body.source()
        if (source.request(AcceptanceStatusProtocol.MAX_BODY_BYTES + 1L)) return null
        return source.readUtf8()
    }

    /**
     * Builds the url of the status.
     *
     * The path is built from fixed segments on the origin of the node, so the request can only
     * reach the status of this deployment.
     */
    private fun buildUrl(endpoint: String): HttpUrl {
        val base = endpoint.trim().toHttpUrlOrNull()
            ?: throw AcceptanceError("bad_endpoint", "端点不是一个合法的 HTTPS 地址。")
        if (!base.isHttps) {
            throw AcceptanceError("bad_endpoint", "端点必须使用 https。")
        }
        return base.newBuilder()
            .addPathSegment("acceptance")
            .addPathSegment("v1")
            .addPathSegment("status")
            .build()
    }

    /**
     * Builds the client of the status.
     *
     * The trust manager is the pinned one of the node, so the certificate of the host has to be
     * exactly the certificate of the pairing code. The timeouts are short, because the run
     * polls the host and a host that hangs must not hold the run for ever.
     */
    private fun buildClient(fingerprint: String): OkHttpClient {
        val trustManager = try {
            NodeTls.pinnedTrustManager(fingerprint)
        } catch (failure: IllegalArgumentException) {
            throw AcceptanceError("bad_fingerprint", "证书指纹不是合法的 SHA-256 值。")
        }
        val context = NodeTls.sslContext(trustManager)
        return OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(false)
            .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            .sslSocketFactory(context.socketFactory, trustManager)
            .build()
    }

    companion object {
        /** The header that names the run of a request. */
        const val ACCEPTANCE_RUN_HEADER = "X-Superagent-Acceptance-Run"

        private const val CONNECT_TIMEOUT_SECONDS = 15L
        private const val READ_TIMEOUT_SECONDS = 30L
        private const val CALL_TIMEOUT_SECONDS = 45L
    }
}
