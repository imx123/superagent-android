package superagent.android.policy

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import superagent.android.node.NodeProcess

/**
 * The log of the changes of the policy.
 *
 * The log is append only: a change is added at its end and never rewritten. The log of a
 * store holds the changes of one scope only, so a change of a foreign scope is never read as
 * a change of this one.
 */
internal interface PolicyChangeLog {

    /** The changes of the log, oldest first. */
    fun read(): List<PolicyChange>

    /**
     * Adds one change at the end of the log.
     *
     * The result is false when the log already holds the change, so a change is never written
     * twice under the same identity.
     */
    fun append(change: PolicyChange): Boolean
}

/**
 * The log of the changes of the policy that lives on the disk of the device.
 *
 * The log lives in the private directory of the app, so no other app can read it, and outside
 * of the backup, so a policy of one device never travels to another one. Every change is
 * written with a flush to the disk before this returns, so a change that was written survives
 * a crash of the process.
 *
 * An interrupted write leaves a last line that was not committed. Such a line is dropped when
 * it cannot be read as a change, and it is kept when it can, so a torn write never hides a
 * revoke of the user of this device and never invents one either.
 */
internal class FilePolicyChangeLog(private val file: File) : PolicyChangeLog {

    override fun read(): List<PolicyChange> {
        if (!file.isFile) return emptyList()
        val text = try {
            file.readText(StandardCharsets.UTF_8)
        } catch (failure: IOException) {
            throw PolicyStoreException("The policy store could not be read", failure)
        }
        if (text.isEmpty()) return emptyList()
        val committed = text.endsWith("\n")
        val lines = text.split('\n').let { parts ->
            if (committed) parts.dropLast(1) else parts
        }
        val changes = ArrayList<PolicyChange>(lines.size)
        for (index in lines.indices) {
            val line = lines[index]
            if (line.isBlank()) continue
            val change = PolicyChange.parse(line)
            if (change == null) {
                // The last line of a file that does not end with a newline may be a line that
                // was not committed. A line in the middle of the file that cannot be read is
                // damage, and damage is never read as an empty log.
                if (!committed && index == lines.lastIndex) continue
                throw PolicyStoreException("The policy store is damaged", null)
            }
            changes += change
        }
        return changes
    }

    override fun append(change: PolicyChange): Boolean {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw PolicyStoreException("The directory of the policy store could not be created", null)
        }
        val bytes = (change.toJsonLine() + "\n").toByteArray(StandardCharsets.UTF_8)
        try {
            FileOutputStream(file, true).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
        } catch (failure: IOException) {
            throw PolicyStoreException("The policy store could not be written", failure)
        }
        return true
    }
}

/**
 * The log of the changes of the policy that lives in the memory of the process.
 *
 * The log is used where a durable store is not wanted, for example in the checks of the local
 * tasks. It has the same rules as the log on the disk: the changes keep their order and a
 * change is never written twice.
 */
internal class MemoryPolicyChangeLog : PolicyChangeLog {

    private val lock = Any()
    private val changes = mutableListOf<PolicyChange>()

    override fun read(): List<PolicyChange> = synchronized(lock) { changes.toList() }

    override fun append(change: PolicyChange): Boolean = synchronized(lock) {
        if (changes.any { it.changeId == change.changeId }) return false
        changes += change
        true
    }
}

/**
 * Raised when the policy store cannot be read or cannot be written.
 *
 * The cause is never shown, so a failure of the store never leaks the bytes of the store.
 */
internal class PolicyStoreException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * The policy store of one scope of this device.
 *
 * The store holds the changes of one scope: the changes of the local tasks of this device or
 * the changes of the canonical sessions of one account. Two scopes never share a file, so a
 * grant of one account is never read for another one and a revoke of one account never
 * reaches the sessions of another one.
 *
 * The store denies by default. A capability that no change allows is denied, and a store
 * that cannot be read denies everything as well, so a damaged store never opens a session
 * that was closed.
 *
 * The store is the read only gate for a runtime: a runtime holds the store as a gate and never
 * as a writer, so a runtime cannot change the policy of a session.
 */
internal class PolicyStore(
    /** The scope of the store. */
    val scope: PolicyAppScope,
    private val log: PolicyChangeLog,
    private val canonical: CanonicalPolicyProvider = CanonicalPolicyProvider.denyAll(),
    private val configuration: PolicyScopeConfiguration = PolicyScopeConfiguration(),
    /** The clock the store reads the moment of a decision from. A reader of the store reads it from here. */
    val clock: PolicyClock = PolicyClock.system(),
    /**
     * The terms the control plane set for the capabilities of the sessions of this scope.
     *
     * A limit is read last and can only take away: it turns an allow into a deny from the instant it names. It never
     * opens anything, so a term that is longer, or a limit that is taken away again, cannot override a stricter local
     * term, a local deny or the role, the Mandate and the ticket of the work.
     */
    private val limits: PolicyTermLimits = PolicyTermLimits.none(),
    /** The file the limits are written to, when this store writes limits at all. */
    private val limitLog: FilePolicyTermLimitLog? = null,
) : PolicyGate {

    /** Parallel writers on the same scope share its revision order. */
    private val lock = SCOPE_LOCKS[(scope.digest.hashCode() ushr 1) % SCOPE_LOCKS.size]

    /**
     * The decision for one capability of one session.
     *
     * The store is read on every decision, so a revoke of the user of this device stops the
     * next call of the session right away, even when the control plane allows the session.
     * A store that cannot be read denies everything.
     */
    override fun decide(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String?,
    ): PolicyDecision {
        val changes = try {
            readChanges()
        } catch (failure: Exception) {
            return PolicyDecision.denied(PolicyReason.STORE_UNREADABLE, PolicySource.DEFAULT)
        }
        return underTermLimit(
            session,
            capability,
            subject,
            PolicyEvaluation.decide(session, capability, subject, changes, canonical, configuration, clock),
        )
    }

    /**
     * The decision of the local rules, read under the term the control plane set.
     *
     * The limit is applied to what the local rules answered and to nothing else: a decision that is already a deny stays
     * the deny it is, and an allow is denied from the instant the limit names — at the latest at the next call, because
     * the limit is read on every decision and the clock is the clock of the store.
     */
    private fun underTermLimit(
        session: PolicySessionKey,
        capability: PolicyCapability,
        subject: String?,
        decision: PolicyDecision,
    ): PolicyDecision {
        if (!decision.allowed) return decision
        val checks = listOfNotNull(limits.limitOf(session, capability), subject?.let { limits.subjectLimitOf(session,capability,it) })
        return checks.fold(decision) { result, limit -> if (!result.allowed) result else when (limit) {
            PolicyTermLimit.Absent -> decision
            // A limit that cannot be read is never read as a limit that is not there.
            PolicyTermLimit.Unknown ->
                decision.copy(allowed = false, reason = PolicyReason.STORE_UNREADABLE, source = PolicySource.DEFAULT)
            is PolicyTermLimit.Until -> {
                val at = PolicyExpiry.millisOf(limit.expiresAt)
                if (at == null || clock.nowMillis() >= at) {
                    decision.copy(allowed = false, reason = PolicyReason.EXPIRED, source = PolicySource.CANONICAL_POLICY)
                } else {
                    decision
                }
            }
        } }
    }

    /**
     * The term the control plane set for one capability of one session, or null when it set none.
     *
     * A read for the screen: it says what the limit is, and it never lifts or shortens anything.
     */
    fun inboundTermLimit(session: PolicySessionKey, capability: PolicyCapability): String? =
        when (val limit = limits.limitOf(session, capability)) {
            PolicyTermLimit.Absent -> null
            PolicyTermLimit.Unknown -> null
            is PolicyTermLimit.Until -> limit.expiresAt
        }

    /**
     * Writes the term the control plane set for one capability of one session.
     *
     * The limit is written before it is answered, so a process that dies right after the answer does not bring a term
     * that ran out back to life. It is about a session of the control plane and nothing else, it restricts only what
     * this device already allows, and a limit that is later, the same or taken away changes nothing a call could feel —
     * which is exactly why the answer says whether the limit became stricter.
     */
    fun limitExpiryByControlPlane(
        session: PolicySessionKey,
        capability: PolicyCapability,
        expiresAt: String?,
        subject: String? = null,
    ): PolicyTermLimitOutcome = limitByControlPlane(
        session, capability, expiresAt?.let { PolicyTermLimit.Until(it) } ?: PolicyTermLimit.Absent, subject,
    )

    fun limitByControlPlane(
        session: PolicySessionKey,
        capability: PolicyCapability,
        term: PolicyTermLimit,
        subject: String? = null,
    ): PolicyTermLimitOutcome {
        if (session.namespace != PolicySessionNamespace.CANONICAL) {
            return PolicyTermLimitOutcome.Refused(PolicyTermLimitRefusal.NOT_A_CANONICAL_SESSION)
        }
        val writer = limitLog
            ?: return PolicyTermLimitOutcome.Refused(PolicyTermLimitRefusal.STORE_UNWRITABLE)
        return synchronized(lock) {
            writer.putTerm(session, capability, term, PolicyExpiry.format(clock.nowMillis()), subject)
        }
    }

    /**
     * The exact effective policy of one session.
     *
     * The snapshot holds one entry for every capability of the session and for every subject
     * the session knows, so a reader sees the truth of the session. A store that cannot be
     * read holds one entry that denies everything.
     */
    override fun effectivePolicy(session: PolicySessionKey): PolicySnapshot {
        val changes = try {
            readChanges()
        } catch (failure: Exception) {
            return PolicySnapshot(
                session = session,
                scope = scope,
                entries = listOf(
                    PolicyEntry(
                        capability = PolicyCapability.SESSION,
                        subject = null,
                        decision = PolicyDecision.denied(PolicyReason.STORE_UNREADABLE, PolicySource.DEFAULT),
                        change = null,
                    ),
                ),
                lastRevision = 0L,
            )
        }
        val ofSession = changes.filter { it.namespace == session.namespace && it.sessionId == session.sessionId }
        val entries = ArrayList<PolicyEntry>()
        for (capability in PolicyCapability.values()) {
            for (subject in PolicyEvaluation.subjectsOf(session, capability, changes)) {
                val deciding = PolicyEvaluation.decidingChange(session, capability, subject, changes)
                entries += PolicyEntry(
                    capability = capability,
                    subject = subject,
                    // The snapshot shows what a call of the session would really get, so the term the control plane
                    // set is read here exactly as it is read in a decision.
                    decision = underTermLimit(
                        session,
                        capability,
                        subject,
                        PolicyEvaluation.decide(
                            session = session,
                            capability = capability,
                            subject = subject,
                            changes = changes,
                            canonical = canonical,
                            configuration = configuration,
                            clock = clock,
                        ),
                    ),
                    change = deciding,
                )
            }
        }
        return PolicySnapshot(
            session = session,
            scope = scope,
            entries = entries,
            lastRevision = ofSession.maxOfOrNull { it.revision } ?: 0L,
        )
    }

    /** The sessions the store knows a change of. */
    override fun knownSessions(): List<PolicySessionKey> {
        val changes = try {
            readChanges()
        } catch (failure: Exception) {
            return emptyList()
        }
        val sessions = LinkedHashSet<PolicySessionKey>()
        for (change in changes) {
            sessions += change.session
        }
        return sessions.toList()
    }

    /**
     * The local override of one session, or null when the device holds none.
     *
     * The override is the change of the user of this device for the blanket of the session.
     * A store that cannot be read holds no override, so a revoke that cannot be read is never
     * claimed to be lifted either.
     */
    override fun localOverride(session: PolicySessionKey): PolicyChange? {
        val changes = try {
            readChanges()
        } catch (failure: Exception) {
            return null
        }
        return PolicyEvaluation.decidingChange(session, PolicyCapability.SESSION, null, changes)
    }

    /**
     * The changes of the store that wait to be reconciled with the control plane.
     *
     * The changes are the pending local decisions of this device. They carry no secret, so
     * they may be shown to the user and they may be carried to the control plane later. This
     * phase does not reconcile them: nothing of the store is ever sent anywhere, and the
     * phase that syncs them is not built.
     */
    fun pendingChanges(limit: Int = DEFAULT_PENDING_LIMIT): List<PolicyChange> {
        if (limit < 0) throw IllegalArgumentException("The number of changes to return is not a number")
        val changes = try {
            readChanges()
        } catch (failure: Exception) {
            return emptyList()
        }
        val ordered = changes.sortedBy { it.revision }
        return if (ordered.size <= limit) ordered else ordered.subList(0, limit)
    }

    /**
     * The changes of the store.
     *
     * The result is empty when the store holds nothing yet. A change of a foreign scope is
     * never read as a change of this scope, so a store that was mixed up is refused instead of
     * being read.
     */
    fun readChanges(): List<PolicyChange> {
        val changes = log.read()
        for (change in changes) {
            if (change.scopeDigest != scope.digest) {
                throw PolicyStoreException("The policy store holds a change of another scope", null)
            }
        }
        return changes
    }

    /**
     * The privileged writer of this store.
     *
     * Only the trusted code of the user calls this: the screen of the policy and the operator
     * of the local tasks. A runtime of a session never holds a writer.
     */
    fun operatorWriter(): PolicyWriter = StoreWriter()

    /** The operator of the policy of this device, for the trusted code of the user. */
    fun policyOperator(): PolicyOperator = PolicyOperator(operatorWriter())

    /**
     * The writer of the store.
     *
     * The writer hands every change a revision that is one above the highest revision of the
     * store, so the order of the changes of the store is the order of their revisions. A
     * request that cannot be honoured is refused and nothing is written.
     */
    private inner class StoreWriter : PolicyWriter {
        override fun record(request: PolicyChangeRequest): PolicyWriteResult {
            if (request.capability == PolicyCapability.SESSION && request.effect == PolicyEffect.ALLOW) {
                // The blanket of a session is never granted. A grant always names the
                // capability it grants.
                return PolicyWriteResult.Refused(PolicyWriteRefusal.BLANKET_ALLOW_REFUSED)
            }
            if (request.subject != null && request.subject.isBlank()) {
                return PolicyWriteResult.Refused(PolicyWriteRefusal.SUBJECT_REFUSED)
            }
            val expiresAt = request.expiresAt
            if (expiresAt != null) {
                // A revoke that ran out would open again on its own, so a deny never carries a
                // term. A value that is not an instant is not a term at all.
                if (request.effect != PolicyEffect.ALLOW) {
                    return PolicyWriteResult.Refused(PolicyWriteRefusal.EXPIRY_ON_DENY_REFUSED)
                }
                if (!PolicyExpiry.isInstant(expiresAt)) {
                    return PolicyWriteResult.Refused(PolicyWriteRefusal.EXPIRY_REFUSED)
                }
            }
            val result = synchronized(lock) {
                val changes = try {
                    readChanges()
                } catch (failure: Exception) {
                    return@synchronized PolicyWriteResult.Refused(PolicyWriteRefusal.STORE_UNWRITABLE)
                }
                val revision = (changes.maxOfOrNull { it.revision } ?: 0L) + 1L
                val change = PolicyChange.create(scope, request, revision, NodeProcess.now(), request.origin)
                val written = try {
                    log.append(change)
                } catch (failure: Exception) {
                    return@synchronized PolicyWriteResult.Refused(PolicyWriteRefusal.STORE_UNWRITABLE)
                }
                if (!written) {
                    return@synchronized PolicyWriteResult.Refused(PolicyWriteRefusal.STORE_UNWRITABLE)
                }
                PolicyWriteResult.Recorded(change)
            }
            if (result is PolicyWriteResult.Recorded) PolicyRestrictionEvents.publish(result.change)
            return result
        }
    }

    companion object {
        private val SCOPE_LOCKS = Array(32) { Any() }

        /** The number of hex characters of the digest of a scope. */
        const val SCOPE_DIGEST_LENGTH = 64

        /** The name of the directory of the policy in the private directory of the app. */
        const val DIRECTORY_NAME = "policy"

        /** The name of the file that holds the changes of one scope. */
        const val CHANGES_FILE_NAME = "changes.log"

        /** The number of changes that are returned when no other number is asked for. */
        const val DEFAULT_PENDING_LIMIT = 64

        /**
         * Opens the store of one scope on the disk of the device.
         *
         * The directory of the store is named by the digest of the scope, so two scopes never
         * share a file. The directory lives outside of the backup, so a policy of this device
         * never travels to another one.
         */
        fun open(
            context: Context,
            scope: PolicyAppScope,
            canonical: CanonicalPolicyProvider = CanonicalPolicyProvider.denyAll(),
            configuration: PolicyScopeConfiguration = PolicyScopeConfiguration(),
        ): PolicyStore {
            val directory = File(context.noBackupFilesDir, DIRECTORY_NAME).resolve(scope.digest)
            val limits = FilePolicyTermLimitLog(File(directory, FilePolicyTermLimitLog.FILE_NAME))
            return PolicyStore(
                scope = scope,
                log = FilePolicyChangeLog(File(directory, CHANGES_FILE_NAME)),
                canonical = canonical,
                configuration = configuration,
                limits = limits,
                limitLog = limits,
            )
        }

        /** Opens a store that lives in the memory of the process. */
        fun inMemory(
            scope: PolicyAppScope,
            canonical: CanonicalPolicyProvider = CanonicalPolicyProvider.denyAll(),
            configuration: PolicyScopeConfiguration = PolicyScopeConfiguration(),
            clock: PolicyClock = PolicyClock.system(),
        ): PolicyStore = PolicyStore(scope, MemoryPolicyChangeLog(), canonical, configuration, clock)
    }
}
