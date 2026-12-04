package superagent.android.phone

import android.util.Base64
import kotlinx.serialization.json.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit
import superagent.android.memory.candidate.MemoryInstallation
import superagent.android.memory.candidate.MemoryStatementCanonical
import superagent.android.memory.candidate.MemoryStatementSigner
import superagent.android.node.*

internal fun JsonObject.string(k:String):String = (get(k) as? JsonPrimitive)?.contentOrNull.orEmpty()
internal object PhoneCanonical {
    fun input(node:String,install:String,key:String,id:String,action:String,at:Long,payload:String):String {
        val q = MemoryStatementCanonical::jsonString
        return listOf("1",q("superagent.phone-task.v1"),q(node),q(install),q(key),q(id),q(action),at.toString(),q(payload)).joinToString(",", "[", "]")
    }
}
/** No console credential, redirect, network retry or HTTP exception text may leave this client. */
internal class PhoneTrialWire(private val enrollment: NodeEnrollment):java.io.Closeable {
    private val config=NodeConnectionConfig(enrollment.endpoint,enrollment.nodeId,enrollment.credential,enrollment.tlsFingerprint)
    private val client=OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(20,TimeUnit.SECONDS).apply {
            config.tlsFingerprint?.takeIf { it.isNotBlank() }?.let {
                val tm=NodeTls.pinnedTrustManager(it);sslSocketFactory(NodeTls.sslContext(tm).socketFactory,tm)
            }
        }.build()
    fun policy():String {
        val target=exchange("policy",null).string("target")
        val arr=Json.parseToJsonElement(target).jsonArray
        require(arr.size==5 && arr[0].jsonPrimitive.content.trimEnd('/')==enrollment.endpoint.trimEnd('/') &&
            arr[2].jsonPrimitive.content=="MiniMax-M4" && arr[1].jsonPrimitive.content.startsWith("https://")) { "recipient_changed" }
        return target
    }
    fun call(install:MemoryInstallation,id:String,action:String,at:Long,payload:JsonObject):JsonObject {
        val signer=MemoryStatementSigner()
        require(install.keyId==signer.keyId()) { "key_changed" }
        val data=payload.toString()
        val sig=signer.sign(PhoneCanonical.input(config.nodeId,install.installationId,install.keyId,id,action,at,data))
        return exchange("request",buildJsonObject {
            put("installation",install.installationId);put("key",install.keyId);put("id",id);put("action",action);put("at",at);put("payload",data)
            put("signature",Base64.encodeToString(sig,Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING))
        }.toString()).also { require(it.string("id")==id) { "wrong_task" } }
    }
    private fun exchange(path:String,body:String?):JsonObject {
        val url=NodeUrls.base(config).newBuilder().addPathSegment("v1").addPathSegment("nodes").addPathSegment(config.nodeId)
            .addPathSegment("phone-tasks").addPathSegment(path).build()
        require(url.isHttps)
        val req=Request.Builder().url(url).header("Authorization","Bearer "+config.credential).header("Cache-Control","no-store").apply {
            if(body!=null) post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
        }.build()
        client.newCall(req).execute().use {
            val text=it.peekBody(65_537).bytes()
            if(text.size>65_536)throw IOException("oversized")
            val json=runCatching { Json.parseToJsonElement(text.toString(Charsets.UTF_8)).jsonObject }.getOrNull()
            if(!it.isSuccessful) throw PhoneRefused(it.code,json?.string("code")?.takeIf { c->c.matches(Regex("[a-z_]{1,48}")) }.orEmpty())
            return json?:throw IOException("response_unknown")
        }
    }
    fun cancel(){client.dispatcher.cancelAll()}
    override fun close(){client.dispatcher.executorService.shutdown();client.connectionPool.evictAll()}
}
internal class PhoneRefused(val status:Int,val code:String):IOException()
