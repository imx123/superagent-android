package superagent.android.policy

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The term one capability of one session may not outlive, as the control plane set it.
 *
 * A limit is an **inbound** fact: the control plane published a state in which a grant of a session runs out at an
 * instant, and this device applies that instant to the session and the capability it names. A limit is not a grant and
 * it is not a change of the log of the policy: it is a ceiling over whatever this device already allows.
 *
 * **A limit can only take away.** It turns an allow into a deny from the moment it names, and it does nothing else. It
 * therefore cannot widen anything: a term that is longer, or a limit that is taken away again, never opens a permission
 * that a stricter local term, a local deny or the role, the Mandate or the ticket of the work closed. The local rules
 * are read first and decide on their own; the limit is read last and can only say no.
 *
 * A limit is durable: it is written to the disk before it is applied, so a process that dies between the pull and the
 * next call does not bring a term that already ran out back to life.
 */
internal sealed interface PolicyTermLimit {

    /** No limit is set for that capability of that session. */
    object Absent : PolicyTermLimit

    /** The capability may not be used from that instant on. */
    data class Until(val expiresAt: String) : PolicyTermLimit

    /**
     * The limits could not be read, so it is not known whether the capability may still be used.
     *
     * An unreadable limit is never read as an absent one: a file that is damaged is a file that may hold a term that
     * already ran out.
     */
    object Unknown : PolicyTermLimit
}

/** The limits of the terms of one store. */
internal interface PolicyTermLimits {

    /** The limit of one capability of one session. */
    fun limitOf(session: PolicySessionKey, capability: PolicyCapability): PolicyTermLimit

    fun subjectLimitOf(session: PolicySessionKey, capability: PolicyCapability, subject: String): PolicyTermLimit = PolicyTermLimit.Absent

    /** A store that holds no limit at all. */
    companion object {
        fun none(): PolicyTermLimits = object : PolicyTermLimits {
            override fun limitOf(session: PolicySessionKey, capability: PolicyCapability): PolicyTermLimit =
                PolicyTermLimit.Absent
        }
    }
}

/** What became of one limit the control plane asked for. */
internal sealed interface PolicyTermLimitOutcome {

    /** The limit was written, and it is stricter than the one this device held. */
    object Stricter : PolicyTermLimitOutcome

    /** The limit is the same as, or later than, the one this device already held; nothing became stricter. */
    object Unchanged : PolicyTermLimitOutcome

    /** Nothing was written, and the code says why. */
    data class Refused(val code: String) : PolicyTermLimitOutcome
}

/** The reasons a limit may be refused. */
internal object PolicyTermLimitRefusal {
    /** A limit of the control plane is about a session of the control plane. */
    const val NOT_A_CANONICAL_SESSION = "not-a-canonical-session"

    /** The instant is not an instant, so nothing was written. */
    const val EXPIRY_INVALID = "expiry-invalid"

    /** The limits could not be written. */
    const val STORE_UNWRITABLE = "store-unwritable"
}

/**
 * The limits of the terms that live on the disk of the device.
 *
 * The file lives in the directory of the policy store of one scope, outside of the backup, so the limits of one account
 * never travel to another device and never reach another account. Every line is one limit that was written; the last
 * line of a key is the limit that is in force, so a limit that is taken away again is a line with no instant and never
 * the absence of a line.
 *
 * The file is bounded: when it grows past [MAX_LINES] lines it is rewritten with the last line of every key, so a
 * device that is pulled for a long time does not grow a file without a limit.
 */
internal class FilePolicyTermLimitLog(private val file: File) : PolicyTermLimits {

    override fun limitOf(session: PolicySessionKey, capability: PolicyCapability): PolicyTermLimit = readLimit(session, capability, null)
    override fun subjectLimitOf(session: PolicySessionKey, capability: PolicyCapability, subject: String): PolicyTermLimit = readLimit(session, capability, subject)

    private fun readLimit(session: PolicySessionKey, capability: PolicyCapability, subject: String?): PolicyTermLimit {
        val lines = readLines() ?: return PolicyTermLimit.Unknown
        var limit: PolicyTermLimit = PolicyTermLimit.Absent
        for (line in lines) {
            val entry = parse(line) ?: return PolicyTermLimit.Unknown
            if (entry.subject != subject || entry.session != session.storageKey || entry.capability != capability.wire) continue
            limit = when (val expiresAt = entry.expiresAt) {
                null -> PolicyTermLimit.Absent
                else -> PolicyTermLimit.Until(expiresAt)
            }
        }
        return limit
    }

    /**
     * Writes one limit down.
     *
     * The answer says whether the limit became stricter than the one that was in force: a limit that is later, or the
     * same, or taken away, changes nothing a call could feel.
     */
    fun put(
        session: PolicySessionKey,
        capability: PolicyCapability,
        expiresAt: String?,
        at: String,
        subject: String? = null,
    ): PolicyTermLimitOutcome {
        if (expiresAt != null && !PolicyExpiry.isInstant(expiresAt)) {
            return PolicyTermLimitOutcome.Refused(PolicyTermLimitRefusal.EXPIRY_INVALID)
        }
        val previous = when (val limit = readLimit(session, capability, subject)) {
            PolicyTermLimit.Absent -> null
            PolicyTermLimit.Unknown -> return PolicyTermLimitOutcome.Refused(PolicyTermLimitRefusal.STORE_UNWRITABLE)
            is PolicyTermLimit.Until -> PolicyExpiry.millisOf(limit.expiresAt)
        }
        val next = expiresAt?.let { PolicyExpiry.millisOf(it) }
        if (next == previous) return PolicyTermLimitOutcome.Unchanged
        val body = "{\"session\":" + quote(session.storageKey) +
            ",\"capability\":" + quote(capability.wire) +
            (subject?.let { ",\"subject\":" + quote(it) } ?: "") +
            ",\"expiresAt\":" + (expiresAt?.let { quote(it) } ?: "null") +
            ",\"at\":" + quote(at) + "}"
        val lines = readLines()
        if (lines == null) return PolicyTermLimitOutcome.Refused(PolicyTermLimitRefusal.STORE_UNWRITABLE)
        try {
            if (lines.size + 1 > MAX_LINES) {
                writeAtomically(compacted(lines + body))
            } else {
                val parent = file.parentFile
                if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
                    return PolicyTermLimitOutcome.Refused(PolicyTermLimitRefusal.STORE_UNWRITABLE)
                }
                FileOutputStream(file, true).use { output ->
                    output.write((body + "\n").toByteArray(StandardCharsets.UTF_8))
                    output.flush()
                    output.fd.sync()
                }
            }
        } catch (failure: IOException) {
            return PolicyTermLimitOutcome.Refused(PolicyTermLimitRefusal.STORE_UNWRITABLE)
        }
        val stricter = next != null && (previous == null || next < previous)
        return if (stricter) PolicyTermLimitOutcome.Stricter else PolicyTermLimitOutcome.Unchanged
    }

    /** The lines of the file, or null when a file that is there cannot be read. */
    private fun readLines(): List<String>? {
        if (!file.exists()) return emptyList()
        val text = try {
            file.readText(StandardCharsets.UTF_8)
        } catch (failure: IOException) {
            return null
        }
        return text.split('\n').filter { it.isNotBlank() }
    }

    /** The last line of every key, so the file holds one line per limit. */
    private fun compacted(lines: List<String>): String {
        val last = LinkedHashMap<String, String>()
        for (line in lines) {
            val entry = parse(line) ?: continue
            last[entry.session + "\u0000" + entry.capability + "\u0000" + (entry.subject ?: "")] = line
        }
        return last.values.joinToString(separator = "\n", postfix = "\n")
    }

    /** Writes a whole file in one piece: a staging file, a flush and a rename. */
    private fun writeAtomically(body: String) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("The directory of the limits could not be created")
        }
        val staging = File(file.path + STAGING_SUFFIX)
        try {
            FileOutputStream(staging).use { output ->
                output.write(body.toByteArray(StandardCharsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
            if (!staging.renameTo(file)) {
                staging.delete()
                throw IOException("The limits could not be published")
            }
        } catch (failure: IOException) {
            staging.delete()
            throw failure
        }
    }

    /** One line of the file, or null when the line is not a limit. */
    private fun parse(line: String): Entry? {
        val root = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return null
        val session = root.text("session") ?: return null
        val capability = root.text("capability") ?: return null
        if (PolicyCapability.of(capability) == null) return null
        val expiresAt = if ("expiresAt" in root && root["expiresAt"] != kotlinx.serialization.json.JsonNull) {
            val text = root.text("expiresAt") ?: return null
            if (!PolicyExpiry.isInstant(text)) return null
            text
        } else {
            null
        }
        val subject = if ("subject" in root) root.text("subject") ?: return null else null
        return Entry(session, capability, expiresAt, subject)
    }

    /** One limit as it is written. */
    private data class Entry(val session: String, val capability: String, val expiresAt: String?, val subject: String?)

    companion object {
        /** The name of the file that holds the limits of one scope. */
        const val FILE_NAME = "term-limits.log"

        /** The largest number of lines the file may hold before it is rewritten with one line per limit. */
        const val MAX_LINES = 1024

        private const val STAGING_SUFFIX = ".staging"

        /** A JSON string, written the way the rest of the store writes it. */
        private fun quote(value: String): String {
            val text = StringBuilder(value.length + 2)
            text.append('"')
            for (character in value) {
                when {
                    character == '"' -> text.append("\\\"")
                    character == '\\' -> text.append("\\\\")
                    character < ' ' -> text.append("\\u").append(character.code.toString(16).padStart(4, '0'))
                    else -> text.append(character)
                }
            }
            text.append('"')
            return text.toString()
        }
    }
}

/** The text of a field, or null when the field is not a text. */
private fun JsonObject.text(name: String): String? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (!element.isString) return null
    return element.content
}
