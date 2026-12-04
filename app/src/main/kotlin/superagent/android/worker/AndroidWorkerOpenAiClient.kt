package superagent.android.worker

import cc.noharry.agent.model.OpenAiModelClient
import cc.noharry.agent.spi.model.ModelClient
import cc.noharry.agent.spi.model.ModelEvent
import cc.noharry.agent.spi.model.ModelRequest
import cc.noharry.agent.transport.HttpEvent
import cc.noharry.agent.transport.HttpRequest
import cc.noharry.agent.transport.HttpResponse
import cc.noharry.agent.transport.HttpTransport
import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import superagent.android.node.NodeTls

/** Uses the Runtime's provider codec with the device's explicit model and TLS policy. */
internal class AndroidWorkerOpenAiClient(route: AndroidWorkerModelRoute) : ModelClient {
    init { require(superagent.android.BuildConfig.BUILD_TYPE != "trial" || route.model == "MiniMax-M4") { "试用版只接受 MiniMax-M4" } }
    private val client = OpenAiModelClient(
        apiKeyProvider = { route.apiKey },
        model = route.model,
        baseUrl = route.baseUrl.trimEnd('/').removeSuffix("/chat/completions"),
        stream = false,
        transport = WorkerModelTransport(route.tlsFingerprint),
    )

    override fun complete(request: ModelRequest): Flow<ModelEvent> =
        client.complete(request.copy(modelRef = null))
}

private class WorkerModelTransport(fingerprint: String?) : HttpTransport {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .apply {
            if (fingerprint != null) {
                val trustManager = NodeTls.pinnedTrustManager(fingerprint)
                val sslContext = NodeTls.sslContext(trustManager)
                sslSocketFactory(sslContext.socketFactory, trustManager)
            }
        }
        .build()

    override fun stream(request: HttpRequest): Flow<HttpEvent> =
        throw UnsupportedOperationException("The Worker model uses a bounded JSON response")

    override suspend fun execute(request: HttpRequest): HttpResponse =
        suspendCancellableCoroutine { continuation ->
            val outbound = Request.Builder()
                .url(request.url)
                .method(request.method, request.body?.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .apply { request.headers.forEach { (name, value) -> header(name, value) } }
                .build()
            val call = client.newCall(outbound)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, error: IOException) {
                    continuation.resumeWithException(IOException("The configured model endpoint could not be reached", error))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use {
                            HttpResponse(it.code, it.headers.toMultimap(), readBody(it))
                        }
                    } catch (error: IOException) {
                        continuation.resumeWithException(error)
                        return
                    }
                    continuation.resume(result)
                }
            })
        }

    private fun readBody(response: Response): ByteArray {
        if (!response.isSuccessful) return ByteArray(0)
        val source = response.body?.source() ?: throw IOException("The model endpoint returned no body")
        if (source.request(MAX_RESPONSE_BYTES + 1)) throw IOException("The model response is too large")
        return source.readByteArray()
    }

    private companion object {
        const val MAX_RESPONSE_BYTES = 8L * 1024 * 1024
    }
}
