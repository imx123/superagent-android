package superagent.android.phone

import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import superagent.android.memory.candidate.MemoryBase64Url as B64
import superagent.android.memory.candidate.MemoryInstallation

class PhonePairProtocolTest {
    private val p=PhonePairProtocol
    private val install=MemoryInstallation("install-test","key-test","PUB")
    private val claim=PhonePairProtocol.Claim(install,"手机 OnePlus","0".repeat(43))
    private val pin="f".repeat(64)
    private val origin="https://desk.example"
    private val now=1700000000000L
    private val id="pair-0123456789"
    private val n=B64.encode(ByteArray(32){ it.toByte() })
    private fun pair(curve: String="secp256r1"): KeyPair = KeyPairGenerator.getInstance("EC").run {
        initialize(ECGenParameterSpec(curve)); generateKeyPair()
    }
    private fun signed(key: KeyPair, s: String): ByteArray = Signature.getInstance("SHA256withECDSA").run {
        initSign(key.private); update(s.toByteArray(Charsets.UTF_8)); sign()
    }
    private fun challenge(key: KeyPair=pair(), signKey: KeyPair=key, t: Long=now+120000L): JsonObject {
        val server=B64.encode(key.public.encoded)
        val statement=buildJsonArray { add("superagent.phone-pair.challenge.v1"); add(id); add(claim.commitment)
            add(n); add(t); add(origin); add(pin); add(server) }.toString()
        return buildJsonObject { put("id",id); put("serverNonce",n); put("expiresAt",t); put("origin",origin); put("tlsSha256",pin)
            put("serverPublicKey",server); put("serverSignature",B64.encode(signed(signKey,statement))) }
    }
    @Test fun addressAcceptsOnlyHttpsOrigins() {
        assertEquals("https://100.64.1.1",p.address("100.64.1.1"))
        assertEquals("https://desk.example:7443",p.address("Desk.example:7443"))
        assertEquals("https://[fd00::11]",p.address("https://[fd00::11]/"))
        for(s in listOf("http://desk","https://u@desk","desk/path","desk?q","desk#x","desk:65536","desk:0","desk:","bad host","desk\\other")) {
            assertTrue(s,runCatching { p.address(s) }.isFailure)
        }
    }
    @Test fun commitmentAndCodeAgreeWithNodeCryptoVector() {
        assertEquals("IWBE3JFJjs_4muQaCHWfv5G1EVVbxZWzSOiVD3SxrQY",claim.commitment)
        val session=PhonePairProtocol.Session(claim,id,now,origin,pin,"synthetic-challenge")
        assertEquals("352835",session.code)
    }
    @Test fun validatesThePeerAndBindsEverySignedInput() {
        val reply=challenge()
        val session=p.challenge(claim,reply,origin,pin,now)
        assertTrue(session.code.matches(Regex("[0-9]{6}")))
        assertTrue(runCatching { p.challenge(claim,reply,origin,"0".repeat(64),now) }.isFailure)
        assertTrue(runCatching { p.challenge(claim,reply,"https://other.example",pin,now) }.isFailure)
        assertTrue(runCatching { p.challenge(PhonePairProtocol.Claim(install,"other",n),reply,origin,pin,now) }.isFailure)
        assertTrue(runCatching { p.challenge(claim,challenge(signKey=pair()),origin,pin,now) }.isFailure)
        assertTrue(runCatching { p.challenge(claim,challenge(t=now),origin,pin,now) }.isFailure)
        assertTrue(runCatching { p.challenge(claim,challenge(key=pair("secp384r1")),origin,pin,now) }.isFailure)
    }
    @Test fun signsDifferentPollNoncesAndAcceptsOnlyBoundApprovedGrant() {
        val key=pair()
        val session=p.challenge(claim,challenge(),origin,pin,now)
        val a=session.pollBody { signed(key,it) }; val b=session.pollBody { signed(key,it) }
        assertNotEquals(a["pollNonce"],b["pollNonce"])
        val s=buildJsonArray { add("superagent.phone-pair.poll.v1");add(session.challenge);add(a.getValue("pollNonce")) }.toString()
        assertTrue(Signature.getInstance("SHA256withECDSA").run { initVerify(key.public); update(s.toByteArray(Charsets.UTF_8))
            verify(B64.decode(p.str(a,"signature"))) })
        val expected=buildJsonObject { put("state","approved");put("nodeId","phone-1");put("endpoint",origin)
            put("tlsSha256",pin);put("token","t".repeat(40)) }
        assertEquals(origin,session.grant(expected).endpoint)
        for((field, value) in listOf("state" to "pending","endpoint" to "https://different", "tlsSha256" to "0".repeat(64),"token" to "", "nodeId" to "a/b")){
            assertTrue(runCatching { session.grant(JsonObject(expected + (field to JsonPrimitive(value)))) }.isFailure)
        }
    }
}
