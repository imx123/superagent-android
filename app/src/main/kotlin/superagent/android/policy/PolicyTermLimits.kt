package superagent.android.policy

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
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

    const val SUBJECT_INVALID = "subject-invalid"
    const val STORE_CORRUPT = "store-corrupt"
    const val STORE_UNREADABLE = "store-unreadable"

    /** The limits could not be written. */
    const val STORE_UNWRITABLE = "store-unwritable"
}

/**
 * Per-account terms. A new write stages, flushes and atomically publishes the whole committed snapshot.
 * The only append format supported on read is the pre-existing JSONL format. A physical tail without a
 * newline can be interrupted before its key or term is known; keep the committed prefix and carry
 * a restrictive uncertainty guard on the keys the tail could affect. A verified observation repairs its
 * own key, never clears other unresolved keys. Complete malformed frames are not treated like a torn append.
 */
internal class FilePolicyTermLimitLog(private val file: File) : PolicyTermLimits {

    private data class Key(
        val session: PolicySessionKey,
        val capability: PolicyCapability,
        val subject: String?,
    )

    private data class Entry(val key: Key, val term: PolicyTermLimit, val at: String)

    private data class Snapshot(
        val entries: Map<Key, Entry> = emptyMap(),
        val tail: LegacyTail? = null,
        val reconciled: Set<Key> = emptySet(),
    ) {
        fun ambiguous(key: Key): Boolean = key !in reconciled && tail?.couldName(key) == true
        fun termOf(key: Key): PolicyTermLimit =
            if (ambiguous(key)) PolicyTermLimit.Unknown else entries[key]?.term ?: PolicyTermLimit.Absent
    }

    private sealed interface Read {
        data class Ready(val value: Snapshot) : Read
        object Corrupt : Read
        object Unavailable : Read
    }

    override fun limitOf(session: PolicySessionKey, capability: PolicyCapability): PolicyTermLimit =
        readLimit(Key(session, capability, null))

    override fun subjectLimitOf(session: PolicySessionKey, capability: PolicyCapability, subject: String): PolicyTermLimit =
        readLimit(Key(session, capability, subject))

    private fun readLimit(key: Key): PolicyTermLimit {
        // Local tasks do not share the canonical account's term authority.
        if (key.session.namespace != PolicySessionNamespace.CANONICAL) return PolicyTermLimit.Absent
        if (!validSubject(key.subject)) return PolicyTermLimit.Unknown
        synchronized(FAILED_WRITES) {
            if (key in FAILED_WRITES[path()].orEmpty()) return PolicyTermLimit.Unknown
        }
        return when (val read = readSnapshot()) {
            is Read.Ready -> read.value.termOf(key)
            else -> PolicyTermLimit.Unknown
        }
    }

    fun put(
        session: PolicySessionKey,
        capability: PolicyCapability,
        expiresAt: String?,
        at: String,
        subject: String? = null,
    ): PolicyTermLimitOutcome = putTerm(
        session, capability, expiresAt?.let { PolicyTermLimit.Until(it) } ?: PolicyTermLimit.Absent, at, subject,
    )

    /** A trusted current observation of one exact key. Unknown is a real persisted restriction. */
    fun putTerm(
        session: PolicySessionKey,
        capability: PolicyCapability,
        term: PolicyTermLimit,
        at: String,
        subject: String? = null,
    ): PolicyTermLimitOutcome {
        if (session.namespace != PolicySessionNamespace.CANONICAL) {
            return PolicyTermLimitOutcome.Refused(PolicyTermLimitRefusal.NOT_A_CANONICAL_SESSION)
        }
        if (!validSubject(subject)) return PolicyTermLimitOutcome.Refused(PolicyTermLimitRefusal.SUBJECT_INVALID)
        val key = Key(session, capability, subject)
        if (!PolicyExpiry.isInstant(at) || (term is PolicyTermLimit.Until && !PolicyExpiry.isInstant(term.expiresAt))) {
            return refuse(key, PolicyTermLimitRefusal.EXPIRY_INVALID)
        }
        val snapshot = when (val read = readSnapshot()) {
            is Read.Ready -> read.value
            Read.Corrupt -> return refuse(key, PolicyTermLimitRefusal.STORE_CORRUPT)
            Read.Unavailable -> return refuse(key, PolicyTermLimitRefusal.STORE_UNREADABLE)
        }
        val previous = snapshot.termOf(key)
        if (!snapshot.ambiguous(key) && term == previous) {
            markRecovered(key)
            return PolicyTermLimitOutcome.Unchanged
        }
        val entries = snapshot.entries.toMutableMap()
        val tailCouldNameKey = snapshot.tail?.couldName(key) == true
        val repairComplete = snapshot.tail?.exactKey == key
        val tail = if (repairComplete) null else snapshot.tail
        val resolved = if (repairComplete) emptySet() else snapshot.reconciled + if (tailCouldNameKey) setOf(key) else emptySet()
        // Keep an explicit null frame if it proves this key was observed after an uncertain suffix.
        if (term == PolicyTermLimit.Absent && key !in resolved) entries.remove(key)
        else entries[key] = Entry(key, term, at)
        val next = Snapshot(entries, tail, resolved)
        try {
            writeAtomically(next)
        } catch (_: IOException) {
            return refuse(key, PolicyTermLimitRefusal.STORE_UNWRITABLE)
        } catch (_: SecurityException) {
            return refuse(key, PolicyTermLimitRefusal.STORE_UNWRITABLE)
        }
        markRecovered(key)
        val oldExpiry = (previous as? PolicyTermLimit.Until)?.expiresAt?.let(PolicyExpiry::millisOf)
        val newExpiry = (term as? PolicyTermLimit.Until)?.expiresAt?.let(PolicyExpiry::millisOf)
        return if (term == PolicyTermLimit.Unknown && previous != term ||
            newExpiry != null && previous != PolicyTermLimit.Unknown && (oldExpiry == null || newExpiry < oldExpiry)
        ) PolicyTermLimitOutcome.Stricter else PolicyTermLimitOutcome.Unchanged
    }

    private fun path(): String = file.absolutePath

    private fun refuse(key: Key, code: String): PolicyTermLimitOutcome.Refused {
        // A durable write that cannot be made must not leave the affected key open in the still-running app.
        synchronized(FAILED_WRITES) { FAILED_WRITES.getOrPut(path()) { mutableSetOf() }.add(key) }
        return PolicyTermLimitOutcome.Refused(code)
    }

    private fun markRecovered(key: Key) {
        synchronized(FAILED_WRITES) {
            val keys = FAILED_WRITES[path()] ?: return
            keys.remove(key)
            if (keys.isEmpty()) FAILED_WRITES.remove(path())
        }
    }

    private fun readSnapshot(): Read {
        val bytes = try {
            file.readBytes()
        } catch (_: java.io.FileNotFoundException) {
            // On a permission failure Java can also use FileNotFoundException. A real existing
            // path, or an unknown path, is not an empty journal.
            val absent = runCatching { isProvenAbsent() }.getOrDefault(false)
            return if (absent) Read.Ready(Snapshot()) else Read.Unavailable
        } catch (_: IOException) {
            return Read.Unavailable
        } catch (_: SecurityException) {
            return Read.Unavailable
        }
        val boundary = bytes.indexOfLast { it == 10.toByte() } + 1
        val complete = try {
            StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes, 0, boundary)).toString()
        } catch (_: IOException) {
            return Read.Corrupt
        }
        val entries = LinkedHashMap<Key, Entry>()
        val resolved = mutableSetOf<Key>()
        var uncertain: LegacyTail? = null
        for (line in complete.lineSequence()) {
            if (line.isBlank()) continue
            val obj = readObject(line) ?: return Read.Corrupt
            if (obj.containsKey(TAIL_FIELD)) {
                if (uncertain != null || obj.size != 1) return Read.Corrupt
                uncertain = obj.text(TAIL_FIELD)?.let(LegacyTail::parse) ?: return Read.Corrupt
            } else {
                val entry = parse(obj) ?: return Read.Corrupt
                entries[entry.key] = entry
                if (uncertain != null) {
                    if (!uncertain.couldName(entry.key)) return Read.Corrupt
                    resolved += entry.key
                }
            }
        }
        if (boundary != bytes.size) {
            if (uncertain != null || bytes.size - boundary > MAX_TAIL_LENGTH) return Read.Corrupt
            // Decode strictly except for an incomplete final UTF-8 code point. An interior
            // invalid byte must not turn into a replacement character in a different resource key.
            val length = bytes.size - boundary
            val decoded = CharBuffer.allocate(length)
            val decoder = StandardCharsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            if (!decoder.decode(ByteBuffer.wrap(bytes, boundary, length), decoded, false).isUnderflow) return Read.Corrupt
            decoded.flip()
            uncertain = LegacyTail.parse(decoded.toString()) ?: return Read.Corrupt
        }
        return Read.Ready(Snapshot(entries, uncertain, resolved))
    }

    private fun isProvenAbsent(): Boolean {
        var path = file.absoluteFile
        while (true) {
            val parent = path.parentFile ?: return false
            if (parent.isDirectory) return parent.list()?.contains(path.name) == false
            if (parent.exists()) return false
            path = parent
        }
    }

    private fun writeAtomically(snapshot: Snapshot) {
        val parent = file.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw IOException("The directory of the limits could not be created")
        }
        val staging = File(file.path + ".staging")
        try {
            FileOutputStream(staging).use { output ->
                val writer = output.bufferedWriter(StandardCharsets.UTF_8)
                for (entry in snapshot.entries.values) {
                    if (entry.key !in snapshot.reconciled) writer.appendLine(encode(entry))
                }
                snapshot.tail?.let { writer.appendLine("{\"$TAIL_FIELD\":" + quote(it.raw) + "}") }
                for (key in snapshot.reconciled) writer.appendLine(encode(snapshot.entries.getValue(key)))
                writer.flush()
                output.fd.sync()
            }
            // Android/Linux rename is atomic and replaces the old file. Desktop JVMs may need
            // the NIO equivalent to replace an existing path; never delete the live file first.
            if (!staging.renameTo(file)) {
                if (hasNioAtomicMove()) {
                    Files.move(staging.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                } else {
                    throw IOException("The limits could not be published")
                }
            }
        } finally {
            staging.delete()
        }
    }

    // Android always has '/' and observes the API gate. Windows JDK tests short
    // circuit before touching the Android stub and need NIO to replace a path.
    @androidx.annotation.ChecksSdkIntAtLeast(api = 26)
    private fun hasNioAtomicMove(): Boolean = File.separatorChar == '\\' || android.os.Build.VERSION.SDK_INT >= 26

    private fun encode(entry: Entry): String = "{\"session\":" + quote(entry.key.session.storageKey) +
        ",\"capability\":" + quote(entry.key.capability.wire) +
        (entry.key.subject?.let { ",\"subject\":" + quote(it) } ?: "") +
        ",\"expiresAt\":" + ((entry.term as? PolicyTermLimit.Until)?.expiresAt?.let(::quote) ?: "null") +
        (if (entry.term == PolicyTermLimit.Unknown) ",\"unknown\":true" else "") +
        ",\"at\":" + quote(entry.at) + "}"

    private fun parse(obj: JsonObject): Entry? {
        if (obj.keys.any { it !in setOf("session", "capability", "subject", "expiresAt", "unknown", "at") }) return null
        val session = obj.text("session")?.takeIf { it.startsWith(CANONICAL_PREFIX) }
            ?.removePrefix(CANONICAL_PREFIX)?.let(PolicySessionKey::canonicalOrNull) ?: return null
        val capability = obj.text("capability")?.let(PolicyCapability::of) ?: return null
        val subject = if ("subject" in obj) obj.text("subject") ?: return null else null
        if (!validSubject(subject)) return null
        val at = obj.text("at")?.takeIf(PolicyExpiry::isInstant) ?: return null
        val value = obj["expiresAt"] ?: return null
        val term = when {
            "unknown" in obj -> if (obj["unknown"] == JsonPrimitive(true) && value == JsonNull) {
                PolicyTermLimit.Unknown
            } else return null
            value == JsonNull -> PolicyTermLimit.Absent
            else -> {
                val until = obj.text("expiresAt")?.takeIf(PolicyExpiry::isInstant) ?: return null
                if (subject != null && until == LEGACY_UNKNOWN_TERM) PolicyTermLimit.Unknown else PolicyTermLimit.Until(until)
            }
        }
        return Entry(Key(session, capability, subject), term, at)
    }

    /**
     * Compare only the key prefix that the interrupted writer physically supplied. The field order
     * is from the legacy writer; the lifetime and timestamp are deliberately not evidence of a
     * committed mutation. A partially written key guards all compatible keys and no others.
     */
    private data class LegacyTail(val raw: String, val exactKey: Key? = null) {
        fun couldName(key: Key): Boolean {
            if (exactKey != null) return exactKey == key
            val keyPrefix = ROW_START + quote(key.session.storageKey) +
                CAPABILITY_FIELD + quote(key.capability.wire) +
                (key.subject?.let { SUBJECT_FIELD + quote(it) } ?: "") +
                EXPIRY_FIELD
            return keyPrefix.startsWith(raw)
        }

        companion object {
            fun parse(raw: String): LegacyTail? {
                if (raw.isEmpty() || raw.length > MAX_TAIL_LENGTH || raw.contains('\n')) return null
                if (ROW_START.startsWith(raw)) return LegacyTail(raw)
                if (!raw.startsWith(ROW_START)) return null
                val reader = TailReader(raw, ROW_START.length)
                val sessionValue = reader.quoted() ?: return if (reader.partial) LegacyTail(raw) else null
                val session = sessionValue.takeIf { it.startsWith(CANONICAL_PREFIX) }
                    ?.removePrefix(CANONICAL_PREFIX)?.let(PolicySessionKey::canonicalOrNull) ?: return null
                if (!reader.literal(CAPABILITY_FIELD)) return if (reader.partial) LegacyTail(raw) else null
                val capValue = reader.quoted() ?: return if (reader.partial) LegacyTail(raw) else null
                val cap = PolicyCapability.of(capValue) ?: return null
                val rest = raw.substring(reader.offset)
                if ((EXPIRY_FIELD.startsWith(rest) && EXPIRY_FIELD != rest) ||
                    (SUBJECT_FIELD.startsWith(rest) && SUBJECT_FIELD != rest)
                ) return LegacyTail(raw)
                val subject = if (reader.literal(SUBJECT_FIELD)) {
                    val value = reader.quoted() ?: return if (reader.partial) LegacyTail(raw) else null
                    if (!validSubject(value)) return null
                    value
                } else null
                if (!reader.literal(EXPIRY_FIELD)) return if (reader.partial) LegacyTail(raw) else null
                return LegacyTail(raw, Key(session, cap, subject))
            }
        }
    }

    /** Consumes only enough of the legacy serialization to establish the key, never the expiry. */
    private class TailReader(private val raw: String, start: Int) {
        var offset = start
            private set
        var partial = false
            private set

        fun literal(value: String): Boolean {
            partial = false
            if (!raw.startsWith(value, offset)) {
                partial = value.startsWith(raw.substring(offset))
                return false
            }
            offset += value.length
            return true
        }

        fun quoted(): String? {
            val start = offset
            if (!literal("\"")) return null
            var escaped = false
            while (offset < raw.length) {
                val c = raw[offset++]
                if (escaped) escaped = false
                else if (c == '\\') escaped = true
                else if (c == '"') {
                    val value = runCatching { Json.parseToJsonElement(raw.substring(start, offset)) }.getOrNull()
                    return (value as? JsonPrimitive)?.takeIf { it.isString }?.content
                } else if (c.isISOControl()) return null
            }
            partial = true
            return null
        }
    }

    companion object {
        const val FILE_NAME = "term-limits.log"
        private const val MAX_TAIL_LENGTH = 16 * 1024
        private const val CANONICAL_PREFIX = "canonical:"
        private const val ROW_START = "{\"session\":"
        private const val CAPABILITY_FIELD = ",\"capability\":"
        private const val SUBJECT_FIELD = ",\"subject\":"
        private const val EXPIRY_FIELD = ",\"expiresAt\":"
        private const val LEGACY_UNKNOWN_TERM = "1970-01-01T00:00:00.000Z"
        private const val TAIL_FIELD = "uncertainLegacyAppend"
        private val FAILED_WRITES = mutableMapOf<String, MutableSet<Key>>()

        private fun validSubject(value: String?): Boolean = value == null ||
            (value.isNotEmpty() && value.length <= PolicyChange.MAX_SUBJECT_LENGTH && value.none { it.isISOControl() })

        private fun readObject(line: String): JsonObject? =
            runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull()

        private fun quote(value: String): String = JsonPrimitive(value).toString()
    }
}

private fun JsonObject.text(name: String): String? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (!element.isString) return null
    return element.content
}
