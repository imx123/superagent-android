package superagent.android.phone

import java.io.File
import java.net.InetAddress
import java.security.KeyStore
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Fresh disposable local TLS fixture. No Android device, app credential or developer signing key.
 * Proves a failed client handshake emits no HTTP before the later pinned/named connection. */
class PhonePairTransportTest {
    @get:Rule val tmp=TemporaryFolder()
    @Test fun rejectingProbeThenNamedPinnedConnectionToTypedIp() {
        val store=File(tmp.root, "loopback.p12")
        val tool=File(System.getProperty("java.home"),"bin/keytool" + if (File.separatorChar=='\\') ".exe" else "")
        val proc=ProcessBuilder(tool.path,"-genkeypair","-alias","test","-keyalg","EC","-groupname","secp256r1","-validity","1",
            "-dname","CN=localhost","-ext","SAN=dns:localhost","-ext","EKU=serverAuth","-storepass","test-only",
            "-storetype","PKCS12","-keystore",store.path).redirectErrorStream(true).start()
        val toolOutput=proc.inputStream.bufferedReader().readText(); assertEquals(toolOutput,0,proc.waitFor())
        val ks=KeyStore.getInstance("PKCS12").apply { store.inputStream().use { load(it,"test-only".toCharArray()) } }
        val km=KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks,"test-only".toCharArray()) }
        val ss=SSLContext.getInstance("TLS").apply { init(km.keyManagers,null,null) }
        val pool=Executors.newSingleThreadExecutor()
        try {
            (ss.serverSocketFactory.createServerSocket(0,4,InetAddress.getByName("127.0.0.1")) as SSLServerSocket).use { listener ->
                listener.soTimeout=10000
                val worker=pool.submit<Boolean> {
                    val reject=(listener.accept() as SSLSocket).use { runCatching { it.startHandshake() }.isFailure }
                    (listener.accept() as SSLSocket).use { sock ->
                        sock.soTimeout=5000; sock.startHandshake()
                        val input=sock.inputStream.bufferedReader()
                        val line=input.readLine(); val headers=generateSequence { input.readLine()?.takeUnless(String::isEmpty) }.toList()
                        val payload="{\"state\":\"pending\"}"
                        sock.outputStream.writer().apply { write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "+payload.length+"\r\nConnection: close\r\n\r\n"+payload); flush() }
                        reject && line=="POST /v1/android-pairing/begin HTTP/1.1" &&
                            headers.none { it.startsWith("Authorization:",true) || it.startsWith("Cookie:",true) } &&
                            headers.any { it.equals("Host: localhost:"+listener.localPort,true) }
                    }
                }
                PhonePairTransport().use {
                    it.open("https://127.0.0.1:"+listener.localPort)
                    assertEquals("https://localhost:"+listener.localPort,it.origin)
                    assertTrue(runCatching { it.selectOrigin("https://unrelated.invalid:"+listener.localPort) }.isFailure)
                    assertTrue(runCatching { it.selectOrigin("https://localhost:1") }.isFailure)
                    val resp=it.post("begin",buildJsonObject { put("commitment","fixture") })
                    assertEquals("pending",resp["state"]!!.jsonPrimitive.content)
                    assertTrue(runCatching { it.post("other",buildJsonObject{}) }.isFailure)
                }
                assertTrue(worker.get(10,TimeUnit.SECONDS))
            }
        } finally { pool.shutdownNow() }
    }
}
