package superagent.android.phone

import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import superagent.android.memory.candidate.MemoryBase64Url as B64
import superagent.android.memory.candidate.MemoryInstallation
import superagent.android.memory.candidate.MemoryStatementCanonical
import superagent.android.node.NodeEnrollment

/** Unauthenticated endpoint may return arbitrary JSON. Never surface its text to the operator. */
internal class PairingProblem(val reason: String) : Exception()
internal fun demand(ok: Boolean, why: String = "invalid_peer") { if (!ok) throw PairingProblem(why) }

internal object PhonePairProtocol {
    private val random = SecureRandom()
    fun nonce(): String = B64.encode(ByteArray(32).also(random::nextBytes))
    private fun hash(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
    private fun array(vararg fields: Any) = fields.joinToString(",", "[", "]") {
        when(it) { is Long -> it.toString(); is String -> MemoryStatementCanonical.jsonString(it); else -> error("field") }
    }
    fun address(input: String): String {
        val text = input.trim()
        demand(text.length in 1..350 && text.none { it.isWhitespace() || it.isISOControl() || it in "@?#%\\\\" }, "address")
        val uri = try { java.net.URI(if ("://" in text) text else "https://"+text) } catch (_: Exception) { throw PairingProblem("address") }
        demand(uri.scheme.equals("https", true) && uri.host != null && uri.rawUserInfo == null &&
            uri.rawPath in setOf("", "/") && !uri.rawAuthority.endsWith(":") && (uri.port == -1 || uri.port in 1..65535), "address")
        val url = uri.toString().toHttpUrlOrNull() ?: throw PairingProblem("address")
        return url.toString().trimEnd('/')
    }
    class Claim(val install: MemoryInstallation, val label: String, val nonce: String) {
        val commitment: String = B64.encode(hash(array("superagent.phone-pair.commit.v1",
            install.installationId, install.keyId, install.publicKey, label, nonce)))
    }
    class Session(val claim: Claim, val id: String, val expires: Long, val origin: String, val pin: String, val challenge: String) {
        val reveal = with(claim) { array("superagent.phone-pair.reveal.v1", challenge, install.installationId,
            install.keyId, install.publicKey, label, nonce) }
        val code: String = hash(array("superagent.phone-pair.code.v1", reveal)).take(4)
            .fold(0L) { n, b -> (n shl 8) or (b.toInt() and 255).toLong() }.rem(1_000_000L).toString().padStart(6, '0')
        fun revealBody(sign: (String) -> ByteArray) = buildJsonObject {
            put("id",id); put("installationId",claim.install.installationId); put("keyId",claim.install.keyId)
            put("publicKey",claim.install.publicKey); put("label",claim.label); put("phoneNonce",claim.nonce)
            put("signature", B64.encode(sign(reveal)))
        }
        fun pollBody(sign: (String) -> ByteArray): JsonObject {
            val n = nonce()
            return buildJsonObject { put("id",id); put("pollNonce",n)
                put("signature", B64.encode(sign(array("superagent.phone-pair.poll.v1",challenge,n)))) }
        }
        fun grant(body: JsonObject): NodeEnrollment {
            demand(body.keys == setOf("state","endpoint","nodeId","token","tlsSha256") && str(body,"state")=="approved")
            demand(str(body,"endpoint") == origin && str(body,"tlsSha256")==pin, "trust")
            val node = str(body,"nodeId"); val token = str(body,"token")
            demand(node.matches(Regex("[A-Za-z0-9._:-]{1,128}")) && token.length in 24..4096 && token.all { it.code in 33..126 })
            return NodeEnrollment(origin,node,token,pin)
        }
    }
    fun str(body: JsonObject, key: String): String = (body[key] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw PairingProblem("invalid_peer")
    private fun bytes(text: String, range: IntRange): ByteArray = B64.decode(text)?.takeIf { it.size in range } ?: throw PairingProblem("invalid_peer")
    fun challenge(c: Claim, body: JsonObject, origin: String, pin: String, now: Long): Session {
        demand(body.keys == setOf("id","serverNonce","expiresAt","origin","tlsSha256","serverPublicKey","serverSignature"))
        val id = str(body,"id"); val n = str(body,"serverNonce"); val key = str(body,"serverPublicKey")
        val t = (body["expiresAt"] as? JsonPrimitive)?.takeUnless { it.isString }?.longOrNull ?: throw PairingProblem("invalid_peer")
        demand(t > now && t - now in 1..600_000, "expired")
        demand(id.matches(Regex("[A-Za-z0-9_-]{12,128}"))); bytes(n,32..32)
        demand(str(body,"origin") == origin && str(body,"tlsSha256") == pin, "trust")
        val statement = array("superagent.phone-pair.challenge.v1",id,c.commitment,n,t,origin,pin,key)
        val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(bytes(key,80..128))) as? ECPublicKey ?: throw PairingProblem("invalid_peer")
        val ref = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
        demand(pub.params.curve == ref.curve && pub.params.generator == ref.generator && pub.params.order == ref.order && pub.params.cofactor == ref.cofactor)
        demand(Signature.getInstance("SHA256withECDSA").run { initVerify(pub); update(statement.toByteArray(Charsets.UTF_8))
            verify(bytes(str(body,"serverSignature"), 8..72)) }, "trust")
        return Session(c,id,t,origin,pin,statement)
    }
}
