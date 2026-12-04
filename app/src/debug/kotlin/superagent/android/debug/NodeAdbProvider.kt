package superagent.android.debug

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import org.json.JSONObject
import superagent.android.node.NodeConnectionActivity
import superagent.android.node.NodeConnectionHost
import superagent.android.node.NodeCredentialState
import superagent.android.node.NodeCredentialStore
import superagent.android.node.NodeEnrollment
import superagent.android.node.NodeEnrollmentMeta
import superagent.android.node.NodeHostAction
import superagent.android.node.NodeProcess
import superagent.android.memory.candidate.MemoryCandidateStatus
import superagent.android.memory.candidate.MemoryCandidatePump
import superagent.android.memory.downlink.ApprovedMemoryRuntime
import superagent.android.memory.downlink.ApprovedMemorySyncHost
import superagent.android.permission.PermissionSyncRuntime
import superagent.android.worker.AndroidWorkerModelRoute
import superagent.android.worker.AndroidWorkerModelRouteValidator
import superagent.android.worker.AndroidWorkerModelState
import superagent.android.worker.AndroidWorkerModelStore
import java.io.ByteArrayOutputStream
import java.io.FileDescriptor
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicBoolean
import superagent.android.local.LocalTriggerCancelOutcome
import superagent.android.local.LocalTriggerJobs
import superagent.android.local.LocalTriggerModel
import superagent.android.local.LocalTriggerScheduleOutcome
import superagent.android.local.LocalTriggerScheduleRequest
import superagent.android.local.LocalTriggerState

/**
 * Debug only control surface of the node connection, reachable from `adb shell`.
 *
 * The surface is deliberately tiny. Every entry point checks the calling uid, so only the
 * shell user (`adb shell`, uid 2000) may talk to it, and the manifest demands the dump
 * permission on top of that. The provider never runs a command, never forwards an extra
 * to the user interface and never shows a secret: the answers are a small, sanitized
 * bundle with the connection state, the enrollment state and a result code.
 *
 * The credential is the one secret that has to reach the app. It never travels through an
 * argument, an extra, a file on the phone or the log. `content write` opens a pipe with
 * `openFile` and writes the JSON document into it, so the secret only exists in the
 * memory of the shell and of this process and ends up in the encrypted credential store.
 *
 * The second path provisions the worker model of the app. The bearer of the model
 * endpoint is a second secret and it takes the same route: it arrives through the pipe
 * of `content write`, it is sealed into the store of the model and it is never part of an
 * answer, of a log or of a file on the phone.
 */
class NodeAdbProvider : ContentProvider() {

    companion object {
        /** The uid of the shell user, the user `adb shell` runs as. */
        private const val SHELL_UID = 2000

        /** The only path this provider serves for the enrollment. */
        private const val ENROLLMENT_PATH = "/enrollment"

        /** The path that provisions the worker model of the app. */
        private const val WORKER_MODEL_PATH = "/worker-model"

        /** Upper bound of the JSON document that is accepted on the pipe. */
        private const val MAX_INPUT_BYTES = 8 * 1024

        /** How long a single poll waits before the deadline is checked again. */
        private const val POLL_INTERVAL_MS = 500

        /** Total time the pipe stays open before the write is given up. */
        private const val INPUT_TIMEOUT_MS = 20_000L

        /** Grace period that keeps the write end alive while the client detaches. */
        private const val CLOSE_GRACE_MS = 2_000L

        /** The fixed id of the rule of the demo of the local trigger. */
        private const val DEMO_RULE_ID = "debug.local-trigger.demo"

        /** The fixed synthetic prompt of the demo of the local trigger. */
        private const val DEMO_PROMPT =
            "This is a local trigger check of this device. Answer with the word done."

        /** The time the demo of the local trigger waits before it runs. */
        private const val DEMO_DELAY_MS = 3_000L

        /** The number of the outcomes the debug surface reports. */
        private const val MAX_REPORTED_OUTCOMES = 5

        private val provisioning = ProvisioningState()

        private val modelProvisioning = ProvisioningState()
    }

    override fun onCreate(): Boolean = true

    // --------------------------------------------------------------- calls

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        requireShell()
        return when (method) {
            "status" -> statusBundle()
            "connect" -> connectBundle()
            "pause" -> pauseBundle()
            "clear" -> clearBundle()
            "model-status" -> modelStatusBundle()
            "model-clear" -> modelClearBundle()
            "trigger-schedule" -> triggerScheduleBundle()
            "trigger-status" -> triggerStatusBundle()
            "permission-sync-status" -> permissionSyncStatusBundle()
            "phase6-status" -> Phase6AdbStatus.read(appContext())
            "memory-status" -> Bundle().apply {
                val state = ApprovedMemoryRuntime.snapshot()
                val candidates = MemoryCandidateStatus.snapshot()
                putString("phase", state.phase.wire)
                putString("code", state.code)
                putInt("approved", state.records)
                putLong("last_sync_at", state.lastSyncAt)
                putInt("pending_candidates", candidates.pending)
                putInt("submitted_candidates", candidates.submitted)
                putInt("needs_confirmation", candidates.needsConfirmation)
                putString("candidate_code", candidates.lastCode)
            }
            "memory-refresh" -> Bundle().apply {
                MemoryCandidatePump.wake()
                putBoolean("requested", ApprovedMemorySyncHost.current()?.requestSync() == true)
            }
            "trigger-cancel" -> triggerCancelBundle(arg)
            else -> throw IllegalArgumentException("Unsupported method: $method")
        }
    }

    override fun getType(uri: Uri): String {
        requireShell()
        if (uri.path == ENROLLMENT_PATH || uri.path == WORKER_MODEL_PATH) {
            return "application/octet-stream"
        }
        return "text/plain"
    }

    // --------------------------------------------------------------- files

    /**
     * Opens the enrollment pipe.
     *
     * The client gets the write end and writes the JSON document into it, the app reads
     * the read end on a single worker. Only the write mode is served, a read would hand
     * out the stored credential.
     */
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        requireShell()
        if (mode != "w" && mode != "wt") {
            throw FileNotFoundException("Only the write mode is supported")
        }
        return when (uri.path) {
            ENROLLMENT_PATH -> openEnrollmentPipe()
            WORKER_MODEL_PATH -> openWorkerModelPipe()
            else -> throw FileNotFoundException("Unknown path")
        }
    }

    // ------------------------------------------------------- unsupported

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? {
        requireShell()
        throw UnsupportedOperationException("The debug surface does not serve queries")
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        requireShell()
        throw UnsupportedOperationException("The debug surface does not serve inserts")
    }

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int {
        requireShell()
        throw UnsupportedOperationException("The debug surface does not serve updates")
    }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int {
        requireShell()
        throw UnsupportedOperationException("The debug surface does not serve deletes")
    }

    // -------------------------------------------------------------- state

    /**
     * The sanitized snapshot of the app.
     *
     * The state is the state of the service, not the state of the screen: a hidden
     * screen and a screen that is about to connect are not a running node. The values
     * never hold an endpoint, a node id, a bearer or a fingerprint.
     */
    private fun statusBundle(): Bundle {
        val context = appContext()
        val state = NodeConnectionHost.currentState(context)
        val credential = store().inspect()
        val bundle = Bundle()
        bundle.putString(
            "state",
            when {
                state.serviceRunning -> "running"
                state.connecting || state.queued -> "connecting"
                else -> "stopped"
            },
        )
        bundle.putBoolean("serviceRunning", state.serviceRunning)
        bundle.putString("status", sanitizeStatus(state.status))
        bundle.putBoolean("enrolled", credential == NodeCredentialState.Available)
        bundle.putBoolean("foreground", state.foreground)
        bundle.putBoolean("enrollmentPending", provisioning.pending)
        bundle.putBoolean("connectQueued", state.queued)
        bundle.putString("lastProvisioningResult", provisioning.lastResult)
        if (credential == NodeCredentialState.Unreadable) {
            bundle.putString("error", "credential_unreadable")
        }
        return bundle
    }

    /**
     * Asks for a connection.
     *
     * The service owns the connection. The request is applied right away when the
     * screen is visible, otherwise it is written into the preferences of the screen
     * and applied on its next `onStart`, because the platform forbids a background
     * start of the service.
     */
    private fun connectBundle(): Bundle {
        val context = appContext()
        val enrolled = store().inspect() == NodeCredentialState.Available
        val action = if (enrolled) {
            NodeConnectionHost.requestConnect(context)
        } else {
            NodeHostAction(applied = false, deferred = false, error = "not_enrolled")
        }
        val bundle = statusBundle()
        bundle.putBoolean("applied", action.applied)
        bundle.putBoolean("deferred", action.deferred)
        if (!enrolled) bundle.putString("error", "not_enrolled")
        action.error?.let { bundle.putString("error", it) }
        return bundle
    }

    /** Stops the service, the credential stays where it is. */
    private fun pauseBundle(): Bundle {
        val action = NodeConnectionHost.requestPause(appContext())
        val bundle = statusBundle()
        bundle.putBoolean("applied", action.applied)
        bundle.putBoolean("deferred", action.deferred)
        return bundle
    }

    /** Removes the local credential and stops the service. */
    private fun clearBundle(): Bundle {
        val action = NodeConnectionHost.requestClear(appContext())
        val bundle = statusBundle()
        bundle.putBoolean("applied", action.applied)
        bundle.putBoolean("cleared", action.cleared)
        return bundle
    }

    /**
     * Removes the local identifiers from a status text.
     *
     * The status of the service is generic, the redaction is the last guard that keeps
     * an address, a node id or a fingerprint out of the debug answer.
     */
    private fun sanitizeStatus(text: String): String {
        if (text.isEmpty()) return text
        var safe = text
        val meta: NodeEnrollmentMeta? = try {
            store().readMeta()
        } catch (failure: Exception) {
            null
        }
        val secrets = listOfNotNull(meta?.endpoint, meta?.nodeId, meta?.tlsFingerprint)
        for (secret in secrets) {
            if (secret.isNotEmpty()) safe = safe.replace(secret, "***")
        }
        return safe
    }

    // -------------------------------------------------------- provisioning

    /**
     * Creates the pipe of a single enrollment write.
     *
     * The client receives the write end, the app keeps the read end. Only one write may
     * be in flight, a second one is rejected instead of interleaving two documents.
     */
    private fun openEnrollmentPipe(): ParcelFileDescriptor =
        openPipe(provisioning, "node-adb-enrollment", "enrollment") { document ->
            provision(document)
        }

    /**
     * Creates the pipe of a single worker model write.
     *
     * The bearer of the model endpoint travels through this pipe, so the document never
     * reaches a file on the phone, an argument or the log.
     */
    private fun openWorkerModelPipe(): ParcelFileDescriptor =
        openPipe(modelProvisioning, "node-adb-worker-model", "worker model") { document ->
            provisionModel(document)
        }

    /**
     * Creates the pipe of a single write and hands the write end to the client.
     *
     * Only one write may be in flight, a second one is rejected instead of interleaving
     * two documents.
     */
    private fun openPipe(
        state: ProvisioningState,
        threadName: String,
        label: String,
        commit: (String) -> String,
    ): ParcelFileDescriptor {
        if (!state.inFlight.compareAndSet(false, true)) {
            throw FileNotFoundException("Another $label write is already in flight")
        }
        state.pending = true
        state.lastResult = "pending"
        val pipe = try {
            ParcelFileDescriptor.createPipe()
        } catch (failure: Exception) {
            state.inFlight.set(false)
            state.pending = false
            state.lastResult = "pipe_unavailable"
            throw FileNotFoundException("The $label pipe could not be created")
        }
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        // The client gets its own descriptor, so the pipe can be torn down on this side
        // without pulling the descriptor away from the client.
        val handed = try {
            ParcelFileDescriptor.dup(writeEnd.fileDescriptor)
        } catch (failure: Exception) {
            state.inFlight.set(false)
            state.pending = false
            state.lastResult = "pipe_unavailable"
            closeQuietly(readEnd)
            closeQuietly(writeEnd)
            throw FileNotFoundException("The $label pipe could not be prepared")
        }
        closeQuietly(writeEnd)
        val worker = Thread({ serveDocument(state, readEnd, handed, commit) }, threadName)
        worker.isDaemon = true
        worker.start()
        return handed
    }

    /**
     * Reads the document of the pipe on a single worker and commits it.
     *
     * The worker never runs on the main thread, it owns the whole document and the
     * credential store from that point on.
     */
    private fun serveDocument(
        state: ProvisioningState,
        readEnd: ParcelFileDescriptor,
        writeEnd: ParcelFileDescriptor,
        commit: (String) -> String,
    ) {
        val result = try {
            when (val outcome = readDocument(readEnd.fileDescriptor)) {
                is DocumentOutcome.Read -> commit(outcome.text)
                is DocumentOutcome.Failed -> outcome.code
            }
        } catch (failure: Exception) {
            // The worker must never die with the write still marked as in flight.
            "internal_error"
        } finally {
            closeQuietly(readEnd)
        }
        state.lastResult = result
        state.pending = false
        state.inFlight.set(false)
        // The client closes its own descriptor, the copy of this side is only released
        // after a short grace period, so a slow client never tears the pipe apart.
        try {
            Thread.sleep(CLOSE_GRACE_MS)
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        closeQuietly(writeEnd)
    }

    /**
     * Reads a bounded JSON document from the pipe.
     *
     * The read stops as soon as the top level object is complete, so the client does not
     * have to close its side. A poll timeout keeps a hanging client from blocking the
     * worker forever, and the total deadline gives up on a write that never arrives.
     */
    private fun readDocument(fd: FileDescriptor): DocumentOutcome {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(1024)
        val deadline = SystemClock.elapsedRealtime() + INPUT_TIMEOUT_MS
        val poll = StructPollfd()
        poll.fd = fd
        poll.events = OsConstants.POLLIN.toShort()
        while (true) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining <= 0L) return DocumentOutcome.Failed("timeout")
            val wait = minOf(POLL_INTERVAL_MS.toLong(), remaining).toInt()
            val ready = try {
                Os.poll(arrayOf(poll), wait)
            } catch (interrupted: InterruptedIOException) {
                continue
            } catch (failure: ErrnoException) {
                return DocumentOutcome.Failed("io_error")
            }
            if (ready <= 0) continue
            val read = try {
                Os.read(fd, chunk, 0, chunk.size)
            } catch (interrupted: InterruptedIOException) {
                continue
            } catch (failure: ErrnoException) {
                return DocumentOutcome.Failed("io_error")
            }
            if (read < 0) continue
            if (read == 0) return DocumentOutcome.Failed("truncated_input")
            if (buffer.size() + read > MAX_INPUT_BYTES) return DocumentOutcome.Failed("too_large")
            buffer.write(chunk, 0, read)
            val bytes = buffer.toByteArray()
            val end = findObjectEnd(bytes)
            if (end > 0) {
                return DocumentOutcome.Read(String(bytes, 0, end, StandardCharsets.UTF_8))
            }
        }
    }

    /**
     * Finds the end of the top level JSON object in the buffer.
     *
     * Returns the index behind the closing brace or -1 while the object is still
     * incomplete. Only the braces outside of a string are counted, so a brace inside a
     * value does not end the object.
     */
    private fun findObjectEnd(bytes: ByteArray): Int {
        var index = 0
        var depth = 0
        var started = false
        var inString = false
        var escaped = false
        while (index < bytes.size) {
            val character = bytes[index].toInt().toChar()
            if (inString) {
                when {
                    escaped -> escaped = false
                    character == '\\' -> escaped = true
                    character == '"' -> inString = false
                }
            } else {
                when (character) {
                    '"' -> inString = true
                    '{' -> {
                        depth++
                        started = true
                    }
                    '}' -> {
                        depth--
                        if (started && depth == 0) return index + 1
                    }
                }
            }
            index++
        }
        return -1
    }

    /**
     * Validates the document and commits it into the encrypted credential store.
     *
     * The endpoint and the fingerprint are checked with the validators of the screen, so
     * both entry points accept exactly the same values. The bearer is never logged, never
     * returned and never stored in clear text.
     */
    private fun provision(text: String): String {
        val document = try {
            JSONObject(text)
        } catch (failure: Exception) {
            return "malformed_json"
        }
        val endpoint = document.opt("endpoint") as? String ?: return "invalid_endpoint"
        val nodeId = document.opt("nodeId") as? String ?: return "invalid_node_id"
        val credential = document.opt("credential") as? String ?: return "invalid_credential"
        val fingerprint = when (val raw = document.opt("tlsFingerprint")) {
            null, JSONObject.NULL -> null
            is String -> {
                if (raw.isBlank()) {
                    null
                } else {
                    NodeConnectionActivity.validateFingerprint(raw) ?: return "invalid_fingerprint"
                }
            }
            else -> return "invalid_fingerprint"
        }
        val validEndpoint = NodeConnectionActivity.validateEndpoint(endpoint) ?: return "invalid_endpoint"
        val validNodeId = NodeConnectionActivity.validateNodeId(nodeId) ?: return "invalid_node_id"
        val validCredential = NodeConnectionActivity.validateCredential(credential) ?: return "invalid_credential"
        return try {
            synchronized(NodeConnectionHost.storeLock) {
                store().write(NodeEnrollment(validEndpoint, validNodeId, validCredential, fingerprint))
            }
            "ok"
        } catch (failure: Exception) {
            "store_error"
        }
    }

    /**
     * Validates the document of the worker model and commits it into the sealed store.
     *
     * The bearer of the endpoint is part of the document, so it is never logged, never
     * answered and never written to a file on the phone. It ends up in the encrypted
     * store of the app and nowhere else.
     */
    private fun provisionModel(text: String): String {
        val document = try {
            JSONObject(text)
        } catch (failure: Exception) {
            return "malformed_json"
        }
        val provider = AndroidWorkerModelRouteValidator.normalizeProvider(document.opt("provider") as? String)
            ?: return "invalid_provider"
        val model = AndroidWorkerModelRouteValidator.normalizeModel(document.opt("model") as? String)
            ?: return "invalid_model"
        val baseUrl = AndroidWorkerModelRouteValidator.normalizeBaseUrl(document.opt("baseUrl") as? String)
            ?: return "invalid_base_url"
        val apiKey = AndroidWorkerModelRouteValidator.normalizeApiKey(document.opt("apiKey") as? String)
            ?: return "invalid_api_key"
        val fingerprint = when (val raw = document.opt("tlsFingerprint")) {
            null, JSONObject.NULL -> null
            is String -> AndroidWorkerModelRouteValidator.normalizeFingerprint(raw) ?: return "invalid_fingerprint"
            else -> return "invalid_fingerprint"
        }
        if (AndroidWorkerModelRouteValidator.isControlPlane(appContext(), baseUrl)) {
            return "control_plane_url"
        }
        val route = AndroidWorkerModelRoute(provider, model, baseUrl, apiKey, fingerprint)
        return try {
            AndroidWorkerModelStore(appContext()).write(route)
            "ok"
        } catch (failure: Exception) {
            "store_error"
        }
    }

    /**
     * The sanitized state of the provisioned worker model.
     *
     * The bearer of the endpoint is never part of the answer, only the logical names
     * and the host of the endpoint are shown.
     */
    private fun modelStatusBundle(): Bundle {
        val context = appContext()
        val state = AndroidWorkerModelStore(context).inspect()
        val bundle = Bundle()
        bundle.putString(
            "modelState",
            when (state) {
                AndroidWorkerModelState.Available -> "configured"
                AndroidWorkerModelState.Unreadable -> "unreadable"
                AndroidWorkerModelState.Absent -> "absent"
            },
        )
        bundle.putBoolean("modelConfigured", state == AndroidWorkerModelState.Available)
        bundle.putBoolean("modelPending", modelProvisioning.pending)
        bundle.putString("lastModelProvisioningResult", modelProvisioning.lastResult)
        val meta = if (state == AndroidWorkerModelState.Available) {
            try {
                AndroidWorkerModelStore(context).readMeta()
            } catch (failure: Exception) {
                null
            }
        } else {
            null
        }
        bundle.putString("modelProvider", meta?.provider)
        bundle.putString("modelName", meta?.model)
        bundle.putString("modelHost", meta?.let { AndroidWorkerModelRouteValidator.hostOf(it.baseUrl) })
        bundle.putBoolean("modelPinned", meta?.tlsFingerprint != null)
        return bundle
    }

    /** Removes the provisioned worker model. */
    private fun modelClearBundle(): Bundle {
        AndroidWorkerModelStore(appContext()).clear()
        val bundle = modelStatusBundle()
        bundle.putBoolean("modelCleared", true)
        return bundle
    }

    // ------------------------------------------------------- local trigger

    /**
     * Schedules one occurrence of the fixed demo rule of this device.
     *
     * The rule of the demo is fixed: a short synthetic prompt and the deterministic local
     * model of the app, so the check runs without a remote model and without a provisioned
     * route. The occurrence runs through the same job of the platform and the same local task
     * controller as the production entry.
     *
     * The pending demo occurrences of this device are cancelled first, so the check can be
     * repeated without a leftover of an earlier run.
     */
    private fun triggerScheduleBundle(): Bundle {
        val context = appContext()
        cancelPendingDemoOccurrences(context)
        val outcome = LocalTriggerJobs.schedule(
            context,
            LocalTriggerScheduleRequest(
                ruleId = DEMO_RULE_ID,
                prompt = DEMO_PROMPT,
                model = LocalTriggerModel.FIXTURE,
                allowConfiguredTool = false,
                delayMillis = DEMO_DELAY_MS,
            ),
        )
        val bundle = Bundle()
        when (outcome) {
            is LocalTriggerScheduleOutcome.Scheduled -> {
                bundle.putBoolean("scheduled", true)
                bundle.putString("occurrenceId", outcome.occurrence.id)
                bundle.putString("ruleId", outcome.occurrence.ruleId)
                bundle.putLong("delayMillis", DEMO_DELAY_MS)
                bundle.putInt("jobId", outcome.jobId)
            }
            is LocalTriggerScheduleOutcome.Refused -> {
                bundle.putBoolean("scheduled", false)
                bundle.putString("error", outcome.reason)
            }
        }
        return bundle
    }

    /**
     * The state of the local triggers of this device.
     *
     * The answer names the number of the occurrences in every state and the last outcomes of
     * the ledger. It never carries a prompt, an answer of a model, an endpoint, a node id or a
     * bearer of this device.
     */
    private fun permissionSyncStatusBundle(): Bundle {
        val state = PermissionSyncRuntime.snapshot()
        return Bundle().apply {
            putString("phase", state.phase.wire)
            putString("code", state.code)
            putInt("pending", state.pending)
            putInt("conflicts", state.conflicts)
            putInt("skipped", state.skipped)
            putLong("revision", state.revision)
        }
    }

    private fun triggerStatusBundle(): Bundle {
        val context = appContext()
        val ledger = LocalTriggerJobs.ledger(context)
        // A claim of a process that is gone is an ambiguous death, so the status shows it as
        // abandoned instead of as a run that still waits.
        ledger.abandonForeignClaims(NodeProcess.bootId)
        val counts = ledger.counts()
        val bundle = Bundle()
        bundle.putInt("triggerScheduled", counts[LocalTriggerState.SCHEDULED] ?: 0)
        bundle.putInt("triggerClaimed", counts[LocalTriggerState.CLAIMED] ?: 0)
        bundle.putInt("triggerCompleted", counts[LocalTriggerState.COMPLETED] ?: 0)
        bundle.putInt("triggerFailed", counts[LocalTriggerState.FAILED] ?: 0)
        bundle.putInt("triggerSkipped", counts[LocalTriggerState.SKIPPED] ?: 0)
        bundle.putInt("triggerCancelled", counts[LocalTriggerState.CANCELLED] ?: 0)
        bundle.putInt("triggerAbandoned", counts[LocalTriggerState.ABANDONED] ?: 0)
        bundle.putStringArray(
            "triggerOutcomes",
            ledger.outcomes(MAX_REPORTED_OUTCOMES).map { outcome ->
                listOf(
                    outcome.occurrenceId,
                    outcome.ruleId,
                    outcome.state.wire,
                    instant(outcome.atMillis),
                    outcome.summary,
                ).joinToString(" ")
            }.toTypedArray(),
        )
        val modelState = AndroidWorkerModelStore(context).inspect()
        bundle.putString(
            "triggerModelState",
            when (modelState) {
                AndroidWorkerModelState.Available -> "configured"
                AndroidWorkerModelState.Unreadable -> "unreadable"
                AndroidWorkerModelState.Absent -> "absent"
            },
        )
        return bundle
    }

    /** Cancels one occurrence of this device. */
    private fun triggerCancelBundle(arg: String?): Bundle {
        val occurrenceId = arg?.trim().orEmpty()
        val bundle = Bundle()
        if (occurrenceId.isEmpty()) {
            bundle.putBoolean("cancelled", false)
            bundle.putString("error", "unknown-occurrence")
            return bundle
        }
        when (val outcome = LocalTriggerJobs.cancel(appContext(), occurrenceId)) {
            LocalTriggerCancelOutcome.Cancelled -> bundle.putBoolean("cancelled", true)
            LocalTriggerCancelOutcome.AlreadyCancelled -> {
                bundle.putBoolean("cancelled", true)
                bundle.putBoolean("alreadyCancelled", true)
            }
            LocalTriggerCancelOutcome.UnknownOccurrence -> {
                bundle.putBoolean("cancelled", false)
                bundle.putString("error", "unknown-occurrence")
            }
            LocalTriggerCancelOutcome.AlreadyFinished -> {
                bundle.putBoolean("cancelled", false)
                bundle.putString("error", "already-finished")
            }
            is LocalTriggerCancelOutcome.Refused -> {
                bundle.putBoolean("cancelled", false)
                bundle.putString("error", outcome.reason)
            }
        }
        return bundle
    }

    /** Cancels the demo occurrences of this device that still wait for their job. */
    private fun cancelPendingDemoOccurrences(context: Context) {
        val ledger = LocalTriggerJobs.ledger(context)
        ledger.occurrences()
            .filter { it.ruleId == DEMO_RULE_ID && ledger.stateOf(it.id) == LocalTriggerState.SCHEDULED }
            .forEach { occurrence -> LocalTriggerJobs.cancel(context, occurrence.id) }
    }

    /**
     * The moment of a moment of this device, as an instant in UTC.
     *
     * The text names no secret of this device and it is used by the debug surface only.
     */
    private fun instant(millis: Long): String {
        val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        format.timeZone = TimeZone.getTimeZone("UTC")
        return format.format(Date(millis))
    }

    // ------------------------------------------------------------- helper

    private fun requireShell() {
        val uid = Binder.getCallingUid()
        if (uid != SHELL_UID) {
            throw SecurityException("Only the shell user may use the debug surface")
        }
    }

    private fun appContext(): Context = requireNotNull(context).applicationContext

    private fun store(): NodeCredentialStore = NodeCredentialStore(appContext())

    private fun closeQuietly(descriptor: ParcelFileDescriptor) {
        try {
            descriptor.close()
        } catch (ignored: IOException) {
            // The descriptor is gone either way.
        }
    }
}

/** The state of the enrollment pipe, shared by the provider and its worker. */
private class ProvisioningState {
    /** Guards against a second document while one is still read. */
    val inFlight = AtomicBoolean(false)

    /** True while a document is read or committed. */
    @Volatile
    var pending = false

    /** The sanitized result of the last write. */
    @Volatile
    var lastResult = "none"
}

/** The outcome of reading the pipe. */
private sealed class DocumentOutcome {
    /** The complete JSON document. */
    class Read(val text: String) : DocumentOutcome()

    /** A sanitized error code, the document itself is never reported. */
    class Failed(val code: String) : DocumentOutcome()
}
