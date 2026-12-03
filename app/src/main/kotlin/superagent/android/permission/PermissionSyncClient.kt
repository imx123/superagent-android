package superagent.android.permission

import java.util.concurrent.atomic.AtomicBoolean
import superagent.android.node.NodeConnectionConfig
import superagent.android.policy.PolicyCapability
import superagent.android.policy.PolicyChange
import superagent.android.policy.PolicyEffect
import superagent.android.policy.PolicyEvaluation
import superagent.android.policy.PolicySessionKey
import superagent.android.policy.PolicySessionNamespace
import superagent.android.policy.PolicyStore
import superagent.android.policy.PolicyWriteResult

/**
 * The policy of the account of this device, as the sync sees it.
 *
 * The bridge reads the durable log of the policy and writes the decisions of the control
 * plane into it. It never grants anything: the only write it offers takes a permission away.
 */
internal interface PermissionSyncPolicy {

    /** The changes of the policy of the account, oldest first. */
    fun changes(): List<PolicyChange>

    /** The change that decides one capability of one session, or null when there is none. */
    fun decidingChange(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String?,
    ): PolicyChange?

    /** The subjects the local policy allows for one capability of one session. */
    fun allowedSubjects(session: PolicySessionKey, capability: PolicyCapability): List<String>

    /** Takes one capability of one session away, because the control plane decided so. */
    fun revokeByControlPlane(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String?,
    ): Boolean
}

/**
 * The work of this device that a permission of the control plane reaches.
 *
 * The bridge only interrupts a session of the control plane that this device really runs, so
 * a permission of another session never stops the work of this one.
 */
internal interface PermissionSyncWorker {

    /** True when this device really owns the session of the control plane. */
    fun owns(sessionId: String): Boolean

    /** Interrupts the turn that runs right now in the session. */
    fun interrupt(sessionId: String): Boolean
}

/**
 * The client of the permission sync of one account of one control plane.
 *
 * The client is a convergence client of its own: it lives next to the node and not inside
 * it. The node keeps running when the sync fails, and the sync never takes a permission of
 * this device away because the control plane could not be reached.
 *
 * **The order of a round is fixed.** The changes of the user are read first, then the state
 * of the control plane is pulled, and only then the changes are sent. The reconciliation
 * comes before the submission, so the control plane knows this device before it accepts a
 * change of it, and the base of every change is the version this device really knows.
 *
 * **The local permissions stay in force.** A version of the schema the control plane does not
 * speak blocks the sync and nothing else. A refusal of the credential, a signature that does
 * not hold and an identity that does not match fail closed: the expansions of this device
 * that cannot be verified are taken away and the work that depends on them is stopped, and
 * the sessions and the tasks that hold a permission of their own are not touched.
 *
 * **Only a narrowing is applied to this device.** A change of the control plane may take a
 * permission away; it never grants one, because a remote result may not carry more than the
 * role, the Mandate and the ticket of the work allow.
 */
internal class PermissionSyncClient(
    /** The connection of the node this device is. */
    private val config: NodeConnectionConfig,
    /** The durable state of the sync of this account. */
    private val store: PermissionSyncStore,
    /** The transport of the sync. */
    private val transport: PermissionSyncTransport,
    /** The policy of the account of this device. */
    private val policy: PermissionSyncPolicy,
    /** The work of this device that a permission of the control plane reaches. */
    private val worker: PermissionSyncWorker? = null,
    /** The partition this client writes. */
    private val partition: String,
) : AutoCloseable {

    companion object {
        /** The time the client waits between two rounds when everything went well. */
        const val POLL_MILLIS = 30_000L

        /** The time the client waits before it tries again after a failure of the network. */
        const val RETRY_MILLIS = 5_000L

        /** The largest number of changes that are sent in one batch. */
        const val BATCH_LIMIT = 64

        /** The largest number of change identities that are asked for in one pull. */
        const val CONFIRM_QUERY_LIMIT = 32

        /** The code of a sync that is blocked by a refusal of the control plane. */
        const val CODE_UNAUTHORIZED = OkHttpPermissionSyncTransport.CODE_UNAUTHORIZED

        /** The code of a route the control plane does not know. */
        const val CODE_ROUTE_NOT_FOUND = OkHttpPermissionSyncTransport.CODE_NOT_FOUND

        /** The code of a version of the schema the control plane does not speak. */
        val CODE_SCHEMA_INCOMPATIBLE = PermissionOutcomeCode.SCHEMA_INCOMPATIBLE.wire

        /** The code of an epoch that the control plane does not know any more. */
        val CODE_STALE_EPOCH = PermissionOutcomeCode.STALE_INSTALLATION_EPOCH.wire

        /** The code of a conflict that waits for the user. */
        val CODE_CONFLICT = PermissionOutcomeCode.CONFLICT_PENDING_USER.wire

        /** The code of a history that lost entries. */
        const val CODE_HISTORY_GAP = "history-gap"

        /** The code of a control plane that could not be reached. */
        const val CODE_UNREACHABLE = "unreachable"

        /** The code of a client of the same account that is already running. */
        const val CODE_ALREADY_RUNNING = "already-running"

        /** The code of a round that failed inside this device. */
        const val CODE_INTERNAL = "internal-error"

        private const val SHUTDOWN_JOIN_MILLIS = 500L
    }

    /** The capture of the changes of the user. */
    private val capture = PermissionSyncCapture(config.nodeId)

    /** True while the client runs. */
    private val running = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)

    /** The thread of the client. */
    private var thread: Thread? = null

    /** The identity of this client, for the claim of the partition. */
    private val owner: Long = System.nanoTime()

    /** The phase the client is in. */
    @Volatile
    private var phase: PermissionSyncPhase = PermissionSyncPhase.IDLE

    /** The code of the reason why the client is in this phase. */
    @Volatile
    private var code: String = ""

    /**
     * The number of changes of the user that the wire cannot carry.
     *
     * A change that the wire has no shape for is not sent and not forgotten: it is counted,
     * so the state of the sync says that there is something the user did that this device
     * could not hand to the control plane.
     */
    @Volatile
    private var skipped: Int = 0

    /**
     * Starts the client.
     *
     * The client writes the state of one account, so two clients of the same account never
     * write it at the same time: the second one of an account that is already written does
     * not start.
     *
     * The start never waits for the network and never blocks the caller: the round of the
     * client runs on a thread of its own.
     */
    @Synchronized
    fun start(): Boolean {
        if (closed.get()) return false
        if (!PermissionSyncRuntime.claim(partition, owner)) {
            // Another client of the same account is running. This one does not write the
            // state of that account, so the two never fight over it.
            phase = PermissionSyncPhase.IDLE
            code = CODE_ALREADY_RUNNING
            publish()
            return false
        }
        if (!running.compareAndSet(false, true)) return true
        thread = Thread({
            try {
                loop()
            } finally {
                PermissionSyncRuntime.release(partition, owner)
            }
        }, "superagent-permission-sync").apply {
            isDaemon = true
            start()
        }
        return true
    }

    /** Stops the client. The round that runs right now ends with the next check. */
    @Synchronized
    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        running.set(false)
        transport.cancel()
        thread?.interrupt()
        thread?.join(SHUTDOWN_JOIN_MILLIS)
    }

    /** The state of the sync, as it is right now. */
    fun state(): PermissionSyncState = PermissionSyncState(
        phase = phase,
        code = code,
        pending = store.pending().size,
        conflicts = store.conflicts().size,
        skipped = skipped,
        revision = store.pullCursor(),
        epoch = store.installationEpoch(),
    )

    /**
     * Runs one round of the sync.
     *
     * The round is the whole work of the client: the changes of the user are read, the state
     * of the control plane is pulled and the changes are sent. The thread of the client runs
     * it, and a check runs it as well, so the work can be read without a network and without
     * a thread.
     */
    internal fun runRound(): Long = round()

    /**
     * The loop of the client.
     *
     * A round that fails never takes the client down and never takes the node down: the
     * failure is remembered and the next round tries again.
     */
    private fun loop() {
        while (running.get()) {
            var delay = POLL_MILLIS
            try {
                delay = round()
            } catch (failure: Exception) {
                // The round failed. The permissions of this device stay as they are.
                code = CODE_INTERNAL
                publish()
            }
            if (!running.get()) return
            sleep(delay)
        }
    }

    /**
     * One round of the sync.
     *
     * The changes of the user are read, then the state of the control plane is pulled, and
     * then the changes are sent. The pull comes first, so the control plane knows this
     * device before it accepts a change of it.
     */
    private fun round(): Long {
        phase = PermissionSyncPhase.SYNCING
        publish()
        captureUserChanges()
        if (!pullState() || closed.get()) return RETRY_MILLIS
        pushChanges()
        // A sync that was blocked during the round stays blocked: the reason it was blocked
        // is the reason the user has to see.
        if (phase != PermissionSyncPhase.BLOCKED) {
            phase = if (store.conflicts().isNotEmpty()) PermissionSyncPhase.CONFLICT else PermissionSyncPhase.IDLE
            if (phase == PermissionSyncPhase.CONFLICT) code = CODE_CONFLICT
        }
        publish()
        return POLL_MILLIS
    }

    // --------------------------------------------------------------- capture

    /**
     * Reads the changes of the user and puts the ones that wait to be sent in the queue.
     *
     * The log of the policy is the one source: it is on the disk before the screen of the
     * policy answers the user, so a process that dies between the two loses nothing.
     */
    private fun captureUserChanges() {
        val changes = policy.changes()
        val cursor = store.policyCursor()
        val pending = store.pending()
        val nextSeq = store.lastDeviceSeq() + 1L
        val result = capture.capture(
            changes = changes,
            cursor = cursor,
            epoch = store.installationEpoch(),
            pending = pending,
            chains = store.chains(),
            nextSeq = nextSeq,
            capacity = PermissionSyncStore.MAX_PENDING - pending.size,
        )
        // The changes are written to the disk before the cursor moves, so a change that was
        // made while the device was offline is never forgotten by a crash of the process.
        for (record in result.records) {
            store.enqueue(record)
        }
        skipped = result.skipped.size
        store.advancePolicyCursor(result.cursor)
    }

    // ------------------------------------------------------------------ pull

    /**
     * Reads the state of the control plane.
     *
     * The answer holds the whole state, the changes since the cursor of this device and every
     * open conflict. The identities of the changes that wait to be sent are asked for as
     * well, so a change that fell out of the recent confirmations is still confirmed.
     */
    private fun pullState(): Boolean {
        val epoch = store.installationEpoch()
        val after = store.pullCursor()
        // The identities of the changes that wait the longest are asked for, so a change that
        // fell out of the recent confirmations of the control plane is confirmed as well.
        val known = store.pending().map { it.changeId }.take(CONFIRM_QUERY_LIMIT)
        val answer = transport.pull(config.nodeId, epoch, after, known)
        if (closed.get()) return false
        return when (answer) {
            is PermissionSyncAnswer.Ok -> {
                if (answer.value.installationEpoch != epoch || answer.value.after != after) {
                    block(OkHttpPermissionSyncTransport.CODE_PROTOCOL)
                    return false
                }
                if (answer.value.revision < after) {
                    block(CODE_HISTORY_GAP)
                    return false
                }
                applyPull(answer.value)
                store.advancePullCursor(answer.value.revision)
                store.observeDeviceSeq(answer.value.lastDeviceSeq)
                code = if (answer.value.gap) CODE_HISTORY_GAP else ""
                true
            }
            is PermissionSyncAnswer.Refused -> {
                if (answer.code == CODE_UNAUTHORIZED) failClosed(answer.code) else block(answer.code)
                false
            }
            PermissionSyncAnswer.Unreachable -> {
                code = CODE_UNREACHABLE
                publish()
                false
            }
        }
    }

    /**
     * Applies the answer of a pull.
     *
     * The state of the permission objects and the open conflicts are remembered, the changes
     * that wait to be sent and that the control plane has confirmed are taken out of the
     * queue, the narrowings of the control plane are applied to this device and the work that
     * depends on them is stopped.
     */
    private fun applyPull(response: PermissionPullResponse) {
        store.putScopeViews(response.scopes)
        store.putConflicts(response.conflicts)
        for (id in response.confirmedChangeIds) {
            store.remove(id)
        }
        for (conflict in response.conflicts) {
            applyConflict(conflict)
        }
        val current = response.changes.sortedBy { it.revision }.map { it.change }
            .filter { it.scope is PermissionScope.Canonical && it.app == null && it.appGroup == null }
            .associateBy { it.scope to it.capability }
        current.values.forEach(::applyRemoteChange)
    }

    /**
     * Applies the stricter state of a conflict.
     *
     * The state that is in force while a fork waits for the user is the stricter of the two
     * sides, and the control plane hands it out. A permission of this device that is not in
     * that state is taken away, so the temporary state of a conflict is the conservative one.
     */
    private fun applyConflict(conflict: PermissionConflictView) {
        val sessionId = sessionIdOf(conflict.scopeKey) ?: return
        val session = PolicySessionKey.canonicalOrNull(sessionId) ?: return
        if (worker?.owns(sessionId) != true) return
        val capability = conflict.capability?.let(::capabilityOf) ?: return
        val kept = conflict.effective.filter { it.capability == capability.wire && it.app == null && it.appGroup == null }
            .flatMap { it.resourceScope }
        val removed = policy.allowedSubjects(session, capability).filterNot(kept::contains)
            .map { revokeLocally(session, capability, it) }.any { it }
        if (removed) stopWork(sessionId)
    }

    /**
     * Applies one change of the control plane to this device.
     *
     * Only a narrowing is applied: a change that takes a permission away is a fact about the
     * permission of a session, and a change that gives one is not, because the authority of a
     * permission of a session of the control plane is the authority of the control plane and
     * not a text of a device.
     */
    private fun applyRemoteChange(record: PermissionChangeRecord) {
        val scope = record.scope as? PermissionScope.Canonical ?: return
        if (record.originDeviceId == config.nodeId || worker?.owns(scope.controlSessionId) != true) return
        val capability = capabilityOf(record.capability) ?: return
        val session = PolicySessionKey.canonicalOrNull(scope.controlSessionId) ?: return
        val allowed = policy.allowedSubjects(session, capability)
        if (allowed.isEmpty()) return
        when (record.operation) {
            PermissionOperation.REVOKE -> {
                if (revokeLocally(session, capability, null)) stopWork(scope.controlSessionId)
            }
            PermissionOperation.NARROW -> {
                val kept = record.resourceScope
                val removed = allowed.filterNot(kept::contains).map { revokeLocally(session, capability, it) }.any { it }
                if (removed) stopWork(scope.controlSessionId)
            }
            else -> {
                // A grant, an expansion, a change of the scope and a change of the expiry are
                // not applied to this device: they are facts about the control plane, and the
                // permission of a session of this device is the intersection of the role, the
                // Mandate, the ticket and the policy of the control plane.
            }
        }
    }

    /**
     * Takes one permission of this device away, because the control plane decided so.
     *
     * The change carries the authority of the control plane, so it is a decision of the
     * control plane and not a wish of the user of this device.
     */
    private fun revokeLocally(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String?,
    ): Boolean = policy.revokeByControlPlane(session, capability, subject)

    // ------------------------------------------------------------------ push

    /**
     * Sends the changes that wait to be sent.
     *
     * The change is signed again when it is sent, under the key that is derived from the
     * credential of this device in the memory of the process. The signature is never written
     * down, and the change that is sent is the very change that was captured, with the very
     * identity it was captured with.
     */
    private fun pushChanges() {
        val pending = store.pending()
        if (pending.isEmpty()) return
        val batch = pending.take(BATCH_LIMIT)
        val key = PermissionSyncWire.deriveDeviceAuthKey(config.credential)
        val submissions = batch.map { entry ->
            PermissionSyncSubmission(
                record = entry.record,
                signature = PermissionSyncWire.signPermissionChange(key, entry.record),
            )
        }
        val answer = transport.push(config.nodeId, submissions)
        if (closed.get()) return
        when (answer) {
            is PermissionSyncAnswer.Ok -> handleOutcomes(answer.value)
            is PermissionSyncAnswer.Refused -> {
                if (answer.code == OkHttpPermissionSyncTransport.CODE_UNAUTHORIZED) {
                    // The credential of this device was refused. The expansions of this device
                    // that cannot be verified are taken away.
                    failClosed(answer.code)
                } else {
                    block(answer.code)
                }
            }
            PermissionSyncAnswer.Unreachable -> {
                code = CODE_UNREACHABLE
                publish()
            }
        }
    }

    /**
     * Reads the answers of a batch.
     *
     * The batch is confirmed part by part: a change that was accepted does not hold the
     * others back, and a change that was refused does not undo the changes that were
     * accepted before it.
     */
    private fun handleOutcomes(outcomes: List<PermissionChangeOutcome>) {
        for (outcome in outcomes) {
            val pending = store.pending().firstOrNull { it.changeId == outcome.changeId } ?: continue
            when {
                outcome.status == PermissionSyncStatus.SYNCED && outcome.code == PermissionOutcomeCode.APPLIED -> {
                    store.remove(outcome.changeId)
                }
                outcome.status == PermissionSyncStatus.CONFLICT_PENDING_USER ||
                    outcome.code == PermissionOutcomeCode.SCOPE_CONFLICT_OPEN -> {
                    // The change was written down, but the object forked: the change is not an
                    // approval, so it is not treated as one and the fork waits for the user.
                    if (outcome.code != PermissionOutcomeCode.SCOPE_CONFLICT_OPEN) store.remove(outcome.changeId)
                    code = CODE_CONFLICT
                }
                outcome.status == PermissionSyncStatus.PENDING_RETRY -> {
                    // The change waits for the fact it depends on. It keeps its identity and
                    // its content, so it is sent again exactly as it was.
                    if (!outcome.retryable) block(outcome.code.wire)
                }
                outcome.status == PermissionSyncStatus.REJECTED -> {
                    // The change will never be accepted. It leaves the queue and the code of
                    // the refusal is published.
                    store.remove(outcome.changeId)
                    store.forgetChain(pending.chainKey, pending.changeId)
                    code = outcome.code.wire
                }
                outcome.status == PermissionSyncStatus.SYNC_BLOCKED -> {
                    when (outcome.code) {
                        PermissionOutcomeCode.SIGNATURE_INVALID,
                        PermissionOutcomeCode.DEVICE_IDENTITY_MISMATCH,
                        PermissionOutcomeCode.CHANGE_ID_CONFLICT -> failClosed(outcome.code.wire, listOf(pending))
                        PermissionOutcomeCode.DEVICE_NOT_AUTHENTICATED -> failClosed(outcome.code.wire)
                        else -> block(outcome.code.wire)
                    }
                }
                else -> {
                    // An answer this client does not know: the change keeps its place in the
                    // queue and is sent again later.
                }
            }
        }
        publish()
    }

    /**
     * Fails closed.
     *
     * The expansions of this device that cannot be verified are taken away, and the work that
     * depends on them is stopped. The sessions and the tasks that hold a permission of their
     * own are not touched, and a permission that the user granted after the expansion is not
     * taken away either: only the expansion that cannot be verified is.
     */
    private fun failClosed(reason: String, affected: List<PermissionSyncPending> = store.pending()) {
        for (pending in affected) {
            val operation = pending.record.operation
            if (operation != PermissionOperation.EXPAND && operation != PermissionOperation.GRANT) continue
            val scope = pending.record.scope as? PermissionScope.Canonical ?: continue
            val capability = capabilityOf(pending.record.capability) ?: continue
            val session = PolicySessionKey.canonicalOrNull(scope.controlSessionId) ?: continue
            var removed = false
            for (subject in pending.record.resourceScope) {
                val deciding = policy.decidingChange(session, capability, subject)
                // The expansion is only taken away when it is still the change that decided
                // the permission. A later decision of the user is a decision of its own.
                if (deciding == null || deciding.changeId != pending.policyChangeId) continue
                if (revokeLocally(session, capability, subject)) removed = true
            }
            if (removed) stopWork(scope.controlSessionId)
        }
        block(reason)
    }

    /**
     * Stops the work that depends on a permission that is not in force any more.
     *
     * Only a session of the control plane that this device really runs is interrupted, so a
     * permission of another session never stops the work of this one.
     */
    private fun stopWork(sessionId: String) {
        val bridge = worker ?: return
        if (!bridge.owns(sessionId)) return
        bridge.interrupt(sessionId)
    }

    // ----------------------------------------------------------------- state

    /** Blocks the sync and publishes the reason. */
    private fun block(reason: String) {
        phase = PermissionSyncPhase.BLOCKED
        code = reason
        publish()
    }

    /** Publishes the state of the sync. */
    private fun publish() {
        val state = state()
        PermissionSyncRuntime.publish(state)
    }

    /** Waits for the given time. */
    private fun sleep(millis: Long) {
        try {
            Thread.sleep(millis)
        } catch (failure: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    /**
     * The session of the control plane a scope key names.
     *
     * Only a canonical scope is a session of the control plane; the other kinds of scope are
     * not a session of this device and are never read as one.
     */
    private fun sessionIdOf(scopeKey: String): String? {
        if (!scopeKey.startsWith("canonical:")) return null
        return scopeKey.removePrefix("canonical:").takeIf { it.isNotEmpty() }
    }

    /** The capability of the policy a capability of the wire names. */
    private fun capabilityOf(wire: String): PolicyCapability? =
        PermissionSyncCapture.SYNCED_CAPABILITIES.firstOrNull { it.wire == wire }
}

/**
 * The policy of the account of this device, as the sync sees it.
 *
 * The bridge reads the durable log of the store of the account, so the changes of the policy
 * and the changes of the sync always come from the same place.
 */
internal class PolicyStoreSyncBridge(private val store: PolicyStore) : PermissionSyncPolicy {

    override fun changes(): List<PolicyChange> = runCatching { store.readChanges() }.getOrDefault(emptyList())

    override fun decidingChange(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String?,
    ): PolicyChange? = PolicyEvaluation.decidingChange(session, capability, subject, changes())

    override fun allowedSubjects(session: PolicySessionKey, capability: PolicyCapability): List<String> {
        val changes = changes()
        val subjects = LinkedHashSet<String>()
        for (change in changes) {
            if (change.namespace != session.namespace) continue
            if (change.sessionId != session.sessionId) continue
            if (change.capability != capability) continue
            val subject = change.subject ?: continue
            val deciding = PolicyEvaluation.decidingChange(session, capability, subject, changes)
            if (deciding != null && deciding.effect == PolicyEffect.ALLOW) subjects += subject
        }
        return subjects.toList()
    }

    override fun revokeByControlPlane(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String?,
    ): Boolean {
        val result = store.policyOperator().revokeByControlPlane(session, capability, subject)
        return result is PolicyWriteResult.Recorded
    }
}
