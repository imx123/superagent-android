package superagent.android.nativecapability

import android.content.Context
import android.os.SystemClock
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

    fun grant(scope: String?, pkg: String): NoticeGrant? = if (scope != null && prefs.getString("scope",null) == scope)
        NoticeGrant.parse(prefs.getString("app:$pkg", null)) else null
    fun modes(scope: String?): Map<String,NoticeMode> = selected(scope).mapNotNull { pkg ->
        grant(scope,pkg)?.mode?.let { pkg to it }
    }.toMap()
    fun hasAnyFor(pkg: String): Boolean = prefs.contains("app:$pkg")
    fun forgetAll() {
        prefs.edit().clear().commit()
        HostNotificationListenerState.service?.cancelExternal(null)
    }
    fun change(expected: String?, pkg: String, mode: NoticeMode): Boolean {
        val enable = mode != NoticeMode.Off
        if (expected == null || scope() != expected || pkg == app.packageName ||
            (enable && !PhoneSources(app).listenerAllowed())) return false
        val edit = prefs.edit()
        if (prefs.getString("scope",null) != expected) edit.clear()
        if (enable) edit.putString("app:$pkg", NoticeGrant(System.currentTimeMillis(),UUID.randomUUID().toString(),mode).encode())
        else edit.remove("app:$pkg")
        val result = edit.putString("scope", expected).commit()
        HostNotificationListenerState.service?.cancelExternal(pkg)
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
    private var activeContentEvent: String? = null
    fun cancelEvent(id: String) { synchronized(guard) { if (activeContentEvent == id) inFlight?.cancel() } }
    fun cancelPackage(pkg: String?) { synchronized(guard) { if (pkg == null || pkg == activePackage) inFlight?.cancel() } }

    /** Called for live events only. Never called when populating local snapshot history on listener reconnect. */
    fun posted(pkg: String, rawKey: String?, at: Long, summary: Boolean) {
        if (closed || !grants.hasAnyFor(pkg) || summary || pkg == app.packageName) return
        val notice = ExternalNotice.create(pkg, app.packageName, rawKey, at, summary) ?: return
        val scope = grants.scope() ?: return
        val grant = grants.grant(scope, pkg) ?: return
        if (at < grant.since) return
        if (!rate.take(SystemClock.elapsedRealtime())) return
        queue.execute {
            val allowed = { !closed && notice.isFresh(System.currentTimeMillis()) && HostNotificationListenerState.status == NotificationListenerStatus.CONNECTED &&
                grants.scope() == scope && grants.grant(scope,pkg) == grant && PhoneSources(app).listenerAllowed() }
            val latest = LatestNoticePolicy()
            runCatching { deliverNotice(allowed, { post(scope, notice, grant.mode, latest, allowed) }, Thread::sleep) }
        }
    }

    private fun post(scope: String, notice: ExternalNotice, mode: NoticeMode, latest: LatestNoticePolicy, allowed: () -> Boolean): Int {
        val enroll = NodeCredentialStore(app).read() ?: return 403
        val ins = MemoryInstallationStore.open(app).read() ?: return 403
        if (!grants.recipientMatches(scope,enroll,ins)) return 403
        val fingerprint = enroll.tlsFingerprint ?: return 403
        val signer = MemoryStatementSigner()
        if (signer.keyId() != ins.keyId) return 403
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
            fun authenticated(target: okhttp3.HttpUrl) = Request.Builder().url(target)
                .header("Authorization","Bearer "+enroll.credential).header("Cache-Control","no-store")
            fun send(request: Request, content: Boolean, handle: (okhttp3.Response) -> Int): Int {
                val call = client.newCall(request)
                synchronized(guard) {
                    if (!allowed()) return 403
                    inFlight = call
                    activePackage = notice.packageName
                    activeContentEvent = notice.eventId.takeIf { content }
                }
                if (content && HostNotificationListenerState.service?.activeExternalNotice(notice) == null) return 403
                return call.execute().use(handle)
            }
            var policy: NoticeMode? = null
            val policyStatus = send(authenticated(url.newBuilder().addPathSegment("policy")
                .addQueryParameter("packageName",notice.packageName).build()).build(), false) {
                // Compatibility with an immediately preceding real-source build: never v2 if it lacks this route.
                policy = if (it.code == 404) NoticeMode.Metadata else if (it.isSuccessful) {
                    val text = it.peekBody(1025).string().takeIf { text -> text.length <= 1024 }
                    val parsed = text?.let { text -> runCatching { Json.parseToJsonElement(text) as? JsonObject }.getOrNull() }
                    val value = parsed?.get("contentMode") as? JsonPrimitive
                    NoticeMode.ofWire(value?.takeIf { value -> value.isString }?.content)
                } else null
                it.code
            }
            val serverMode = policy ?: return if (policyStatus == 429 || policyStatus in 500..599) policyStatus else 403
            val limit = latest.limit(serverMode) ?: return 403
            if (!allowed()) return 403
            val permitted = mode.intersect(limit)
            val content = if (permitted >= NoticeMode.Title)
                HostNotificationListenerState.service?.externalPublicContent(notice,permitted) else null
            if (!allowed()) return 403
            val sig = signer.sign(notice.signingInput(enroll.nodeId, ins.installationId, ins.keyId,content))
            val body = notice.wireBody(ins.installationId,ins.keyId,MemoryBase64Url.encode(sig),content).toString()
            val request = authenticated(url).post(body.toRequestBody("application/json".toMediaType())).build()
            return send(request,content != null) { it.code }
        } catch (_: IOException) { return 0 }
        finally {
            synchronized(guard) { inFlight = null; activePackage = null; activeContentEvent = null }
            client.connectionPool.evictAll()
            client.dispatcher.executorService.shutdown()
        }
    }

    override fun close() {
        synchronized(guard) { closed = true; inFlight?.cancel() }
        queue.shutdownNow()
    }
}
