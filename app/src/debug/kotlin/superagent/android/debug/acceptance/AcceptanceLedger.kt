package superagent.android.debug.acceptance

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import superagent.android.node.NodeEnrollment
import superagent.android.worker.AndroidWorkerModelRoute

/**
 * What the debug build remembers about the acceptance runs it made.
 *
 * The record names the run that owns the node credential of this device, so a later run can
 * tell whether the credential it finds belongs to it. The record holds no secret: the run id,
 * the origin, the identity of the node and the fingerprint are the same values the pairing
 * code carried, and the credential itself never reaches this file.
 */
internal data class AcceptanceLedgerRecord(
    /** The id of the run that wrote the credential. */
    val runId: String,
    /** The origin the credential was written for. */
    val endpoint: String,
    /** The identity of the node the credential belongs to. */
    val nodeId: String,
    /** The fingerprint the credential was written with. */
    val fingerprint: String,
    /** True when the simulated model of the host was written for this run. */
    val modelProvisioned: Boolean,
    /** False while the run is still going on. */
    val finished: Boolean,
    /** When the run started, in the clock of the device. */
    val startedAt: Long,
    val enrollmentProvisioned: Boolean = true,
) {
    fun ownsEnrollment(enrollment: NodeEnrollment?): Boolean =
        enrollmentProvisioned && enrollment != null && enrollment.endpoint == endpoint && enrollment.nodeId == nodeId &&
            enrollment.tlsFingerprint == fingerprint

    fun ownsFixture(model: AndroidWorkerModelRoute?, enrollment: NodeEnrollment?): Boolean {
        if (!modelProvisioned || model == null) return false
        if (model.provider != AcceptancePairing.FIXTURE_PROVIDER || model.model != AcceptancePairing.FIXTURE_MODEL ||
            model.baseUrl != endpoint + AcceptancePairing.FIXTURE_MODEL_PATH || model.tlsFingerprint != fingerprint
        ) return false
        return !ownsEnrollment(enrollment) || model.apiKey == enrollment?.credential
    }
}

/**
 * The file of the debug build that records the acceptance runs.
 *
 * The file lives in the private directory of the app without a backup, so it never leaves the
 * device and never travels into a backup of another install. It is written to a staging file
 * and renamed afterwards, so an interrupted write never leaves half a record behind.
 */
internal class AcceptanceLedger(context: Context) {

    private val appContext = context.applicationContext
    private val file = File(appContext.noBackupFilesDir, FILE_NAME)
    private val stagingFile = File(appContext.noBackupFilesDir, STAGING_FILE_NAME)

    /** The record of the last run, or null when this device never made one. */
    fun read(): AcceptanceLedgerRecord? {
        if (!file.isFile) return null
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (failure: IOException) {
            return null
        }
        val root = try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (failure: Exception) {
            null
        } ?: return null
        val runId = root.string("runId") ?: return null
        val endpoint = root.string("endpoint") ?: return null
        val nodeId = root.string("nodeId") ?: return null
        val fingerprint = root.string("fingerprint") ?: return null
        return AcceptanceLedgerRecord(
            runId = runId,
            endpoint = endpoint,
            nodeId = nodeId,
            fingerprint = fingerprint,
            modelProvisioned = root.boolean("modelProvisioned") ?: false,
            finished = root.boolean("finished") ?: false,
            startedAt = root.long("startedAt") ?: 0L,
            enrollmentProvisioned = root.boolean("enrollmentProvisioned") ?: true,
        )
    }

    /** Writes the record of a run. */
    fun write(record: AcceptanceLedgerRecord) {
        val document = buildJsonObject {
            put("runId", record.runId)
            put("endpoint", record.endpoint)
            put("nodeId", record.nodeId)
            put("fingerprint", record.fingerprint)
            put("modelProvisioned", record.modelProvisioned)
            put("finished", record.finished)
            put("startedAt", record.startedAt)
            put("enrollmentProvisioned", record.enrollmentProvisioned)
        }
        writeAtomically(document.toString())
    }

    /** Removes the record, for example after the credentials of the run were cleared. */
    fun clear() {
        file.delete()
        stagingFile.delete()
    }

    private fun writeAtomically(payload: String) {
        stagingFile.delete()
        try {
            FileOutputStream(stagingFile).use { output ->
                output.write(payload.toByteArray(Charsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
        } catch (failure: IOException) {
            stagingFile.delete()
            throw failure
        }
        if (!stagingFile.renameTo(file)) {
            stagingFile.delete()
            throw IOException("Unable to persist the acceptance record")
        }
    }

    private fun JsonObject.string(name: String): String? {
        val primitive = this[name] as? JsonPrimitive ?: return null
        if (!primitive.isString) return null
        return primitive.content
    }

    private fun JsonObject.boolean(name: String): Boolean? {
        val primitive = this[name] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return when (primitive.content) {
            "true" -> true
            "false" -> false
            else -> null
        }
    }

    private fun JsonObject.long(name: String): Long? {
        val primitive = this[name] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.content.toLongOrNull()
    }

    private companion object {
        const val FILE_NAME = "acceptance_ledger.v1"
        const val STAGING_FILE_NAME = "acceptance_ledger.v1.staging"
    }
}
