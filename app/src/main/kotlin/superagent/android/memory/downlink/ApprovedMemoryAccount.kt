package superagent.android.memory.downlink

import android.content.Context
import java.net.URI
import superagent.android.memory.candidate.MemoryInstallationStore
import superagent.android.memory.candidate.MemoryStatementSigner
import superagent.android.node.NodeConnectionConfig
import superagent.android.node.NodeCredentialStore
import superagent.android.node.NodeDigest
import superagent.android.node.NodeTls
import superagent.android.policy.PolicyAppScope

/**
 * Local proof that an approved-memory cache belongs to one authenticated pairing and
 * the current installation key. Never reopen the previous endpoint/node-only cache:
 * it cannot prove which installation populated it.
 */
internal class ApprovedMemoryAccount private constructor(
    val nodeId: String,
    val partition: String,
    private val connection: NodeConnectionConfig,
) {
    /** A pairing change (including bearer rotation) stops any already-running task. */
    fun matches(config: NodeConnectionConfig): Boolean = connection == config

    fun sameEnrollment(other: ApprovedMemoryAccount?): Boolean =
        other != null && partition == other.partition && connection == other.connection

    fun mayReadNow(context: Context): Boolean {
        if (!sameEnrollment(current(context))) return false
        val state = ApprovedMemoryRuntime.snapshot()
        return !(state.partitionKey == partition &&
            state.code == OkHttpApprovedMemoryTransport.CODE_UNAUTHORIZED)
    }

    companion object {
        fun current(context: Context): ApprovedMemoryAccount? = runCatching {
            val sealed = NodeCredentialStore(context).readBound() ?: return@runCatching null
            val saved = sealed.enrollment
            val installation = MemoryInstallationStore.open(context).read() ?: return@runCatching null
            // A missing, replaced or invalidated Android KeyStore key is not a pairing.
            if (MemoryStatementSigner().keyId() != installation.keyId) return@runCatching null
            from(
                NodeConnectionConfig(saved.endpoint, saved.nodeId, saved.credential, saved.tlsFingerprint),
                installation.installationId,
                installation.keyId,
                sealed.epoch,
            )
        }.getOrNull()

        fun from(
            config: NodeConnectionConfig,
            installationId: String,
            keyId: String,
            enrollmentEpoch: String,
        ): ApprovedMemoryAccount {
            val endpoint = URI(config.endpoint)
            require(endpoint.scheme.equals("https", ignoreCase = true) && !endpoint.host.isNullOrBlank() &&
                endpoint.rawUserInfo == null && endpoint.rawQuery == null && endpoint.rawFragment == null &&
                (endpoint.port == -1 || endpoint.port in 1..65535))
            val origin = PolicyAppScope.originOf(config.endpoint)
            val endpointPath = endpoint.rawPath.orEmpty().trimEnd('/')
            val fingerprint = requireNotNull(config.tlsFingerprint?.let(NodeTls::normalizeFingerprint))
            require(config.credential.isNotBlank() && enrollmentEpoch.matches(Regex("[a-f0-9]{64}")))
            require(listOf(config.nodeId, installationId, keyId).all {
                it.matches(Regex("[A-Za-z0-9][A-Za-z0-9_.:-]{0,191}"))
            })
            val partition = NodeDigest.sha256Hex(
                listOf("superagent.approved.memory.partition.v2", origin, config.nodeId,
                    endpointPath, fingerprint, installationId, keyId, enrollmentEpoch).joinToString("\n"),
            )
            return ApprovedMemoryAccount(config.nodeId, partition, config)
        }
    }
}

