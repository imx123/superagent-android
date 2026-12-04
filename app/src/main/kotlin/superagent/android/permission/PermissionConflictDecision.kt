package superagent.android.permission

import java.io.IOException
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import superagent.android.memory.candidate.MemoryBase64Url
import superagent.android.memory.candidate.MemoryInstallation
import superagent.android.memory.candidate.MemoryStatementCanonical
import superagent.android.memory.candidate.MemoryStatementKey
import superagent.android.node.NodeConnectionConfig
import superagent.android.node.NodeDigest
import superagent.android.node.NodeTls
import superagent.android.node.NodeUrls

/**
 * The bytes one decision of a person about a permission conflict is signed over.
 *
 * The form is fixed by the control plane: a JSON tuple of the version, the domain and the facts of the decision, in one
 * order. Every part that may hold a separator is a JSON string, so no two different decisions share one signature and a
 * signature of one decision may never be carried by another.
 *
 * **The domain label is its own.** It is not the label of a memory statement and not the label of a work intent, so a
 * signature a person made to remember something, or to hand words to the control plane, is not a signature that decides
 * a permission — whatever else it may be a signature of. The escaping of the strings is the very escaping the memory
 * statements are written with — the bytes are written exactly as `JSON.stringify` writes them — so a single difference
 * in the escaping can never make every signature of this device fail for a reason nobody could see.
 *
 * The scope key, the conflict, the version of the conflict, every branch, the choice and the instant are all part of
 * it. A signature that was kept can therefore not be replayed for another conflict, for another version of the same
 * conflict, for another set of branches, for another choice or at another time.
 */
internal object PermissionConflictDecisionCanonical {

    /** The version of this door this device speaks. */
    const val VERSION = 1

    /** The domain a signed decision belongs to. */
    const val DOMAIN = "superagent.permission.conflict-resolution.v1"

    /** The evidence the device asserts: the gesture on the trusted screen, under the key the operator registered. */
    const val EVIDENCE = "ui_interaction_session"

    /** The number of hexadecimal characters of the identity of a decision. */
    private const val IDENTITY_LENGTH = 32

    /** The bytes of one decision. */
    fun input(
        nodeId: String,
        installationId: String,
        keyId: String,
        resolutionId: String,
        scopeKey: String,
        conflictId: String,
        revision: Long,
        branchChangeIds: List<String>,
        choice: PermissionConflictChoice,
        createdAt: String,
    ): String {
        val parts = ArrayList<String>(13)
        parts += VERSION.toString()
        parts += MemoryStatementCanonical.jsonString(DOMAIN)
        parts += MemoryStatementCanonical.jsonString(nodeId)
        parts += MemoryStatementCanonical.jsonString(installationId)
        parts += MemoryStatementCanonical.jsonString(keyId)
        parts += MemoryStatementCanonical.jsonString(resolutionId)
        parts += MemoryStatementCanonical.jsonString(scopeKey)
        parts += MemoryStatementCanonical.jsonString(conflictId)
        parts += revision.toString()
        parts += "[" + branchChangeIds.joinToString(separator = ",") { MemoryStatementCanonical.jsonString(it) } + "]"
        parts += MemoryStatementCanonical.jsonString(choice.wire)
        parts += MemoryStatementCanonical.jsonString(EVIDENCE)
        parts += MemoryStatementCanonical.jsonString(createdAt)
        return "[" + parts.joinToString(separator = ",") + "]"
    }

    /**
     * The stable identity of one decision.
     *
     * It is derived from the conflict, the version the person saw, the branches and the choice, so a retry of the same
     * decision carries the same identity and the control plane answers it with the receipt of the first time. A
     * decision about another version of the conflict is another decision and is refused there.
     */
    fun resolutionId(
        conflictId: String,
        revision: Long,
        branchChangeIds: List<String>,
        choice: PermissionConflictChoice,
    ): String = "pcr-" + NodeDigest.sha256Hex(
        listOf(conflictId, revision.toString(), branchChangeIds.joinToString(separator = ","), choice.wire)
            .joinToString(separator = "|"),
    ).substring(0, IDENTITY_LENGTH)
}

/** What became of one decision this device sent. */
internal sealed interface PermissionConflictDecisionAnswer {

    /** The control plane wrote the decision down and answered with the receipt of it. */
    data class Accepted(
        val resolutionId: String,
        val conflictId: String,
        val choice: PermissionConflictChoice,
        val revision: Long,
        /** Whether the answer came from the ledger instead of a fresh acceptance. */
        val replayed: Boolean,
    ) : PermissionConflictDecisionAnswer

    /**
     * The control plane refused the decision with a stable code.
     *
     * `stale_conflict`, `branch_mismatch` and `conflict_not_found` say that the view the person decided on is not the
     * view that is there: the screen reads the conflict again and the person decides again. Nothing is applied here.
     */
    data class Refused(val code: String) : PermissionConflictDecisionAnswer

    /** The decision did not reach the control plane, or the answer was lost. The same decision may be sent again. */
    data object Unreachable : PermissionConflictDecisionAnswer

    /** The decision was never sent: the view the person decided on is not one this device may decide about. */
    data class NotSent(val code: String) : PermissionConflictDecisionAnswer
}

/** The door a device hands its decisions through. */
internal interface PermissionConflictDecisionTransport {
    fun submit(body: String): PermissionConflictDecisionAnswer
}

/**
 * The trusted request of one decision.
 *
 * **Three things are needed and none of them stands in for another.** The credential of the node says which device is
 * talking; the key of this installation — the very key the operator registered for the memory statements — says what
 * the person confirmed; and the gesture on the trusted screen is what the signature was made for. The request is built
 * and signed here and nowhere else, and the only caller is the confirmation of the private screen of the policy: it is
 * not reachable from a passive sync, from a push of a permission, from a command of the shell or from a model, because
 * none of them holds this object and none of them can open the screen.
 *
 * The device asserts the gesture; it does not assert a system authentication. The control plane reads the assertion
 * under the registered key and never claims to have verified a screen it cannot see.
 */
internal class PermissionConflictDecisionSender(
    private val nodeId: String,
    private val installation: MemoryInstallation,
    private val key: MemoryStatementKey,
    private val transport: PermissionConflictDecisionTransport,
    /** The instant of the confirmation, in the one form the control plane reads. */
    private val now: () -> String,
) {

    /**
     * Builds, signs and sends one decision about one conflict.
     *
     * A side that may not be chosen — because its real state is not known — is never signed: the request is not built at
     * all. The branches are sent sorted, exactly as the signature covers them, so the control plane compares the very
     * list the person saw.
     */
    fun send(
        conflict: PermissionConflictView,
        choice: PermissionConflictChoice,
    ): PermissionConflictDecisionAnswer {
        val branchIds = conflict.sortedBranchIds()
        if (branchIds.size != 2 || branchIds[0] == branchIds[1]) {
            return PermissionConflictDecisionAnswer.NotSent(CODE_SIDES_UNKNOWN)
        }
        if (choice != PermissionConflictChoice.KEEP_STRICTER) {
            val chosen = conflict.branches.first { it.changeId == branchIds[if (choice == PermissionConflictChoice.BRANCH_A) 0 else 1] }
            if (!chosen.selectable || chosen.effectiveAfter == null) {
                return PermissionConflictDecisionAnswer.NotSent(CODE_SIDE_NOT_SELECTABLE)
            }
        }
        if (!PermissionSyncWire.isIdentifier(conflict.conflictId) || conflict.scopeKey.isEmpty()) {
            return PermissionConflictDecisionAnswer.NotSent(CODE_SIDES_UNKNOWN)
        }
        val resolutionId = PermissionConflictDecisionCanonical.resolutionId(
            conflictId = conflict.conflictId,
            revision = conflict.revision,
            branchChangeIds = branchIds,
            choice = choice,
        )
        val createdAt = now()
        val input = PermissionConflictDecisionCanonical.input(
            nodeId = nodeId,
            installationId = installation.installationId,
            keyId = installation.keyId,
            resolutionId = resolutionId,
            scopeKey = conflict.scopeKey,
            conflictId = conflict.conflictId,
            revision = conflict.revision,
            branchChangeIds = branchIds,
            choice = choice,
            createdAt = createdAt,
        )
        val signature = try {
            MemoryBase64Url.encode(key.sign(input))
        } catch (failure: Exception) {
            return PermissionConflictDecisionAnswer.NotSent(CODE_KEY_UNAVAILABLE)
        }
        val body = encodeRequest(resolutionId, conflict, branchIds, choice, createdAt, signature)
        return transport.submit(body)
    }

    /** The body of one decision: exactly the fields the closed schema of the control plane names. */
    private fun encodeRequest(
        resolutionId: String,
        conflict: PermissionConflictView,
        branchIds: List<String>,
        choice: PermissionConflictChoice,
        createdAt: String,
        signature: String,
    ): String {
        val parts = ArrayList<String>(11)
        parts += "\"resolutionId\":" + PermissionSyncWire.jsonString(resolutionId)
        parts += "\"installationId\":" + PermissionSyncWire.jsonString(installation.installationId)
        parts += "\"keyId\":" + PermissionSyncWire.jsonString(installation.keyId)
        parts += "\"scopeKey\":" + PermissionSyncWire.jsonString(conflict.scopeKey)
        parts += "\"conflictId\":" + PermissionSyncWire.jsonString(conflict.conflictId)
        parts += "\"revision\":" + conflict.revision
        parts += "\"branchChangeIds\":" + PermissionSyncWire.jsonStringArray(branchIds)
        parts += "\"choice\":" + PermissionSyncWire.jsonString(choice.wire)
        parts += "\"userActionEvidence\":{\"type\":" +
            PermissionSyncWire.jsonString(PermissionConflictDecisionCanonical.EVIDENCE) + "}"
        parts += "\"createdAt\":" + PermissionSyncWire.jsonString(createdAt)
        parts += "\"signature\":" + PermissionSyncWire.jsonString(signature)
        return "{" + parts.joinToString(separator = ",") + "}"
    }

    companion object {
        /** The conflict the person saw does not carry its two sides, so there is nothing to decide about. */
        const val CODE_SIDES_UNKNOWN = "sides-unknown"

        /** The state of the chosen side is not known, so that side may not be chosen. */
        const val CODE_SIDE_NOT_SELECTABLE = "side-not-selectable"

        /** The key of this installation could not sign, so nothing was sent. */
        const val CODE_KEY_UNAVAILABLE = "key-unavailable"
    }
}

/**
 * The HTTPS door of the decisions of this device.
 *
 * The door carries the credential of the node and nothing else: the credential of the node proves that this device is
 * this device, and the key of the installation proves that the person of this device confirmed this decision. The two
 * never travel together. The endpoint is the origin of the configuration of the node and nothing else, redirects are
 * refused so the credential never reaches another host, and the certificate of the deployment is verified against the
 * platform trust store or against the leaf the operator pinned.
 */
internal class OkHttpPermissionConflictDecisionTransport(
    private val config: NodeConnectionConfig,
) : PermissionConflictDecisionTransport {

    private val client: OkHttpClient by lazy { buildClient(config) }

    override fun submit(body: String): PermissionConflictDecisionAnswer {
        val bytes = body.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BODY_BYTES) {
            return PermissionConflictDecisionAnswer.NotSent("body-too-large")
        }
        val request = Request.Builder()
            .url(resolutionsUrl())
            .header("Authorization", "Bearer ${config.credential}")
            .header("Accept", "application/json")
            .header("Cache-Control", "no-store")
            .header("Content-Type", "application/json")
            .post(bytes.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        return try {
            client.newCall(request).execute().use { response ->
                val text = readPrefix(response)
                when {
                    response.code == 200 || response.code == 201 -> accepted(text, response.code == 200)
                    response.code == 401 || response.code == 403 ->
                        PermissionConflictDecisionAnswer.Refused(codeOf(text) ?: CODE_UNAUTHORIZED)
                    response.code == 409 -> PermissionConflictDecisionAnswer.Refused(codeOf(text) ?: CODE_CONFLICT)
                    response.code == 400 || response.code == 404 || response.code == 405 ->
                        PermissionConflictDecisionAnswer.Refused(codeOf(text) ?: CODE_INVALID_REQUEST)
                    // A status that may pass is a failure that may pass: the decision stays unsent and may be sent again.
                    else -> PermissionConflictDecisionAnswer.Unreachable
                }
            }
        } catch (failure: IOException) {
            PermissionConflictDecisionAnswer.Unreachable
        }
    }

    /** The door of the decisions of this node. */
    private fun resolutionsUrl(): HttpUrl = NodeUrls.base(config).newBuilder()
        .addPathSegment("v1")
        .addPathSegment("nodes")
        .addPathSegment(config.nodeId)
        .addPathSegment("permissions")
        .addPathSegment("resolutions")
        .build()

    /** The receipt of an accepted decision. An answer that is not a receipt is not read as one. */
    private fun accepted(body: String, replayed: Boolean): PermissionConflictDecisionAnswer {
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: return PermissionConflictDecisionAnswer.Unreachable
        val resolutionId = root.text("resolutionId") ?: return PermissionConflictDecisionAnswer.Unreachable
        val conflictId = root.text("conflictId") ?: return PermissionConflictDecisionAnswer.Unreachable
        val choice = root.text("choice")?.let { PermissionConflictChoice.of(it) }
            ?: return PermissionConflictDecisionAnswer.Unreachable
        val revision = root.number("revision") ?: return PermissionConflictDecisionAnswer.Unreachable
        return PermissionConflictDecisionAnswer.Accepted(resolutionId, conflictId, choice, revision, replayed)
    }

    /** The stable code of a refusal of the control plane. */
    private fun codeOf(body: String): String? {
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val code = root.text("code") ?: return null
        return code.takeIf { it.matches(Regex("[a-z][a-z0-9_-]{0,79}")) }
    }

    /** Reads a bounded prefix of a response body, so a huge error page cannot exhaust memory. */
    private fun readPrefix(response: Response): String {
        val body = response.body ?: return ""
        return try {
            val stream = body.byteStream()
            val buffer = ByteArray(ERROR_BODY_LIMIT)
            var read = 0
            while (read < buffer.size) {
                val count = stream.read(buffer, read, buffer.size - read)
                if (count < 0) break
                read += count
            }
            String(buffer, 0, read, Charsets.UTF_8)
        } catch (failure: IOException) {
            ""
        }
    }

    companion object {
        /** The largest body of a decision. */
        const val MAX_BODY_BYTES = 32 * 1024

        private const val CODE_UNAUTHORIZED = "unauthorized"
        private const val CODE_CONFLICT = "conflict"
        private const val CODE_INVALID_REQUEST = "invalid-request"
        private const val ERROR_BODY_LIMIT = 8 * 1024
        private const val CONNECT_TIMEOUT_SECONDS = 10L
        private const val READ_TIMEOUT_SECONDS = 20L
        private const val WRITE_TIMEOUT_SECONDS = 15L
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun buildClient(config: NodeConnectionConfig): OkHttpClient {
            val builder = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(CONNECT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .readTimeout(READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .writeTimeout(WRITE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            val fingerprint = config.tlsFingerprint?.trim()
            if (!fingerprint.isNullOrEmpty()) {
                val trustManager = NodeTls.pinnedTrustManager(fingerprint)
                val context = NodeTls.sslContext(trustManager)
                builder.sslSocketFactory(context.socketFactory, trustManager)
            }
            return builder.build()
        }
    }
}

/** The text of a field, or null when the field is not a text. */
private fun JsonObject.text(name: String): String? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (!element.isString) return null
    return element.content
}

/** The number of a field, or null when the field is not a plain integer. */
private fun JsonObject.number(name: String): Long? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (element.isString) return null
    val text = element.content
    if (text.isEmpty() || !text.all { it in '0'..'9' }) return null
    return text.toLongOrNull()
}
