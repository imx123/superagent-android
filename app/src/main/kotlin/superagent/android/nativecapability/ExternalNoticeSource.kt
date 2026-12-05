package superagent.android.nativecapability

import android.content.Context
import android.os.SystemClock
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import superagent.android.memory.candidate.MemoryBase64Url
import superagent.android.memory.candidate.MemoryInstallation
import superagent.android.memory.candidate.MemoryInstallationStore
import superagent.android.memory.candidate.MemoryStatementSigner
import superagent.android.node.*
import superagent.android.phone.PhoneSources
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

internal class NoticeGrants(context: Context) {
    private val app = context.applicationContext
    private val prefs = app.getSharedPreferences("external-notification-opt-in-v1", Context.MODE_PRIVATE)
    /** Snapshot eligibility is unrelated to this grant. The whole recipient/installation and grant generation must match. */
    fun scope(): String? = runCatching {
        val meta = NodeCredentialStore(app).readMeta() ?: return null
        val installation = MemoryInstallationStore.open(app).read() ?: return null
        scopeOf(meta, installation)
    }.getOrNull()
    private fun scopeOf(meta: NodeEnrollmentMeta, ins: MemoryInstallation): String? {
        if (meta.tlsFingerprint.isNullOrBlank() || !meta.endpoint.startsWith("https://")) return null
        return ExternalNotice.digest(ExternalNotice.frame(meta.endpoint, meta.nodeId, meta.tlsFingerprint,
            ins.installationId, ins.keyId, ins.publicKey))
    }
    fun recipientMatches(scope: String, enroll: NodeEnrollment, ins: MemoryInstallation) = scopeOf(enroll.meta,ins) == scope
    fun selected(scope: String?): Set<String> = if (scope == null || prefs.getString("scope",null) != scope)
        emptySet() else prefs.all.keys.filterTo(mutableSetOf()) { it.startsWith("app:") }.map { it.removePrefix("app:") }.toSet()
    fun version(scope: String, pkg: String): String? = if (prefs.getString("scope",null) == scope)
        prefs.getString("app:$pkg", null) else null
    fun hasAnyFor(pkg: String): Boolean = prefs.contains("app:$pkg")
    fun forgetAll() {
        prefs.edit().clear().commit()
        HostNotificationListenerState.service?.cancelExternal(null)
    }
    fun change(expected: String?, pkg: String, enable: Boolean): Boolean {
        if (expected == null || scope() != expected || pkg == app.packageName ||
            (enable && !PhoneSources(app).listenerAllowed())) return false
        val edit = prefs.edit()
        if (prefs.getString("scope",null) != expected) edit.clear()
        if (enable) edit.putString("app:$pkg", "${System.currentTimeMillis()}:${UUID.randomUUID()}") else edit.remove("app:$pkg")
        val result = edit.putString("scope", expected).commit()
        if (!enable) HostNotificationListenerState.service?.cancelExternal(pkg)
        return result
    }
}

internal class ExternalNoticeSource(context: Context) : AutoCloseable {
    private val app = context.applicationContext
    private val grants = NoticeGrants(app)
    private val rate = NoticeRateGate()
    private val queue = ThreadPoolExecutor(1, 1, 5L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(16),
        ThreadPoolExecutor.DiscardPolicy())
    private val guard = Any()
    @Volatile private var closed = false
    private var inFlight: okhttp3.Call? = null
    private var activePackage: String? = null
    fun cancelPackage(pkg: String?) { synchronized(guard) { if (pkg == null || pkg == activePackage) inFlight?.cancel() } }

    /** Called for live events only. Never called when populating local snapshot history on listener reconnect. */
    fun posted(pkg: String, rawKey: String?, at: Long, summary: Boolean) {
        if (closed || !grants.hasAnyFor(pkg) || summary || pkg == app.packageName) return
        val notice = ExternalNotice.create(pkg, app.packageName, rawKey, at, summary) ?: return
        val scope = grants.scope() ?: return
        val version = grants.version(scope, pkg) ?: return
        val allowedSince = version.substringBefore(':').toLongOrNull() ?: return
        if (at < allowedSince) return
        if (!rate.take(SystemClock.elapsedRealtime())) return
        queue.execute {
            val allowed = { !closed && notice.isFresh(System.currentTimeMillis()) && HostNotificationListenerState.status == NotificationListenerStatus.CONNECTED &&
                grants.scope() == scope && grants.version(scope,pkg) == version && PhoneSources(app).listenerAllowed() }
            runCatching { deliverNotice(allowed, { post(scope, notice, allowed) }, Thread::sleep) }
        }
    }

    private fun post(scope: String, notice: ExternalNotice, allowed: () -> Boolean): Int {
        val enroll = NodeCredentialStore(app).read() ?: return 403
        val ins = MemoryInstallationStore.open(app).read() ?: return 403
        if (!grants.recipientMatches(scope,enroll,ins)) return 403
        val fingerprint = enroll.tlsFingerprint ?: return 403
        val signer = MemoryStatementSigner()
        if (signer.keyId() != ins.keyId) return 403
        val sig = signer.sign(notice.signingInput(enroll.nodeId, ins.installationId, ins.keyId))
        val body = notice.wireBody(ins.installationId,ins.keyId,MemoryBase64Url.encode(sig)).toString()
        val config = NodeConnectionConfig(enroll.endpoint,enroll.nodeId,enroll.credential,fingerprint)
        val url = NodeUrls.base(config).newBuilder().addPathSegment("v1").addPathSegment("nodes")
            .addPathSegment(enroll.nodeId).addPathSegment("external-notifications").build()
        if (!url.isHttps) return 403
        val tm = NodeTls.pinnedTrustManager(fingerprint)
        val client = OkHttpClient.Builder().sslSocketFactory(NodeTls.sslContext(tm).socketFactory,tm)
            .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
            .callTimeout(6,TimeUnit.SECONDS).addNetworkInterceptor { chain ->
                if (!allowed()) throw IOException("source disabled")
                chain.proceed(chain.request())
            }.build()
        try {
            val request = Request.Builder().url(url).header("Authorization","Bearer "+enroll.credential)
                .header("Cache-Control","no-store").post(body.toRequestBody("application/json".toMediaType())).build()
            val call = client.newCall(request)
            synchronized(guard) { if (!allowed()) return 403; inFlight = call; activePackage = notice.packageName }
            return call.execute().use { it.code }
        } catch (_: IOException) { return 0 }
        finally {
            synchronized(guard) { inFlight = null; activePackage = null }
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    override fun close() {
        synchronized(guard) { closed = true; inFlight?.cancel() }
        queue.shutdownNow()
    }
}
