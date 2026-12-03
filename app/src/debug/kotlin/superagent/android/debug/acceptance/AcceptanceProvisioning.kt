package superagent.android.debug.acceptance

import android.content.Context
import superagent.android.node.NodeCredentialState
import superagent.android.node.NodeCredentialStore
import superagent.android.node.NodeEnrollment
import superagent.android.worker.AndroidWorkerModelRoute
import superagent.android.worker.AndroidWorkerModelState
import superagent.android.worker.AndroidWorkerModelStore

/**
 * What the preparation of a run did.
 *
 * The notes are written for the user and name what was written and what was kept. They never
 * carry a credential, a pairing code or a fingerprint.
 */
internal data class AcceptancePreparation(
    /** True when the node credential was written into the sealed store. */
    val enrollmentWritten: Boolean,
    /** True when the simulated model of the host was written into the sealed store. */
    val modelWritten: Boolean,
    /** True when a model configuration that is not ours was kept. */
    val modelKept: Boolean,
    /** The lines the summary shows below the result. */
    val notes: List<String>,
)

/**
 * The preparation of a run.
 *
 * The preparation writes into the real stores of the app: the sealed store of the node
 * credential and the sealed store of the worker model. The node service reads the credential
 * from that store on its own, so the acceptance exercises the same path as the real node and
 * never hands a secret through an intent.
 *
 * A previous run's matching credentials can be cleaned up before a new run. A configuration
 * without a matching acceptance record is preserved.
 */
internal class AcceptanceProvisioning(private val context: Context) {

    /**
     * Prepares the device for a run.
     *
     * @param pairing the code of the run.
     * @param useFixtureModel true when the user agreed to the simulated provider of the host.
     * @param useExistingModel true when the user agreed to the model configuration that is
     *   already on this device.
     */
    fun prepare(
        pairing: AcceptancePairing,
        useFixtureModel: Boolean,
        useExistingModel: Boolean,
    ): AcceptancePreparation {
        val notes = mutableListOf<String>()
        val ledger = AcceptanceLedger(context)
        val previous = ledger.read()
        if (previous != null && previous.runId != pairing.runId && previous.nodeId == pairing.nodeId) {
            // The identity of a node belongs to exactly one run, so a code that reuses the
            // identity of another run is a replay and is refused.
            throw AcceptanceError(
                "node_id_reused",
                "这个节点 ID 已经属于另一次验收运行，调试包拒绝复用它。请让主机为本次运行换一个节点 ID。",
            )
        }
        val sameRun = previous?.takeIf { it.runId == pairing.runId }
        if (sameRun != null && (sameRun.endpoint != pairing.endpoint ||
                sameRun.nodeId != pairing.nodeId || sameRun.fingerprint != pairing.fingerprint)) {
            throw AcceptanceError("pairing_changed", "同一轮的主机或凭据标识已变化，请使用新一轮验收码。")
        }
        if (previous != null && sameRun == null) clearOwned(previous)
        val willWriteEnrollment = NodeCredentialStore(context).inspect() == NodeCredentialState.Absent
        val willWriteFixture = pairing.fixtureModel && useFixtureModel &&
            AndroidWorkerModelStore(context).inspect() == AndroidWorkerModelState.Absent
        val record = AcceptanceLedgerRecord(
            runId = pairing.runId,
            endpoint = pairing.endpoint,
            nodeId = pairing.nodeId,
            fingerprint = pairing.fingerprint,
            modelProvisioned = willWriteFixture || sameRun?.modelProvisioned == true,
            enrollmentProvisioned = willWriteEnrollment || sameRun?.enrollmentProvisioned == true,
            finished = false,
            startedAt = System.currentTimeMillis(),
        )
        // Record ownership before writing so a stopped or interrupted setup can be cleaned up.
        ledger.write(record)
        val enrollmentWritten = prepareEnrollment(pairing, notes)
        val model = prepareModel(pairing, useFixtureModel, useExistingModel, notes)
        return AcceptancePreparation(
            enrollmentWritten = enrollmentWritten,
            modelWritten = model.written,
            modelKept = model.kept,
            notes = notes,
        )
    }

    /**
     * Writes the node credential of the run into the sealed store.
     *
     * The store of the app is the real one, so the node service of the app uses it as it uses
     * any other credential. A credential of another run is never replaced, because replacing it
     * would destroy the credential of that other run and the key that seals it.
     */
    private fun prepareEnrollment(pairing: AcceptancePairing, notes: MutableList<String>): Boolean {
        val store = NodeCredentialStore(context)
        return when (store.inspect()) {
            NodeCredentialState.Unreadable -> throw AcceptanceError(
                "enrollment_unreadable",
                "本机已有节点凭据但无法解密，调试包保留了这份配置。",
            )
            NodeCredentialState.Absent -> {
                store.write(
                    NodeEnrollment(
                        endpoint = pairing.endpoint,
                        nodeId = pairing.nodeId,
                        credential = pairing.credential,
                        tlsFingerprint = pairing.fingerprint,
                    ),
                )
                notes += "已把本次验收的节点凭据写入本机加密存储。"
                true
            }
            NodeCredentialState.Available -> {
                val existing = try {
                    store.read()
                } catch (failure: Exception) {
                    null
                } ?: throw AcceptanceError(
                    "enrollment_unreadable",
                    "本机已有节点凭据但无法解密，调试包拒绝覆盖它。",
                )
                val same = existing.endpoint == pairing.endpoint &&
                    existing.nodeId == pairing.nodeId &&
                    existing.credential == pairing.credential &&
                    existing.tlsFingerprint == pairing.fingerprint
                if (!same) {
                    throw AcceptanceError(
                        "enrollment_conflict",
                        "本机已有无法归属到当前验收记录的节点凭据，调试包保留了这份配置。",
                    )
                }
                notes += "本机凭据与本次验收完全一致，没有重复写入。"
                false
            }
        }
    }

    /**
     * Writes the model of the run into the sealed store of the worker model.
     *
     * The simulated provider of the host is only written when this device has no model at all
     * and the user agreed to it. A model configuration of another provider is never replaced.
     * The route of the simulated provider points at the origin of the node and it uses the
     * fingerprint of the pairing code, so the very same certificate is pinned for the model
     * transport as well.
     */
    private fun prepareModel(
        pairing: AcceptancePairing,
        useFixtureModel: Boolean,
        useExistingModel: Boolean,
        notes: MutableList<String>,
    ): ModelPreparation {
        val store = AndroidWorkerModelStore(context)
        val fixture = fixtureRoute(pairing)
        return when (store.inspect()) {
            AndroidWorkerModelState.Unreadable -> {
                notes += "本机模型配置无法解密，没有改动它；依赖模型的步骤只能人工验证。"
                ModelPreparation(written = false, kept = false)
            }
            AndroidWorkerModelState.Absent -> {
                if (!useFixtureModel) {
                    notes += "本机没有模型配置，没有写入模拟模型；依赖模型的步骤只能人工验证。"
                    ModelPreparation(written = false, kept = false)
                } else if (!pairing.fixtureModel) {
                    notes += "本次验收码没有声明模拟模型，没有写入模型配置；依赖模型的步骤只能人工验证。"
                    ModelPreparation(written = false, kept = false)
                } else {
                    store.write(fixture)
                    notes += "已写入主机提供的模拟模型" +
                        "（provider=${AcceptancePairing.FIXTURE_PROVIDER}，model=${AcceptancePairing.FIXTURE_MODEL}）。"
                    ModelPreparation(written = true, kept = false)
                }
            }
            AndroidWorkerModelState.Available -> {
                val existing = try {
                    store.read()
                } catch (failure: Exception) {
                    null
                }
                if (existing != null && sameRoute(existing, fixture)) {
                    notes += "本机模型配置与本次验收一致，没有重复写入。"
                    ModelPreparation(written = false, kept = false)
                } else {
                    // The debug build keeps a model configuration it does not own.
                    notes += "本机已有其他模型配置" +
                        "（provider=${existing?.provider ?: "?"}，model=${existing?.model ?: "?"}），调试包没有覆盖它。"
                    notes += if (useExistingModel) {
                        "本次验收使用这个已有模型。"
                    } else {
                        "如需用它，请勾选“使用本机已有模型”后再开始验收。"
                    }
                    ModelPreparation(written = false, kept = true)
                }
            }
        }
    }

    fun finish(runId: String) {
        val ledger = AcceptanceLedger(context)
        val record = ledger.read()?.takeIf { it.runId == runId } ?: return
        clearOwned(record)
        ledger.write(record.copy(finished = true))
    }

    fun clearOwned(record: AcceptanceLedgerRecord) {
        val credentials = NodeCredentialStore(context)
        val enrollment = runCatching { credentials.read() }.getOrNull()
        val models = AndroidWorkerModelStore(context)
        val model = runCatching { models.read() }.getOrNull()
        if (record.ownsFixture(model, enrollment)) models.clear()
        if (record.ownsEnrollment(enrollment)) credentials.clear()
    }

    /** The route of the simulated provider of the host. */
    private fun fixtureRoute(pairing: AcceptancePairing): AndroidWorkerModelRoute = AndroidWorkerModelRoute(
        provider = AcceptancePairing.FIXTURE_PROVIDER,
        model = AcceptancePairing.FIXTURE_MODEL,
        baseUrl = pairing.fixtureBaseUrl,
        apiKey = pairing.credential,
        tlsFingerprint = pairing.fingerprint,
    )

    /** True when two routes are the very same route. */
    private fun sameRoute(left: AndroidWorkerModelRoute, right: AndroidWorkerModelRoute): Boolean =
        left.provider == right.provider &&
            left.model == right.model &&
            left.baseUrl == right.baseUrl &&
            left.apiKey == right.apiKey &&
            left.tlsFingerprint == right.tlsFingerprint

    private data class ModelPreparation(val written: Boolean, val kept: Boolean)
}
