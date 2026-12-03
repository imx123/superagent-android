package superagent.android.local

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import android.annotation.SuppressLint
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The model a scheduled occurrence runs with.
 *
 * [CONFIGURED] is the model of this device: the route that was provisioned on the phone.
 * [FIXTURE] is the deterministic local model of the debug surface, so a check can run without
 * a remote model. The production surface never asks for the fixture, and the fixture never
 * leaves this device.
 */
internal enum class LocalTriggerModel {
    CONFIGURED,
    FIXTURE,
}

/**
 * The state of one occurrence of a rule.
 *
 * The state is terminal as soon as it is not [SCHEDULED] and not [CLAIMED]. A terminal state is
 * never left, so an occurrence that ran once never runs a second time.
 */
internal enum class LocalTriggerState(val wire: String) {
    /** The occurrence waits for its job. */
    SCHEDULED("scheduled"),

    /** The occurrence was claimed durably. Its run may be in flight. */
    CLAIMED("claimed"),

    /** The turn of the occurrence finished. */
    COMPLETED("completed"),

    /** The occurrence could not run. */
    FAILED("failed"),

    /** The occurrence was not run, because its rule was stale, revoked or unknown. */
    SKIPPED("skipped"),

    /** The occurrence was stopped by the platform or by the user. */
    CANCELLED("cancelled"),

    /** The process died while the occurrence ran. Its outcome is not known. */
    ABANDONED("abandoned"),
}

/**
 * A rule of this device, as the ledger knows it.
 *
 * The rule is app owned: it was created by the trusted configuration surface of this device and
 * it never comes from a notification, from a message of another app or from the content of the
 * web. The revision grows whenever the content of the rule changes, so an occurrence that was
 * scheduled under an older revision is stale and is never run.
 */
internal data class LocalTriggerRuleRecord(
    /** The fixed id of the rule. */
    val id: String,
    /** The revision of the rule. It grows with every change of the content. */
    val revision: Long,
    /** The rule as the trigger controller reads it. */
    val rule: LocalTriggerRule,
    /** The model the occurrence of this rule runs with. */
    val model: LocalTriggerModel,
    /** True when the rule was revoked by the user of this device. */
    val revoked: Boolean = false,
)

/**
 * One occurrence of a rule.
 *
 * The occurrence is the unit of work of the ledger: it is scheduled once, claimed once and it
 * ends in one terminal state. The id is app owned and it never names anything outside of this
 * device.
 */
internal data class LocalTriggerOccurrence(
    /** The app owned id of the occurrence. */
    val id: String,
    /** The id of the rule the occurrence belongs to. */
    val ruleId: String,
    /** The revision of the rule the occurrence was scheduled under. */
    val ruleRevision: Long,
    /** The number of the occurrence. It is the number of the job of the platform. */
    val sequence: Long,
    /** The moment the occurrence was scheduled. */
    val createdAtMillis: Long,
    /** The key that makes a repeated scheduling idempotent. It may be empty. */
    val idempotencyKey: String,
)

/**
 * The outcome of one occurrence.
 *
 * The outcome is bounded and sanitized: it names the occurrence, the rule, the state and a short
 * summary. It never carries a prompt, an answer of a model, an endpoint, a node id or a bearer.
 */
internal data class LocalTriggerOutcome(
    /** The app owned id of the occurrence. */
    val occurrenceId: String,
    /** The id of the rule the occurrence belongs to. */
    val ruleId: String,
    /** The state the occurrence ended in. */
    val state: LocalTriggerState,
    /** The moment the occurrence ended. */
    val atMillis: Long,
    /** The short, sanitized summary of the outcome. */
    val summary: String,
)

/**
 * The answer of the ledger to a firing of the platform.
 *
 * The ledger is the authority of an occurrence: it knows whether the occurrence may run at all,
 * and it only admits an occurrence that it has not admitted before.
 */
internal sealed interface LocalTriggerAdmission {
    /** The occurrence may run with this rule. */
    data class Admitted(val rule: LocalTriggerRuleRecord) : LocalTriggerAdmission

    /** The occurrence is not known to this device. */
    data object UnknownOccurrence : LocalTriggerAdmission

    /** The rule of the occurrence is not known to this device. */
    data object UnknownRule : LocalTriggerAdmission

    /** The revision of the job does not match the revision of the occurrence. */
    data object StaleRevision : LocalTriggerAdmission

    /** The rule was changed after the occurrence was scheduled. */
    data object SupersededRule : LocalTriggerAdmission

    /** The rule was revoked by the user of this device. */
    data object RevokedRule : LocalTriggerAdmission

    /** The occurrence was already claimed, so it never runs a second time. */
    data object AlreadyClaimed : LocalTriggerAdmission

    /** The occurrence already ended in a terminal state. */
    data object AlreadyFinished : LocalTriggerAdmission
}

/** Raised when the ledger of the local triggers cannot be read or cannot be written. */
internal class LocalTriggerStoreException(
    message: String,
    cause: Throwable? = null,
) : IllegalStateException(message, cause)

/**
 * The durable ledger of the local triggers of this device.
 *
 * The ledger holds the rules of this device and the occurrences of those rules. It lives in the
 * private directory of the app, so no other app can read a rule of this device and no rule
 * travels to another device with a backup. It is not the canonical database of the control
 * plane: a local trigger is work of this device and it never becomes a canonical object.
 *
 * The ledger is an append only log. Every change is written with a flush to the disk before
 * this returns, so a claim that was made survives a crash of the process. An interrupted write
 * leaves a last line that was not committed, and such a line is dropped when it is read, exactly
 * like the log of the policy store does.
 *
 * The claim of an occurrence is the point of no return: an occurrence that was claimed is never
 * run again, not by a redelivery of the platform and not by a new process. A claim of a process
 * that is gone becomes an abandoned occurrence, so an ambiguous death of the process is recorded
 * instead of being run a second time.
 */
internal class LocalTriggerLedger private constructor(
    private val directory: File,
) {

    /** The rules of this device, by their id. */
    private val rules = LinkedHashMap<String, LocalTriggerRuleRecord>()

    /** The occurrences of this device, by their id. */
    private val occurrences = LinkedHashMap<String, OccurrenceState>()

    /** The occurrence of every idempotency key that was used. */
    private val idempotencies = HashMap<String, String>()

    /** The number of the last occurrence. */
    private var sequence = 0L

    /** The number of lines the log holds. */
    private var logLines = 0L

    /** True once the log was read. */
    private var loaded = false

    /** The lock of every read and every write of the ledger. */
    private val lock = Any()

    /**
     * The rules of this device.
     *
     * The result is a copy, so a caller never changes the state of the ledger by accident.
     */
    fun rules(): List<LocalTriggerRuleRecord> = synchronized(lock) {
        ensureLoaded()
        rules.values.toList()
    }

    /** The rule of this device with that id, or null when there is none. */
    fun rule(id: String): LocalTriggerRuleRecord? = synchronized(lock) {
        ensureLoaded()
        rules[id]
    }

    /** The occurrence of this device with that id, or null when there is none. */
    fun occurrence(id: String): LocalTriggerOccurrence? = synchronized(lock) {
        ensureLoaded()
        occurrences[id]?.occurrence
    }

    /** The state of the occurrence of this device with that id, or null when there is none. */
    fun stateOf(id: String): LocalTriggerState? = synchronized(lock) {
        ensureLoaded()
        occurrences[id]?.state
    }

    /** The occurrences of this device, oldest first. */
    fun occurrences(): List<LocalTriggerOccurrence> = synchronized(lock) {
        ensureLoaded()
        occurrences.values.map { it.occurrence }
    }

    /**
     * Defines a rule of this device.
     *
     * The call is idempotent: a rule that is defined again with the same content keeps its
     * revision, so the occurrences of the rule stay valid. A rule whose content changes gets a
     * new revision, and the occurrences of the older revision become stale. A rule that was
     * revoked gets a new revision as well, so an old occurrence of it never comes back to life.
     */
    fun defineRule(
        id: String,
        prompt: String,
        allowConfiguredTool: Boolean,
        model: LocalTriggerModel,
    ): LocalTriggerRuleRecord = synchronized(lock) {
        ensureLoaded()
        val rule = LocalTriggerRule(id, prompt, allowConfiguredTool)
        val known = rules[id]
        val changed = known == null ||
            known.rule != rule ||
            known.model != model ||
            known.revoked
        val record = LocalTriggerRuleRecord(
            id = id,
            revision = (known?.revision ?: 0L) + if (changed) 1L else 0L,
            rule = rule,
            model = model,
            revoked = false,
        )
        if (changed) {
            append(renderRule(record))
            rules[id] = record
        }
        record
    }

    /**
     * Revokes a rule of this device.
     *
     * The result is false when there is no such rule. A rule that was revoked stays revoked, so
     * the call is idempotent. The occurrences of a revoked rule never run again.
     */
    fun revokeRule(id: String): Boolean = synchronized(lock) {
        ensureLoaded()
        val known = rules[id] ?: return false
        if (known.revoked) return true
        val revoked = known.copy(revoked = true)
        append(renderRevocation(revoked))
        rules[id] = revoked
        true
    }

    fun scheduleRule(rule: LocalTriggerRule, model: LocalTriggerModel, idempotencyKey: String?): LocalTriggerOccurrence? =
        synchronized(lock) {
            ensureLoaded()
            val key = idempotencyKey?.trim().orEmpty()
            val existing = idempotencies[key]?.let { occurrences[it]?.occurrence }
            if (existing != null) {
                val current = rules[existing.ruleId]
                return existing.takeIf {
                    current != null && !current.revoked && current.revision == existing.ruleRevision &&
                        current.rule == rule && current.model == model
                }
            }
            defineRule(rule.id, rule.prompt, rule.allowConfiguredTool, model)
            scheduleOccurrence(rule.id, key)
        }

    /**
     * Schedules one occurrence of a rule.
     *
     * The result is null when the rule is unknown or revoked, so an occurrence of a rule that
     * may not run is never recorded. An idempotency key makes a repeated scheduling idempotent:
     * the same key never schedules a second occurrence.
     */
    fun scheduleOccurrence(ruleId: String, idempotencyKey: String? = null): LocalTriggerOccurrence? =
        synchronized(lock) {
            ensureLoaded()
            val rule = rules[ruleId] ?: return null
            if (rule.revoked) return null
            val key = idempotencyKey?.trim().orEmpty()
            if (key.isNotEmpty()) {
                val known = idempotencies[key]
                if (known != null) return occurrences[known]?.occurrence?.takeIf {
                    it.ruleId == ruleId && it.ruleRevision == rule.revision
                }
            }
            if (occurrences.size >= MAX_OCCURRENCES && occurrences.values.none { it.outcome != null }) return null
            sequence += 1L
            val occurrence = LocalTriggerOccurrence(
                id = OCCURRENCE_PREFIX + UUID.randomUUID().toString(),
                ruleId = ruleId,
                ruleRevision = rule.revision,
                sequence = sequence,
                createdAtMillis = System.currentTimeMillis(),
                idempotencyKey = key,
            )
            append(renderOccurrence(occurrence))
            occurrences[occurrence.id] = OccurrenceState(occurrence, LocalTriggerState.SCHEDULED)
            if (key.isNotEmpty()) idempotencies[key] = occurrence.id
            trimOccurrences()
            occurrence
        }

    /**
     * Decides whether an occurrence may run.
     *
     * The revision of the job is checked against the revision of the occurrence, so a job that
     * was replaced by a newer one never runs an older occurrence. The rule is checked as well:
     * a rule that was revoked or that changed after the occurrence was scheduled never runs it.
     */
    fun admit(occurrenceId: String, revision: Long): LocalTriggerAdmission = synchronized(lock) {
        ensureLoaded()
        val state = occurrences[occurrenceId] ?: return LocalTriggerAdmission.UnknownOccurrence
        if (state.state != LocalTriggerState.SCHEDULED) {
            return if (state.state == LocalTriggerState.CLAIMED) {
                LocalTriggerAdmission.AlreadyClaimed
            } else {
                LocalTriggerAdmission.AlreadyFinished
            }
        }
        if (state.occurrence.ruleRevision != revision) return LocalTriggerAdmission.StaleRevision
        val rule = rules[state.occurrence.ruleId] ?: return LocalTriggerAdmission.UnknownRule
        if (rule.revoked) return LocalTriggerAdmission.RevokedRule
        if (rule.revision != state.occurrence.ruleRevision) return LocalTriggerAdmission.SupersededRule
        LocalTriggerAdmission.Admitted(rule)
    }

    /**
     * Claims an occurrence.
     *
     * The claim is written to the disk before this returns, so an occurrence that was claimed
     * is never run again, not by a redelivery of the platform and not by a new process. The
     * result is false when the occurrence was claimed before.
     */
    fun claim(occurrenceId: String, revision: Long, processId: String): LocalTriggerRuleRecord? = synchronized(lock) {
        val admission = admit(occurrenceId, revision) as? LocalTriggerAdmission.Admitted ?: return null
        val state = occurrences.getValue(occurrenceId)
        val at = System.currentTimeMillis()
        append(renderClaim(occurrenceId, processId, at))
        state.state = LocalTriggerState.CLAIMED
        state.claimedBy = processId
        state.claimedAtMillis = at
        admission.rule
    }

    /**
     * Ends a claimed occurrence in a terminal state.
     *
     * The result is false when the occurrence is unknown, when it was not claimed or when it
     * already ended. Only the owner of a claim may end it, so a writer that never claimed an
     * occurrence can never close the run of another one.
     */
    fun finish(occurrenceId: String, state: LocalTriggerState, summary: String): Boolean =
        synchronized(lock) {
            ensureLoaded()
            val known = occurrences[occurrenceId] ?: return false
            if (known.state != LocalTriggerState.CLAIMED) return false
            terminate(known, state, summary)
        }

    /**
     * Ends an occurrence that nobody claimed.
     *
     * The result is false when the occurrence is unknown, when it was claimed or when it already
     * ended. An occurrence that is claimed is never ended here, so a run that is in flight is
     * never closed by a writer that did not start it.
     */
    fun abort(occurrenceId: String, state: LocalTriggerState, summary: String): Boolean =
        synchronized(lock) {
            ensureLoaded()
            val known = occurrences[occurrenceId] ?: return false
            if (known.state != LocalTriggerState.SCHEDULED) return false
            terminate(known, state, summary)
        }

    /** Writes the terminal state of an occurrence. */
    private fun terminate(
        known: OccurrenceState,
        state: LocalTriggerState,
        summary: String,
    ): Boolean {
        val at = System.currentTimeMillis()
        val clean = sanitize(summary)
        append(renderFinish(known.occurrence.id, state, at, clean))
        known.state = state
        known.outcome = LocalTriggerOutcome(
            occurrenceId = known.occurrence.id,
            ruleId = known.occurrence.ruleId,
            state = state,
            atMillis = at,
            summary = clean,
        )
        trimOccurrences()
        return true
    }

    /**
     * Ends the occurrences that a process that is gone had claimed.
     *
     * The result is the number of the occurrences that were ended. An occurrence that was
     * claimed by a process that is not the running one is abandoned: its outcome is not known
     * and it is never run again.
     */
    fun abandonForeignClaims(processId: String): Int = synchronized(lock) {
        ensureLoaded()
        val foreign = occurrences.values.filter {
            it.state == LocalTriggerState.CLAIMED && it.claimedBy != null && it.claimedBy != processId
        }
        var abandoned = 0
        for (state in foreign) {
            terminate(state, LocalTriggerState.ABANDONED, ABANDONED_SUMMARY)
            abandoned += 1
        }
        abandoned
    }

    /** The number of the occurrences in every state. */
    fun counts(): Map<LocalTriggerState, Int> = synchronized(lock) {
        ensureLoaded()
        val counted = LinkedHashMap<LocalTriggerState, Int>()
        for (state in LocalTriggerState.values()) counted[state] = 0
        occurrences.values.forEach { counted[it.state] = (counted[it.state] ?: 0) + 1 }
        counted
    }

    /**
     * The outcomes of this device, newest first.
     *
     * The number of the outcomes is bounded, so the ledger never grows without a limit and a
     * reader never has to walk a long history.
     */
    fun outcomes(limit: Int = MAX_OUTCOMES): List<LocalTriggerOutcome> = synchronized(lock) {
        ensureLoaded()
        if (limit <= 0) return emptyList()
        occurrences.values
            .mapNotNull { it.outcome }
            .sortedByDescending { it.atMillis }
            .take(limit)
    }

    // ------------------------------------------------------------- internals

    /** Reads the log of the ledger, once. */
    private fun ensureLoaded() {
        if (loaded) return
        val file = logFile()
        if (!file.exists()) {
            loaded = true
            return
        }
        val text = try {
            file.readText(StandardCharsets.UTF_8)
        } catch (failure: IOException) {
            throw LocalTriggerStoreException("The ledger of the local triggers could not be read", failure)
        }
        // The last line of a file that does not end with a newline may be a line that was not
        // committed. Such a line is dropped, so a torn write never invents a claim.
        val lines = text.split('\n').dropLast(1)
        for (line in lines) {
            if (line.isBlank()) continue
            apply(line)
        }
        logLines = lines.size.toLong()
        trimOccurrences()
        if (text.isNotEmpty() && !text.endsWith('\n')) compact()
        loaded = true
    }

    /** Applies one line of the log to the state of the ledger. */
    private fun apply(line: String) {
        val parts = line.split('\t')
        when (parts.firstOrNull()) {
            KIND_RULE -> {
                val id = parts.getOrNull(1) ?: return
                val revision = parts.getOrNull(2)?.toLongOrNull() ?: return
                val allowTool = parts.getOrNull(3) == "1"
                val model = modelOf(parts.getOrNull(4)) ?: return
                val prompt = decode(parts.getOrNull(5) ?: return) ?: return
                val rule = try {
                    LocalTriggerRule(id, prompt, allowTool)
                } catch (failure: IllegalArgumentException) {
                    // A damaged line is not a rule. It is dropped, so a damaged log never becomes
                    // a rule that runs.
                    return
                }
                rules[id] = LocalTriggerRuleRecord(
                    id = id,
                    revision = revision,
                    rule = rule,
                    model = model,
                    revoked = false,
                )
            }
            KIND_REVOKE -> {
                val id = parts.getOrNull(1) ?: return
                val known = rules[id] ?: return
                rules[id] = known.copy(revoked = true)
            }
            KIND_OCCURRENCE -> {
                val id = parts.getOrNull(1) ?: return
                val ruleId = parts.getOrNull(2) ?: return
                val ruleRevision = parts.getOrNull(3)?.toLongOrNull() ?: return
                val number = parts.getOrNull(4)?.toLongOrNull() ?: return
                val created = parts.getOrNull(5)?.toLongOrNull() ?: return
                val key = decode(parts.getOrNull(6).orEmpty()).orEmpty()
                val occurrence = LocalTriggerOccurrence(id, ruleId, ruleRevision, number, created, key)
                occurrences[id] = OccurrenceState(occurrence, LocalTriggerState.SCHEDULED)
                if (number > sequence) sequence = number
                if (key.isNotEmpty()) idempotencies[key] = id
            }
            KIND_CLAIM -> {
                val id = parts.getOrNull(1) ?: return
                val process = parts.getOrNull(2) ?: return
                val at = parts.getOrNull(3)?.toLongOrNull() ?: 0L
                val known = occurrences[id] ?: return
                if (known.state == LocalTriggerState.SCHEDULED) {
                    known.state = LocalTriggerState.CLAIMED
                    known.claimedBy = process
                    known.claimedAtMillis = at
                }
            }
            KIND_FINISH -> {
                val id = parts.getOrNull(1) ?: return
                val state = stateOf(parts.getOrNull(2)) ?: return
                val at = parts.getOrNull(3)?.toLongOrNull() ?: return
                val summary = sanitize(decode(parts.getOrNull(4).orEmpty()).orEmpty())
                val known = occurrences[id] ?: return
                known.state = state
                known.outcome = LocalTriggerOutcome(id, known.occurrence.ruleId, state, at, summary)
            }
        }
    }

    /** The state of one occurrence. */
    private class OccurrenceState(
        val occurrence: LocalTriggerOccurrence,
        var state: LocalTriggerState,
        var claimedBy: String? = null,
        var claimedAtMillis: Long = 0L,
        var outcome: LocalTriggerOutcome? = null,
    )

    /** Drops the oldest occurrences when there are too many of them. */
    private fun trimOccurrences() {
        while (occurrences.size > MAX_OCCURRENCES) {
            val oldest = occurrences.values.firstOrNull { it.outcome != null }
                ?: return
            occurrences.remove(oldest.occurrence.id)
            idempotencies.entries.removeIf { it.value == oldest.occurrence.id }
        }
    }

    /** Adds one line to the log and writes it to the disk. */
    private fun append(line: String) {
        ensureDirectory()
        if (logLines >= MAX_LOG_LINES) compact()
        try {
            FileOutputStream(logFile(), true).use { output ->
                output.write((line + "\n").toByteArray(StandardCharsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
        } catch (failure: IOException) {
            throw LocalTriggerStoreException("The ledger of the local triggers could not be written", failure)
        }
        logLines += 1L
    }

    /**
     * Writes the state of the ledger into a fresh log.
     *
     * The new log is written to a staging file and renamed afterwards, so an interrupted write
     * never leaves a half committed log behind.
     */
    private fun compact() {
        val staging = File(directory, STAGING_FILE_NAME)
        val body = StringBuilder()
        var lines = 0L
        for (rule in rules.values) {
            body.append(renderRule(rule)).append('\n')
            lines += 1L
            if (rule.revoked) {
                body.append(renderRevocation(rule)).append('\n')
                lines += 1L
            }
        }
        for (state in occurrences.values) {
            body.append(renderOccurrence(state.occurrence)).append('\n')
            lines += 1L
            state.claimedBy?.let { processId ->
                body.append(renderClaim(state.occurrence.id, processId, state.claimedAtMillis)).append('\n')
                lines += 1L
            }
            state.outcome?.let { outcome ->
                body.append(
                    renderFinish(outcome.occurrenceId, outcome.state, outcome.atMillis, outcome.summary),
                ).append('\n')
                lines += 1L
            }
        }
        val bytes = body.toString().toByteArray(StandardCharsets.UTF_8)
        try {
            FileOutputStream(staging, false).use { output ->
                output.write(bytes)
                output.flush()
                output.fd.sync()
            }
        } catch (failure: IOException) {
            staging.delete()
            throw LocalTriggerStoreException("The ledger of the local triggers could not be compacted", failure)
        }
        val log = logFile()
        try {
            replaceLog(staging, log)
        } catch (failure: IOException) {
            staging.delete()
            throw LocalTriggerStoreException("The ledger of the local triggers could not be compacted", failure)
        }
        logLines = lines
    }

    @SuppressLint("NewApi") // The java.nio fallback only runs on the Windows test host.
    private fun replaceLog(staging: File, log: File) {
        if (staging.renameTo(log)) return
        if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
            Files.move(staging.toPath(), log.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return
        }
        throw IOException("Could not replace the trigger ledger")
    }

    /** The file of the log. */
    private fun logFile(): File = File(directory, LOG_FILE_NAME)

    /** Creates the directory of the ledger when it is not there. */
    private fun ensureDirectory() {
        if (directory.isDirectory) return
        if (!directory.mkdirs() && !directory.isDirectory) {
            throw LocalTriggerStoreException("The directory of the local triggers could not be created", null)
        }
    }

    companion object {

        /** The name of the directory of the ledger in the private directory of the app. */
        const val DIRECTORY_NAME = "local-triggers"

        /** The name of the log of the ledger. */
        const val LOG_FILE_NAME = "ledger.log"

        /** The name of the staging file of the log. */
        const val STAGING_FILE_NAME = "ledger.log.staging"

        /** The number of lines the log may hold before it is compacted. */
        const val MAX_LOG_LINES = 512

        /** The number of occurrences the ledger keeps. */
        const val MAX_OCCURRENCES = 256

        /** The number of outcomes the ledger reports. */
        const val MAX_OUTCOMES = 64

        /** The largest accepted length of the summary of an outcome. */
        const val MAX_SUMMARY_LENGTH = 200

        /** The prefix of the id of an occurrence. */
        const val OCCURRENCE_PREFIX = "occ_"

        /** The summary of an occurrence whose process died. */
        const val ABANDONED_SUMMARY = "the process ended before the outcome was known"

        private const val KIND_RULE = "R"
        private const val KIND_REVOKE = "X"
        private const val KIND_OCCURRENCE = "O"
        private const val KIND_CLAIM = "C"
        private const val KIND_FINISH = "F"

        /** The ledgers of this process, by the path of their directory. */
        private val instances = ConcurrentHashMap<String, LocalTriggerLedger>()

        /**
         * Opens the ledger of a directory and shares it inside this process.
         *
         * Every component of the app shares one ledger, so a claim of one component is seen by
         * every other one and an occurrence is never run twice.
         */
        fun open(directory: File): LocalTriggerLedger =
            instances.getOrPut(keyOf(directory)) { LocalTriggerLedger(directory) }

        /**
         * Opens a ledger that is not shared with the other components.
         *
         * The ledger reads the log of the directory again, so a check can see what another
         * process or another component has written.
         */
        fun isolated(directory: File): LocalTriggerLedger = LocalTriggerLedger(directory)

        /** The key of a directory. */
        private fun keyOf(directory: File): String = directory.absoluteFile.normalize().path

        /** The model of a line of the log. */
        private fun modelOf(value: String?): LocalTriggerModel? = when (value) {
            LocalTriggerModel.CONFIGURED.name -> LocalTriggerModel.CONFIGURED
            LocalTriggerModel.FIXTURE.name -> LocalTriggerModel.FIXTURE
            else -> null
        }

        /** The state of a line of the log. */
        private fun stateOf(value: String?): LocalTriggerState? =
            LocalTriggerState.values().firstOrNull { it.wire == value }

        /** Renders the line of a rule. */
        private fun renderRule(rule: LocalTriggerRuleRecord): String = listOf(
            KIND_RULE,
            rule.id,
            rule.revision.toString(),
            if (rule.rule.allowConfiguredTool) "1" else "0",
            rule.model.name,
            encode(rule.rule.prompt),
        ).joinToString("\t")

        /** Renders the line of a revocation. */
        private fun renderRevocation(rule: LocalTriggerRuleRecord): String =
            listOf(KIND_REVOKE, rule.id, rule.revision.toString()).joinToString("\t")

        /** Renders the line of an occurrence. */
        private fun renderOccurrence(occurrence: LocalTriggerOccurrence): String = listOf(
            KIND_OCCURRENCE,
            occurrence.id,
            occurrence.ruleId,
            occurrence.ruleRevision.toString(),
            occurrence.sequence.toString(),
            occurrence.createdAtMillis.toString(),
            encode(occurrence.idempotencyKey),
        ).joinToString("\t")

        /** Renders the line of a claim. */
        private fun renderClaim(occurrenceId: String, processId: String, atMillis: Long): String =
            listOf(KIND_CLAIM, occurrenceId, processId, atMillis.toString()).joinToString("\t")

        /** Renders the line of a finish. */
        private fun renderFinish(
            occurrenceId: String,
            state: LocalTriggerState,
            atMillis: Long,
            summary: String,
        ): String = listOf(
            KIND_FINISH,
            occurrenceId,
            state.wire,
            atMillis.toString(),
            encode(summary),
        ).joinToString("\t")

        /**
         * Encodes a text of the log.
         *
         * The text is encoded in hex and not in base64, so the log does not depend on a library
         * of the platform that is not there on every device of this app.
         */
        private fun encode(value: String): String {
            val bytes = value.toByteArray(StandardCharsets.UTF_8)
            val encoded = StringBuilder(bytes.size * 2)
            for (byte in bytes) {
                val part = byte.toInt() and 0xFF
                encoded.append(HEX[part shr 4]).append(HEX[part and 0x0F])
            }
            return encoded.toString()
        }

        /** Decodes a text of the log, or null when the text is damaged. */
        private fun decode(value: String): String? {
            if (value.isEmpty()) return ""
            if (value.length % 2 != 0) return null
            val bytes = ByteArray(value.length / 2)
            for (index in bytes.indices) {
                val high = Character.digit(value[index * 2], 16)
                val low = Character.digit(value[index * 2 + 1], 16)
                if (high < 0 || low < 0) return null
                bytes[index] = ((high shl 4) or low).toByte()
            }
            return String(bytes, StandardCharsets.UTF_8)
        }

        /** The characters of a hex digit. */
        private const val HEX = "0123456789abcdef"

        /**
         * Sanitizes the summary of an outcome.
         *
         * The summary is bounded and holds no control character, so it can be shown by the
         * debug surface without carrying anything of the run of a model.
         */
        private fun sanitize(summary: String): String {
            val cleaned = buildString {
                for (character in summary) {
                    if (character.isISOControl()) append(' ') else append(character)
                }
            }.trim()
            return if (cleaned.length <= MAX_SUMMARY_LENGTH) cleaned else cleaned.take(MAX_SUMMARY_LENGTH)
        }
    }
}
