package superagent.android.permission

import java.util.concurrent.atomic.AtomicBoolean
import superagent.android.node.NodeConnectionConfig
import superagent.android.policy.PolicyCapability
import superagent.android.policy.PolicyChange
import superagent.android.policy.PolicyClock
import superagent.android.policy.PolicyAuthority
import superagent.android.policy.PolicyExpiry
import superagent.android.policy.PolicyEffect
import superagent.android.policy.PolicyEvaluation
import superagent.android.policy.PolicySessionKey
import superagent.android.policy.PolicySessionNamespace
import superagent.android.policy.PolicyStore
import superagent.android.policy.PolicyTermLimit
import superagent.android.policy.PolicyTermLimitOutcome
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

    /**
     * The temporary denial one conflict wrote for one exact resource, or null when that denial is not the last word of
     * this device any more.
     *
     * It is the seam that lets the sync remember which denial belongs to which conflict: the identity of the denial is
     * what the overlay entry carries, and an entry whose denial is no longer the deciding change is never lifted.
     */
    fun conflictDenial(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String,
    ): PolicyChange? = null

    /**
     * Writes back one entry a conflict took away, because the person decided and the chosen side holds it again.
     *
     * The caller has already checked that the temporary denial of the conflict is still the last word and that the state
     * the control plane published holds this very resource. The authority is the one the entry had before the conflict,
     * so the restore never carries more than what was there.
     */
    fun restoreAfterConflictResolution(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String,
        authority: PolicyAuthority,
        expiresAt: String?,
    ): Boolean = false

    /**
     * Writes the term the control plane published for one capability of one session.
     *
     * A limit can only take away, so a term that is longer or a limit that is taken away changes nothing a call could
     * feel. A refused durable write is not evidence that a term is already in effect.
     */
    fun limitExpiryByControlPlane(
        session: PolicySessionKey,
        capability: PolicyCapability,
        term: PolicyTermLimit,
        subject: String? = null,
    ): PolicyTermLimitOutcome = PolicyTermLimitOutcome.Unchanged

    /**
     * The moment the policy of this device reads the time from.
     *
     * The sync reads the same clock the decisions are read from, so a term that ran out according to the policy ran out
     * for the sync as well.
     */
    fun nowMillis(): Long = System.currentTimeMillis()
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

        /**
         * The code of a queue whose first change is a revoke of one exact resource while the
         * control plane has not declared that it takes one.
         *
         * The change is not lost and not sent: it waits in the durable queue of this device
         * until a control plane declares the operation.
         */
        const val CODE_EXACT_REVOKE_UNSUPPORTED = "exact-revoke-unsupported"

        /**
         * The code of a queue whose first change is a change of a term while the control plane
         * answered that it cannot read such a record.
         *
         * The change is not lost and not sent: it waits in the durable queue of this device
         * until a control plane reads it. An answer that says the operation is not one the
         * control plane knows is the only answer that turns this on — an answer that says there
         * is no grant of that capability to retime is a real refusal and keeps the behaviour it
         * always had.
         */
        const val CODE_CHANGE_EXPIRY_UNSUPPORTED = "change-expiry-unsupported"

        private const val SHUTDOWN_JOIN_MILLIS = 500L
    }

    /** The capture of the changes of the user. */
    private val capture = PermissionSyncCapture(config.nodeId)

    /** True while the client runs. */
    private val running = AtomicBoolean(false)
    private var exactExpirySupported = false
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
        when (val pull = pullState()) {
            PullResult.Unavailable -> return RETRY_MILLIS
            is PullResult.TermWriteBlocked -> {
                // The reply authenticated this installation, but we did not install all
                // restrictions. Never send an expansion under that uncertainty; do allow
                // the safe sequence prefix of explicitly queued restrictions to proceed.
                if (!closed.get()) pushChanges(restrictOnly = true)
                block(pull.code)
                return RETRY_MILLIS
            }
            PullResult.Applied -> if (closed.get()) return RETRY_MILLIS
        }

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
    private sealed interface PullResult {
        object Applied : PullResult
        object Unavailable : PullResult
        data class TermWriteBlocked(val code: String) : PullResult
    }

    private fun pullState(): PullResult {
        val epoch = store.installationEpoch()
        val after = store.pullCursor()
        // The identities of the changes that wait the longest are asked for, so a change that
        // fell out of the recent confirmations of the control plane is confirmed as well.
        val known = store.pending().map { it.changeId }.take(CONFIRM_QUERY_LIMIT)
        val answer = transport.pull(config.nodeId, epoch, after, known)
        if (closed.get()) return PullResult.Unavailable
        return when (answer) {
            is PermissionSyncAnswer.Ok -> {
                if (answer.value.installationEpoch != epoch || answer.value.after != after) {
                    block(OkHttpPermissionSyncTransport.CODE_PROTOCOL)
                    return PullResult.Unavailable
                }
                if (answer.value.revision < after) {
                    block(CODE_HISTORY_GAP)
                    return PullResult.Unavailable
                }
                exactExpirySupported = answer.value.exactResourceExpiry
                store.observeExactExpiry(exactExpirySupported)
                // Whether the control plane speaks the restrict-only operation is a fact about
                // the control plane, so it is written down: a change of that operation is only
                // ever sent to a control plane that said it takes it, and the screen may say
                // why such a change is still waiting.
                store.observeExactResourceRevoke(answer.value.exactResourceRevoke)
                // The pull carries no declaration about a change of a term, so a control plane
                // that once could not read such a record is given the chance to read it again:
                // a deployment may be rolled forward. The next round tries once more, and an
                // answer that still cannot read the record turns the fact off again, so a
                // change of a term is never lost and never sent to a control plane that
                // refuses it twice.
                store.observeChangeExpiry(true)
                store.observeDeviceSeq(answer.value.lastDeviceSeq)
                val failedTerm = applyPull(answer.value)
                if (failedTerm != null) return PullResult.TermWriteBlocked("term-limit:" + failedTerm)
                store.advancePullCursor(answer.value.revision)
                code = if (answer.value.gap) CODE_HISTORY_GAP else ""
                PullResult.Applied
            }
            is PermissionSyncAnswer.Refused -> {
                if (answer.code == CODE_UNAUTHORIZED) failClosed(answer.code) else block(answer.code)
                PullResult.Unavailable
            }
            PermissionSyncAnswer.Unreachable -> {
                code = CODE_UNREACHABLE
                publish()
                PullResult.Unavailable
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
    private fun applyPull(response: PermissionPullResponse): String? {
        val failedTerm = applyInboundExpiries(response.scopes)
        for (conflict in response.conflicts) {
            applyConflict(conflict)
        }
        // Revocations can still be applied even if a separate deadline failed to persist.
        val scopes = response.scopes.associateBy { it.scope }
        val changes = response.changes.sortedBy { it.revision }.map { it.change }
            .filter { it.scope is PermissionScope.Canonical && it.app == null && it.appGroup == null }
            .groupBy { it.scope to it.capability }
        for ((key, records) in changes) {
            // Preserve the existing rule for whole-capability operations. A historical revoke
            // followed by an expansion within this pull must not become a new local denial.
            records.lastOrNull { it.operation != PermissionOperation.REVOKE_RESOURCE && it.operation != PermissionOperation.CHANGE_RESOURCE_EXPIRY }?.let(::applyRemoteChange)
            val stillGranted = scopes[key.first]?.effective.orEmpty()
                .filter { it.capability == key.second && it.app == null && it.appGroup == null }
                .flatMap { it.resourceScope }.toSet()
            // Exact removals accumulate, except for resources that the final control-plane
            // state still grants. Reading that state never installs an allow on this device.
            records.filter { it.operation == PermissionOperation.REVOKE_RESOURCE }
                .distinctBy { it.originDeviceId to it.resourceScope.singleOrNull() }
                .filter { it.resourceScope.singleOrNull()?.let { resource -> resource !in stillGranted } == true }
                .forEach(::applyRemoteChange)
        }
        if (failedTerm != null) return failedTerm
        // Do not publish, acknowledge or advance a partially materialized snapshot. In
        // particular don't lift conflicts using an expiry that hasn't been installed.
        liftResolvedOverlays(response)
        store.putScopeViews(response.scopes)
        store.putConflicts(response.conflicts)
        for (id in response.confirmedChangeIds) store.remove(id)
        return null
    }

    /**
     * Applies the stricter state of a conflict.
     *
     * The state that is in force while a fork waits for the user is the stricter of the two
     * sides, and the control plane hands it out. A permission of this device that is not in
     * that state is taken away, so the temporary state of a conflict is the conservative one.
     *
     * Every entry that is taken away here is remembered as an **overlay** of this conflict: the identity of the denial
     * that was written, and what the entry was before. The overlay is what makes the taking away reversible when the
     * person decides, and it is bounded to exactly the entries this conflict caused — an entry that is not in it is
     * never lifted, whatever the control plane publishes later.
     */
    private fun applyConflict(conflict: PermissionConflictView) {
        val sessionId = sessionIdOf(conflict.scopeKey) ?: return
        val session = PolicySessionKey.canonicalOrNull(sessionId) ?: return
        if (worker?.owns(sessionId) != true) return
        val capability = conflict.capability?.let(::capabilityOf) ?: return
        val kept = conflict.effective.filter { it.capability == capability.wire && it.app == null && it.appGroup == null }
            .flatMap { it.resourceScope }
        val missing = policy.allowedSubjects(session, capability).filterNot(kept::contains)
        var removed = false
        val recorded = ArrayList<PermissionConflictOverlayEntry>()
        val known = store.conflictOverlay()
        for (subject in missing) {
            // What the entry is before the conflict takes it away. An entry whose last word is not an allow was never
            // an entry of this device, so it is not remembered and can never be written back.
            val prior = policy.decidingChange(session, capability, subject)
                ?.takeIf { it.effect == PolicyEffect.ALLOW } ?: continue
            if (!revokeLocally(session, capability, subject)) continue
            removed = true
            val denial = policy.conflictDenial(session, capability, subject) ?: continue
            if (known.any { it.conflictId == conflict.conflictId && it.denyChangeId == denial.changeId }) continue
            recorded += PermissionConflictOverlayEntry(
                conflictId = conflict.conflictId,
                scopeKey = conflict.scopeKey,
                sessionId = sessionId,
                capability = capability.wire,
                subject = subject,
                denyChangeId = denial.changeId,
                priorAuthority = prior.authority.wire,
                priorExpiresAt = prior.expiresAt,
            )
        }
        if (recorded.isNotEmpty()) store.putConflictOverlay(known + recorded)
        if (removed) stopWork(sessionId)
    }

    /**
     * Lifts the overlay of every conflict that is not open any more.
     *
     * An entry is written back only when **all** of these hold, and otherwise the denial stays exactly as it is:
     *
     * - the conflict that caused the denial is not in the answer of the control plane any more;
     * - the denial that conflict wrote is still the last word of this device — a later deny of the person, or a later
     *   term of the person, is a decision of its own and is never touched;
     * - the state the control plane publishes for the object holds this very resource;
     * - the term of the entry has not run out, and the term that is written back is the stricter of the term the entry
     *   had and the term the control plane published.
     *
     * An entry whose state is not known — the control plane published no state for that object — is kept, so the next
     * pull decides it; a denial is never lifted on a guess.
     */
    private fun liftResolvedOverlays(response: PermissionPullResponse) {
        val entries = store.conflictOverlay()
        if (entries.isEmpty()) return
        val open = response.conflicts.map { it.conflictId }.toSet()
        val scopes = response.scopes.associateBy { it.scopeKey }
        val remaining = ArrayList<PermissionConflictOverlayEntry>(entries.size)
        for (entry in entries) {
            if (entry.conflictId in open) {
                remaining += entry
                continue
            }
            val session = PolicySessionKey.canonicalOrNull(entry.sessionId)
            val capability = capabilityOf(entry.capability)
            if (session == null || capability == null) continue
            if (worker?.owns(entry.sessionId) != true) {
                // The denial is not on a session this device runs. Nothing is written, and the entry is forgotten:
                // this device has nothing to lift for another device.
                continue
            }
            val deciding = policy.decidingChange(session, capability, entry.subject)
            if (deciding?.changeId != entry.denyChangeId) continue
            val view = scopes[entry.scopeKey]
            if (view == null) {
                remaining += entry
                continue
            }
            val grant = view.effective.firstOrNull {
                it.capability == entry.capability && it.app == null && it.appGroup == null
            }
            if (grant == null || entry.subject !in grant.resourceScope) continue
            val authority = PolicyAuthority.of(entry.priorAuthority) ?: continue
            val exactExpiry = when (val term = grant.resourceExpiries[entry.subject]) {
                PolicyTermLimit.Unknown -> {
                    remaining += entry
                    continue
                }
                is PolicyTermLimit.Until -> term.expiresAt
                PolicyTermLimit.Absent, null -> null
            }
            val expiry = stricterExpiry(entry.priorExpiresAt, stricterExpiry(grant.expiry, exactExpiry))
            if (expiry != null && (PolicyExpiry.millisOf(expiry) ?: 0L) <= policy.nowMillis()) continue
            policy.restoreAfterConflictResolution(session, capability, entry.subject, authority, expiry)
        }
        store.putConflictOverlay(remaining)
    }

    /**
     * Applies the terms the control plane published.
     *
     * A term of the control plane is a ceiling over what this device already allows: it can take a capability away from
     * the instant it names and it can never give one. A term that is longer, or a capability the control plane holds no
     * grant of any more, changes nothing a call could feel — a stricter local term, a local deny and the role, the
     * Mandate and the ticket of the work are read first and decide on their own. Only a session of the control plane
     * that this device really runs is touched, and the work that depends on a capability whose term became stricter is
     * stopped right away.
     */
    private fun applyInboundExpiries(scopes: List<PermissionScopeView>): String? {
        var failure: String? = null
        for (view in scopes) {
            val sessionId = (view.scope as? PermissionScope.Canonical)?.controlSessionId ?: continue
            if (worker?.owns(sessionId) != true) continue
            val session = PolicySessionKey.canonicalOrNull(sessionId) ?: continue
            for (capability in PermissionSyncCapture.SYNCED_CAPABILITIES) {
                val grant = view.effective.firstOrNull {
                    it.capability == capability.wire && it.app == null && it.appGroup == null
                }
                val held = policy.allowedSubjects(session, capability)
                var stop = false
                fun apply(term: PolicyTermLimit, resource: String? = null) {
                    when (val outcome = policy.limitExpiryByControlPlane(session, capability, term, resource)) {
                        PolicyTermLimitOutcome.Stricter -> stop = true
                        is PolicyTermLimitOutcome.Refused -> {
                            if (failure == null) failure = outcome.code
                            stop = true
                        }
                        PolicyTermLimitOutcome.Unchanged -> Unit
                    }
                }
                val whole = grant?.expiry?.let {
                    if (PolicyExpiry.isInstant(it)) PolicyTermLimit.Until(it) else PolicyTermLimit.Unknown
                } ?: PolicyTermLimit.Absent
                apply(whole)
                if (exactExpirySupported && grant != null) {
                    // Removed resources keep their ceilings. A fresh explicit grant can clear only its own ceiling.
                    for (resource in grant.resourceScope.toSet() + grant.resourceExpiries.keys) {
                        apply(grant.resourceExpiries[resource] ?: PolicyTermLimit.Absent, resource)
                    }
                }
                if (stop && held.isNotEmpty()) stopWork(sessionId)
            }
        }
        return failure
    }

    /** The earlier of two terms; a term that is not there is not the earlier one. */
    private fun stricterExpiry(left: String?, right: String?): String? {
        if (left == null) return right
        if (right == null) return left
        val one = PolicyExpiry.millisOf(left) ?: return right
        val other = PolicyExpiry.millisOf(right) ?: return left
        return if (one <= other) left else right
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
        if (allowed.isEmpty() && record.operation != PermissionOperation.REVOKE_RESOURCE) return
        when (record.operation) {
            PermissionOperation.REVOKE -> {
                if (revokeLocally(session, capability, null)) stopWork(scope.controlSessionId)
            }
            PermissionOperation.NARROW -> {
                val kept = record.resourceScope
                val removed = allowed.filterNot(kept::contains).map { revokeLocally(session, capability, it) }.any { it }
                if (removed) stopWork(scope.controlSessionId)
            }
            PermissionOperation.REVOKE_RESOURCE -> {
                // One exact resource goes away; every other resource of this capability, of
                // another capability and of another session stays exactly as it is. The change
                // names the resource that goes away, so nothing else is read.
                val resource = record.resourceScope.singleOrNull() ?: return
                if (policy.decidingChange(session, capability, resource)?.effect != PolicyEffect.DENY &&
                    revokeLocally(session, capability, resource)
                ) stopWork(scope.controlSessionId)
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
    private fun pushChanges(restrictOnly: Boolean = false) {
        val queue = store.pending()
        // Never skip an earlier sequence number to send a later record. When the local pull
        // hasn't been installed, only a contiguous prefix that cannot widen authority is safe.
        val pending = if (restrictOnly) queue.takeWhile {
            it.record.operation in setOf(PermissionOperation.REVOKE, PermissionOperation.NARROW, PermissionOperation.REVOKE_RESOURCE)
        } else queue
        if (pending.isEmpty()) return
        // A control plane that did not declare the restrict-only operation is never sent a
        // change of that operation: such a change would be answered as a record it cannot read
        // and would be lost. Only the prefix of the queue that comes before the first such
        // change is sent, so the numbering of this device never has a hole — a number that was
        // skipped here would be a number the control plane reads as a numbering that went back.
        val supported = store.exactResourceRevokeSupported()
        val expirySupported = store.changeExpirySupported()
        val ready = pending.take(BATCH_LIMIT)
        val exactIndex = ready.indexOfFirst { it.record.operation == PermissionOperation.REVOKE_RESOURCE }
        // A change of a term that a control plane cannot read waits in the same way: the prefix
        // of the queue that comes before it is still sent, so the numbering of this device
        // never has a hole.
        val expiryIndex = ready.indexOfFirst { it.record.operation == PermissionOperation.CHANGE_EXPIRY }
        // Keep later sequence numbers out of this request in case the advertised operation is refused.
        var batch = if (exactIndex < 0) ready else ready.take(exactIndex + if (supported) 1 else 0)
        if (expiryIndex >= 0 && !expirySupported) batch = batch.take(expiryIndex)
        val exactExpiryIndex = ready.indexOfFirst { it.record.operation == PermissionOperation.CHANGE_RESOURCE_EXPIRY }
        if (exactExpiryIndex >= 0) batch = batch.take(exactExpiryIndex + if (exactExpirySupported) 1 else 0)
        if (batch.isEmpty()) {
            if (!supported) code = CODE_EXACT_REVOKE_UNSUPPORTED
            if (!expirySupported) code = CODE_CHANGE_EXPIRY_UNSUPPORTED
            if (exactExpiryIndex == 0 && !exactExpirySupported) code = "resource-expiry-unsupported"
            publish()
            return
        }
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
            // A change of the restrict-only operation is never dropped because the control plane
            // could not read it: an answer that says the record is not one it knows means that
            // this control plane does not speak the operation, and the change then waits in the
            // durable queue of this device instead of being lost. Every other change keeps the
            // behaviour it always had.
            if (pending.record.operation == PermissionOperation.REVOKE_RESOURCE &&
                (outcome.code == PermissionOutcomeCode.INVALID_RECORD ||
                    outcome.code == PermissionOutcomeCode.SCHEMA_INCOMPATIBLE ||
                    outcome.code == PermissionOutcomeCode.INVALID_OPERATION)
            ) {
                store.observeExactResourceRevoke(false)
                code = CODE_EXACT_REVOKE_UNSUPPORTED
                continue
            }
            // A change of a term is kept in the same way when the control plane answers that it
            // cannot read the record at all, which is what a control plane that does not know the
            // operation answers. An answer that says there is no grant of that capability to
            // retime is not that answer: it is a real refusal and it keeps the behaviour every
            // other change has always had.
            if (pending.record.operation == PermissionOperation.CHANGE_RESOURCE_EXPIRY &&
                outcome.code in setOf(PermissionOutcomeCode.INVALID_RECORD, PermissionOutcomeCode.SCHEMA_INCOMPATIBLE)) {
                exactExpirySupported = false
                store.observeExactExpiry(false)
                code = "resource-expiry-unsupported"
                continue
            }
            if (pending.record.operation == PermissionOperation.CHANGE_EXPIRY &&
                (outcome.code == PermissionOutcomeCode.INVALID_RECORD ||
                    outcome.code == PermissionOutcomeCode.SCHEMA_INCOMPATIBLE)
            ) {
                store.observeChangeExpiry(false)
                code = CODE_CHANGE_EXPIRY_UNSUPPORTED
                continue
            }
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
internal class PolicyStoreSyncBridge(
    private val store: PolicyStore,
    /** The clock the bridge reads the term of an allow from; it is the clock of the store. */
    private val clock: PolicyClock = store.clock,
) : PermissionSyncPolicy {

    override fun changes(): List<PolicyChange> = runCatching { store.readChanges() }.getOrDefault(emptyList())

    override fun decidingChange(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String?,
    ): PolicyChange? = PolicyEvaluation.decidingChange(session, capability, subject, changes())

    /**
     * The subjects the policy of this device allows right now.
     *
     * An allow whose term ran out is not in the answer: it is not a permission this device
     * holds, so a narrowing of the control plane has nothing to take away for it and no work
     * is stopped for a permission that already ended.
     */
    override fun allowedSubjects(session: PolicySessionKey, capability: PolicyCapability): List<String> {
        val changes = changes()
        val subjects = LinkedHashSet<String>()
        for (change in changes) {
            if (change.namespace != session.namespace) continue
            if (change.sessionId != session.sessionId) continue
            if (change.capability != capability) continue
            val subject = change.subject ?: continue
            val deciding = PolicyEvaluation.decidingChange(session, capability, subject, changes)
            if (deciding != null && deciding.effect == PolicyEffect.ALLOW &&
                PolicyEvaluation.inForce(deciding, clock)
            ) {
                subjects += subject
            }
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

    /**
     * The denial a conflict wrote, while it is still the last word of this device.
     *
     * A denial of the control plane is recognised by its origin and its authority, so a deny of the person that came
     * later is never read as the denial of a conflict.
     */
    override fun conflictDenial(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String,
    ): PolicyChange? = decidingChange(session, capability, subject)?.takeIf {
        it.effect == PolicyEffect.DENY &&
            it.authority == PolicyAuthority.CANONICAL &&
            it.origin == PolicyChange.ORIGIN_CONTROL_PLANE
    }

    override fun restoreAfterConflictResolution(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String,
        authority: PolicyAuthority,
        expiresAt: String?,
    ): Boolean {
        val result = store.policyOperator().restoreAfterConflictResolution(
            session = session,
            capability = capability,
            subject = subject,
            authority = authority,
            expiresAt = expiresAt,
        )
        return result is PolicyWriteResult.Recorded
    }

    override fun limitExpiryByControlPlane(
        session: PolicySessionKey,
        capability: PolicyCapability,
        term: PolicyTermLimit,
        subject: String?,
    ): PolicyTermLimitOutcome = store.limitByControlPlane(session, capability, term, subject)

    override fun nowMillis(): Long = clock.nowMillis()
}
