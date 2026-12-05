package superagent.android.phone

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlinx.serialization.json.*
import okhttp3.Dns
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import superagent.android.node.NodeTls

/** No bearer, cookies, redirects, HTTP proxy, retries, sessions or application traffic on bootstrap.
 * A rejected TLS handshake reveals a provisional public leaf, not a trusted peer. A second real
 * handshake proves key possession against that exact leaf AND OkHttp's unmodified hostname checks. */
internal class PhonePairTransport : Closeable {
    @Volatile private var closed = false
    private var socket: Socket? = null
    private var client: OkHttpClient? = null
    private var pending: Call? = null
    private var enteredIp: InetAddress? = null
    private var dnsNames = emptySet<String>()
    lateinit var origin: String
        private set
    lateinit var pin: String
        private set

    internal class ProbeTrust : X509TrustManager {
        var leaf: X509Certificate? = null
            private set
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
            leaf = chain?.firstOrNull()
            throw CertificateException("discovery only")
        }
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) { throw CertificateException() }
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
    fun open(address: String) {
        val target = address.toHttpUrl()
        val probe = ProbeTrust()
        val raw = Socket(Proxy.NO_PROXY)
        synchronized(this) { if (closed) { raw.close(); throw IOException() }; socket = raw }
        try {
            raw.connect(InetSocketAddress(target.host, target.port), 8000)
            raw.soTimeout = 8000
            (NodeTls.sslContext(probe).socketFactory.createSocket(raw, target.host, target.port, true) as SSLSocket).use { tls ->
                try { tls.startHandshake(); throw PairingProblem("trust") }
                catch (e: SSLHandshakeException) { if (probe.leaf == null) throw e }
            }
        } finally { raw.close(); synchronized(this) { socket=null } }
        val leaf = probe.leaf ?: throw PairingProblem("trust")
        leaf.checkValidity()
        pin = NodeTls.fingerprintOf(leaf)
        val san = leaf.subjectAlternativeNames.orEmpty()
        val ip = if (':' in target.host || target.host.matches(Regex("[0-9]+(\\.[0-9]+){3}"))) InetAddress.getByName(target.host) else null
        val ipSan = ip != null && san.any { e -> e.firstOrNull()==7 && (e.getOrNull(1) as? String)?.let {
            runCatching { InetAddress.getByName(it) == ip }.getOrDefault(false) } == true }
        var name = target
        enteredIp=ip
        dnsNames=san.filter { it.firstOrNull()==2 }.mapNotNull { it.getOrNull(1) as? String }
            .filter { it.matches(Regex("[A-Za-z0-9.-]{1,253}")) }.map(String::lowercase).toSet()
        if (ip != null && !ipSan) {
            // Select ONE unambiguous concrete DNS SAN. A wildcard or many possible machines is
            // not an invitation to guess: ask the person to enter their Tailscale DNS name.
            demand(dnsNames.size == 1, "hostname")
            name = target.newBuilder().host(dnsNames.single()).build()
        }
        configure(name, ip?.takeIf { name.host != target.host })
    }
    /** When the leaf covers both the IP and DNS name, Windows may announce the latter as its
     * canonical origin. Never follow arbitrary response URLs or change the cert/port. */
    fun selectOrigin(advertised: String) {
        if (advertised == origin) return
        val ip=enteredIp ?: throw PairingProblem("hostname")
        val old=origin.toHttpUrl()
        val canonical=PhonePairProtocol.address(advertised).toHttpUrl()
        demand(advertised==canonical.toString().trimEnd('/') && old.host !in dnsNames &&
            canonical.host in dnsNames && old.port==canonical.port, "hostname")
        configure(canonical,ip)
    }
    private fun configure(name: okhttp3.HttpUrl, ip: InetAddress?) {
        origin = name.toString().trimEnd('/')
        val finalHost = name.host
        if (ip != null) {
            // Only this bootstrap pins DNS to the entered IP. The saved enrollment uses ordinary
            // DNS, so never promise a pairing which could not subsequently reach that computer.
            val resolved=runCatching { Dns.SYSTEM.lookup(finalHost) }.getOrDefault(emptyList())
            demand(ip in resolved, "route")
        }
        val trust = NodeTls.pinnedTrustManager(pin)
        val builder = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).followRedirects(false).followSslRedirects(false)
            .retryOnConnectionFailure(false).callTimeout(12,TimeUnit.SECONDS)
            .sslSocketFactory(NodeTls.sslContext(trust).socketFactory,trust)
        if (ip != null) builder.dns(object: Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                demand(hostname == finalHost,"hostname"); return listOf(ip)
            }
        })
        synchronized(this) { if (closed) throw IOException(); client?.connectionPool?.evictAll(); client = builder.build() }
    }
    fun post(step: String, body: JsonObject): JsonObject {
        demand(step in setOf("begin","reveal","poll"))
        val req = Request.Builder().url((origin + "/v1/android-pairing/" + step).toHttpUrl())
            .header("Cache-Control","no-store").post(body.toString().toRequestBody("application/json".toMediaType())).build()
        val call = synchronized(this) {
            if (closed) throw IOException()
            checkNotNull(client).newCall(req).also { pending=it }
        }
        try { call.execute().use { res ->
            if (!res.isSuccessful) throw PairingProblem(when(res.code) {
                410 -> "expired"; 429 -> "rate"; 404 -> "unavailable"; else -> "refused"
            })
            val bytes = res.peekBody(8193).bytes()
            demand(bytes.size <= 8192)
            return Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject
        } } finally { synchronized(this) { if (pending===call) pending=null } }
    }
    @Synchronized override fun close() {
        closed=true
        pending?.cancel(); pending=null
        runCatching { socket?.close() }
        client?.let { it.dispatcher.cancelAll(); it.connectionPool.evictAll() }
        client=null
    }
}
