package superagent.android.debug.acceptance

import java.net.URI
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The pairing code of one acceptance run.
 *
 * The code is the unpadded base64url form of a UTF-8 JSON document. The host that runs the
 * acceptance writes it and the user pastes it into the screen. It names everything the phone
 * needs for this one run: the origin of the node, the identity of this node, the credential of
 * this node, the fingerprint of the leaf certificate of the host, the id of the run and whether
 * the host offers a simulated provider for the protocol smoke.
 *
 * The code is confidential, because it carries the credential of the node. It is never written
 * to a log, never put into an intent, never stored in clear text and never shown back to the
 * user. The only place it reaches is the sealed credential store of the app.
 */
internal data class AcceptancePairing(
    /** The origin of the node, always `https://<tailnet ipv4>:<port>`. */
    val endpoint: String,
    /** The identity of this node, different for every run. */
    val nodeId: String,
    /** The bearer of this node, scoped to the test node only. */
    val credential: String,
    /** The SHA-256 fingerprint of the leaf certificate of the host, lower case hex. */
    val fingerprint: String,
    /** The opaque id of this run. */
    val runId: String,
    /** True when the host offers the simulated OpenAI compatible route. */
    val fixtureModel: Boolean,
) {
    /** The base url of the simulated provider of the host. */
    val fixtureBaseUrl: String get() = "$endpoint$FIXTURE_MODEL_PATH"

    /** A short label of the run, safe to show next to the steps. */
    val runLabel: String get() = runId.take(RUN_LABEL_LENGTH)

    companion object {
        /** The path of the simulated OpenAI compatible route of the host. */
        const val FIXTURE_MODEL_PATH = "/acceptance/v1/model/v1"

        /** The logical provider of the simulated model. */
        const val FIXTURE_PROVIDER = "acceptance-fixture"

        /** The logical model of the simulated model. */
        const val FIXTURE_MODEL = "acceptance-fixture"

        /** The length of the short label of a run. */
        const val RUN_LABEL_LENGTH = 8
    }
}

/**
 * The reader of the pairing code.
 *
 * The reader accepts exactly one shape: the unpadded base64url of a UTF-8 JSON object with the
 * fields of [AcceptancePairing]. Every field is checked before the code is used, so a code that
 * names another origin, another node or another certificate never reaches the network.
 *
 * The rules of the endpoint are the strict ones of this acceptance: an absolute HTTPS url with
 * an explicit port whose host is a Tailnet IPv4 address in 100.64.0.0/10. A host name, an
 * address of the public internet and a port that is left to the default are refused, because
 * the traffic of an acceptance run belongs into the tailnet and nowhere else.
 */
internal object AcceptancePairingCode {

    /** The version of the document this reader understands. */
    const val VERSION = 1

    /** The longest accepted code, in characters. */
    const val MAX_CODE_LENGTH = 16 * 1024

    private const val MAX_ENDPOINT_LENGTH = 256
    private const val MAX_NODE_ID_LENGTH = 128
    private const val MAX_CREDENTIAL_LENGTH = 4096
    private const val MIN_CREDENTIAL_LENGTH = 32
    private const val MAX_RUN_ID_LENGTH = 128
    private const val MIN_RUN_ID_LENGTH = 8

    /**
     * The lowest estimated entropy of the credential, in bits per character.
     *
     * This is a cheap proxy and not a proof of entropy. It rejects the obvious mistakes, for
     * example a repeated pattern or a fixed string, and it lets a random token of the host
     * through.
     */
    private const val MIN_CREDENTIAL_BITS_PER_CHAR = 3.0

    private const val BASE64URL_ALPHABET =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /** The authority of an endpoint: four decimal octets and an explicit port. */
    private val ENDPOINT_AUTHORITY =
        Regex("^([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3})\\.([0-9]{1,3}):([0-9]{1,5})$")

    /** The fingerprint of a leaf certificate: lower case hex, without colons. */
    private val FINGERPRINT = Regex("^[0-9a-f]{64}$")

    /** The id of a run: safe, opaque and random. */
    private val RUN_ID = Regex("^[A-Za-z0-9._~-]{$MIN_RUN_ID_LENGTH,$MAX_RUN_ID_LENGTH}$")

    /** The identity of a node: one header value without whitespace and without control bytes. */
    private val NODE_ID = Regex("^[^\\s\\p{Cntrl}]{1,$MAX_NODE_ID_LENGTH}$")

    /** The fields of the document. A field that is not listed here is a mistake of the host. */
    private val FIELDS = setOf("v", "endpoint", "nodeId", "credential", "fingerprint", "runId", "fixtureModel")

    /**
     * Reads the pairing code of a run.
     *
     * The code is refused with a stable reason when it is empty, when it is not base64url, when
     * it is not UTF-8, when it is not a JSON object, when it carries a field that is not part of
     * the contract or when one of its values does not hold the rules.
     */
    fun parse(raw: String): AcceptancePairing {
        val cleaned = raw.filterNot { it.isWhitespace() }
        if (cleaned.isEmpty()) {
            throw AcceptanceError("empty_code", "验收码为空，请粘贴主机给出的验收码。")
        }
        if (cleaned.length > MAX_CODE_LENGTH) {
            throw AcceptanceError("code_too_long", "验收码过长，不是一个验收码。")
        }
        val bytes = decodeBase64Url(cleaned)
            ?: throw AcceptanceError("bad_base64", "验收码不是合法的 base64url 文本。")
        val text = decodeUtf8(bytes)
            ?: throw AcceptanceError("bad_utf8", "验收码解码后不是合法的 UTF-8 文本。")
        val root = parseObject(text)
            ?: throw AcceptanceError("bad_json", "验收码解码后不是一个合法的 JSON 对象。")
        for (key in root.keys) {
            if (key !in FIELDS) {
                throw AcceptanceError("unknown_field", "验收码里有未知字段 $key，字段名可能拼错了。")
            }
        }
        val version = root.requiredInt("v")
        if (version != VERSION) {
            throw AcceptanceError("bad_version", "验收码的版本是 $version，这个工具只读版本 $VERSION。")
        }
        val endpoint = validateEndpoint(root.requiredString("endpoint"))
        val nodeId = validateNodeId(root.requiredString("nodeId"))
        val fingerprint = validateFingerprint(root.requiredString("fingerprint"))
        val runId = validateRunId(root.requiredString("runId"))
        val credential = root.requiredString("credential")
        validateCredential(credential, runId)
        return AcceptancePairing(
            endpoint = endpoint,
            nodeId = nodeId,
            credential = credential,
            fingerprint = fingerprint,
            runId = runId,
            fixtureModel = root.optionalBoolean("fixtureModel"),
        )
    }

    /**
     * The base url of the status of a run.
     *
     * The status lives on the origin of the node, under a fixed path. The path is built from
     * fixed segments, so the url of the request can never point somewhere else.
     */
    fun statusPath(): String = "/acceptance/v1/status"

    // ------------------------------------------------------------- validate

    /**
     * Accepts the origin of the node.
     *
     * The endpoint is an absolute HTTPS url with an explicit port and a Tailnet IPv4 host. A
     * path, a query, a fragment and embedded credentials are refused, because the endpoint is
     * the origin of the node and nothing else.
     */
    private fun validateEndpoint(raw: String): String {
        if (raw.isEmpty() || raw.length > MAX_ENDPOINT_LENGTH) {
            throw AcceptanceError("bad_endpoint", "端点为空或过长。")
        }
        if (raw.any { it.isWhitespace() }) {
            throw AcceptanceError("bad_endpoint", "端点里有空白字符。")
        }
        val uri = try {
            URI(raw)
        } catch (failure: Exception) {
            throw AcceptanceError("bad_endpoint", "端点不是一个合法的 URL。")
        }
        val scheme = uri.scheme
        if (scheme == null || !scheme.equals("https", ignoreCase = true)) {
            throw AcceptanceError("bad_endpoint", "端点必须使用 https。")
        }
        if (uri.rawUserInfo != null) {
            throw AcceptanceError("bad_endpoint", "端点不能带账号信息。")
        }
        if (uri.rawQuery != null || uri.rawFragment != null) {
            throw AcceptanceError("bad_endpoint", "端点不能带查询参数或片段。")
        }
        val path = uri.rawPath.orEmpty()
        if (path.isNotEmpty() && path != "/") {
            throw AcceptanceError("bad_endpoint", "端点只能是源地址，不能带路径。")
        }
        val authority = uri.rawAuthority
            ?: throw AcceptanceError("bad_endpoint", "端点缺少主机名。")
        val match = ENDPOINT_AUTHORITY.matchEntire(authority)
            ?: throw AcceptanceError(
                "bad_endpoint",
                "端点必须写明 Tailnet IPv4 和端口，例如 https://100.101.102.103:8443。",
            )
        val octets = (1..4).map { match.groupValues[it].toIntOrNull() ?: 255 }
        if (octets.any { it > 255 }) {
            throw AcceptanceError("bad_endpoint", "端点的主机不是一个合法的 IPv4 地址。")
        }
        if (octets[0] != 100 || octets[1] !in 64..127) {
            throw AcceptanceError("bad_endpoint", "端点的主机不在 Tailnet 网段 100.64.0.0/10 之内。")
        }
        val portText = match.groupValues[5]
        if (portText.length > 1 && portText.startsWith("0")) {
            throw AcceptanceError("bad_endpoint", "端点的端口写法不合法。")
        }
        val port = portText.toIntOrNull()
            ?: throw AcceptanceError("bad_endpoint", "端点的端口不合法。")
        if (port !in 1..65535) {
            throw AcceptanceError("bad_endpoint", "端点的端口必须在 1 到 65535 之间。")
        }
        return "https://${octets.joinToString(".")}:$port"
    }

    /** Accepts the identity of the node. */
    private fun validateNodeId(raw: String): String {
        if (!NODE_ID.matches(raw)) {
            throw AcceptanceError(
                "bad_node_id",
                "节点 ID 不合法：不能为空，不能有空白或控制字符，最长 $MAX_NODE_ID_LENGTH 个字符。",
            )
        }
        return raw
    }

    /** Accepts the fingerprint of the leaf certificate of the host. */
    private fun validateFingerprint(raw: String): String {
        if (!FINGERPRINT.matches(raw)) {
            throw AcceptanceError("bad_fingerprint", "证书指纹必须是 64 位小写十六进制，不能带冒号。")
        }
        return raw
    }

    /** Accepts the id of the run. */
    private fun validateRunId(raw: String): String {
        if (!RUN_ID.matches(raw)) {
            throw AcceptanceError(
                "bad_run_id",
                "运行 ID 不合法：只能有字母、数字、点、下划线、波浪线和短横线，" +
                    "长度 $MIN_RUN_ID_LENGTH 到 $MAX_RUN_ID_LENGTH。",
            )
        }
        return raw
    }

    /**
     * Accepts the bearer of the node.
     *
     * The bearer has to be long enough to carry entropy, it may not hold a control byte or a
     * whitespace and it may not be the run id itself. The check is a proxy of the entropy, not
     * a proof of it, and the scope of the credential to the test node is the promise of the
     * host, which this side cannot prove.
     */
    private fun validateCredential(raw: String, runId: String) {
        if (raw.length < MIN_CREDENTIAL_LENGTH || raw.length > MAX_CREDENTIAL_LENGTH) {
            throw AcceptanceError(
                "bad_credential",
                "节点凭据的长度必须在 $MIN_CREDENTIAL_LENGTH 到 $MAX_CREDENTIAL_LENGTH 之间。",
            )
        }
        if (raw.any { it.isISOControl() }) {
            throw AcceptanceError("bad_credential", "节点凭据里有控制字符。")
        }
        if (raw.any { it.isWhitespace() }) {
            throw AcceptanceError("bad_credential", "节点凭据里有空白字符。")
        }
        if (raw.contains(runId)) {
            throw AcceptanceError("bad_credential", "节点凭据里包含了运行 ID，不像一次性的随机凭据。")
        }
        if (bitsPerChar(raw) < MIN_CREDENTIAL_BITS_PER_CHAR) {
            throw AcceptanceError("bad_credential", "节点凭据的熵太低，不像一次性的高熵凭据。")
        }
    }

    /** The estimated entropy of a text, in bits per character. */
    private fun bitsPerChar(value: String): Double {
        val counts = HashMap<Char, Int>()
        for (character in value) {
            counts[character] = (counts[character] ?: 0) + 1
        }
        var bits = 0.0
        for (count in counts.values) {
            val share = count.toDouble() / value.length.toDouble()
            bits -= share * (Math.log(share) / Math.log(2.0))
        }
        return bits
    }

    // -------------------------------------------------------------- decode

    /**
     * Reads an unpadded base64url text.
     *
     * The decoder is written here, because `java.util.Base64` only exists from Android 26 on
     * and this app runs on older devices as well. A trailing padding is accepted, the host
     * writes the code without one.
     */
    private fun decodeBase64Url(text: String): ByteArray? {
        var body = text
        var padding = 0
        while (padding < 2 && body.isNotEmpty() && body[body.length - 1 - padding] == '=') {
            padding++
        }
        body = body.substring(0, body.length - padding)
        if (body.isEmpty() || body.length % 4 == 1) return null
        val output = ByteArray(body.length * 3 / 4)
        var written = 0
        var buffer = 0
        var bits = 0
        for (character in body) {
            val value = BASE64URL_ALPHABET.indexOf(character)
            if (value < 0) return null
            buffer = (buffer shl 6) or value
            bits += 6
            if (bits >= 8) {
                bits -= 8
                output[written++] = ((buffer shr bits) and 0xff).toByte()
                buffer = buffer and ((1 shl bits) - 1)
            }
        }
        // The bits that are left over have to be zero, so the text is not a truncated value.
        if (bits > 0 && (buffer and ((1 shl bits) - 1)) != 0) return null
        return output
    }

    /** Reads a UTF-8 text, refusing the bytes that are not valid UTF-8. */
    private fun decodeUtf8(bytes: ByteArray): String? = try {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        decoder.decode(ByteBuffer.wrap(bytes)).toString()
    } catch (failure: Exception) {
        null
    }

    /** Reads a JSON object, refusing everything else. */
    private fun parseObject(text: String): JsonObject? {
        val element = try {
            Json.parseToJsonElement(text)
        } catch (failure: Exception) {
            return null
        }
        return element as? JsonObject
    }

    // -------------------------------------------------------------- fields

    private fun JsonObject.requiredString(name: String): String {
        val primitive = this[name] as? JsonPrimitive
            ?: throw AcceptanceError("missing_field", "验收码缺少字段 $name。")
        if (!primitive.isString) {
            throw AcceptanceError("bad_field", "验收码的字段 $name 不是字符串。")
        }
        return primitive.content
    }

    private fun JsonObject.requiredInt(name: String): Int {
        val primitive = this[name] as? JsonPrimitive
            ?: throw AcceptanceError("missing_field", "验收码缺少字段 $name。")
        if (primitive.isString) {
            throw AcceptanceError("bad_field", "验收码的字段 $name 不是数字。")
        }
        return primitive.content.toIntOrNull()
            ?: throw AcceptanceError("bad_field", "验收码的字段 $name 不是整数。")
    }

    private fun JsonObject.optionalBoolean(name: String): Boolean {
        val element = this[name] ?: return false
        val primitive = element as? JsonPrimitive
            ?: throw AcceptanceError("bad_field", "验收码的字段 $name 不是布尔值。")
        if (primitive.isString) {
            throw AcceptanceError("bad_field", "验收码的字段 $name 不是布尔值。")
        }
        return when (primitive.content) {
            "true" -> true
            "false" -> false
            else -> throw AcceptanceError("bad_field", "验收码的字段 $name 不是布尔值。")
        }
    }
}
