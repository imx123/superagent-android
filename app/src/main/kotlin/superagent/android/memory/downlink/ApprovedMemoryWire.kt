package superagent.android.memory.downlink

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The scope of a long term memory, with the names the contract of the control plane uses.
 *
 * The enum is closed. A scope this client does not know is never read as another scope, so a
 * memory of a scope the contract does not have never reaches the local cache and never reaches
 * a reader of this device.
 */
internal enum class ApprovedMemoryScopeType(val wire: String) {
    /** The facts of the user as a whole. They carry no machine identity. */
    USER_GLOBAL("user_global"),

    /** The facts of one machine, for example the drives and the toolchain of a node. */
    NODE_ENV("node_env"),

    /** The facts of one project. The control plane decides who may read them. */
    PROJECT("project"),
    ;

    companion object {
        /** The scope of a wire value, or null when the value is not a scope of the contract. */
        fun of(wire: String): ApprovedMemoryScopeType? = values().firstOrNull { it.wire == wire }
    }
}

/**
 * One entry of the manifest: the identity of a memory and the digest of its content.
 *
 * The entry carries the least the reconciliation needs: the id of the memory, the fingerprint
 * of its content and the scope it belongs to. It never carries the content itself, so a
 * manifest of a whole account never carries the text of a single memory.
 */
internal data class ApprovedMemoryManifestEntry(
    val memoryId: String,
    val fingerprint: String,
    val scopeType: ApprovedMemoryScopeType,
    val scopeId: String,
)

/**
 * One page of the manifest.
 *
 * The page names the snapshot of the round it belongs to. Every page of one round carries the
 * same snapshot, so a page of another round is never mixed into a round of this one.
 */
internal data class ApprovedMemoryManifestPage(
    val snapshot: String,
    val entries: List<ApprovedMemoryManifestEntry>,
    /** The id the next page starts after, or null when this page is the last one. */
    val nextAfter: String?,
)

/** One body of a memory, with the identity the manifest gave for it. */
internal data class ApprovedMemoryBodyRecord(
    val memoryId: String,
    val fingerprint: String,
    val scopeType: ApprovedMemoryScopeType,
    val scopeId: String,
    val content: String,
)

/** The bodies of one batch. The batch names the snapshot it was read under. */
internal data class ApprovedMemoryBodyBatch(
    val snapshot: String,
    val records: List<ApprovedMemoryBodyRecord>,
)

/** One record of the local cache of the approved memories. */
internal data class ApprovedMemoryRecord(
    val memoryId: String,
    val fingerprint: String,
    val scopeType: ApprovedMemoryScopeType,
    val scopeId: String,
    val content: String,
)

/**
 * The wire of the downlink of the approved memories.
 *
 * The control plane speaks one closed schema for the manifest and for the bodies, and this
 * file is the client side of it. Every value is read against the same rules the control plane
 * reads them with, so an answer this device cannot read is refused instead of being read as a
 * shorter one.
 *
 * **An answer that carries something unexpected is never read as a shorter answer.** A page
 * that names a scope this client does not know, a fingerprint that is not a fingerprint and a
 * page that carries more entries than the contract allows are all refused. A refused answer
 * never changes the local cache, so a broken control plane never empties the cache of this
 * device.
 */
internal object ApprovedMemoryWire {

    /** The largest number of entries one page of the manifest may carry. */
    const val MAX_PAGE_ENTRIES = 256

    /** The largest number of records one batch of bodies may carry. */
    const val MAX_BODY_RECORDS = 64

    /** The largest length of the id of a memory. */
    const val MAX_MEMORY_ID = 256

    /** The largest length of the id of a scope. */
    const val MAX_SCOPE_ID = 512

    /** The largest length of the id of a snapshot. */
    const val MAX_SNAPSHOT = 256

    /** The largest length of the content of one memory. */
    const val MAX_CONTENT = 256 * 1024

    /** The length of the fingerprint of a memory, in hexadecimal digits. */
    const val FINGERPRINT_LENGTH = 32

    /**
     * The body of a request for the bodies of a batch.
     *
     * The request carries the snapshot of the round and the ids of the memories whose bodies
     * are wanted, and nothing else. A request never carries a scope and never carries a
     * fingerprint, so the control plane decides the scope of every body it hands out and this
     * device never asks for a scope it was not given.
     */
    fun encodeBodiesRequest(snapshot: String, memoryIds: List<String>): String {
        val ids = memoryIds.joinToString(separator = ",") { quote(it) }
        return "{\"snapshot\":" + quote(snapshot) + ",\"memoryIds\":[" + ids + "]}"
    }

    /** Reads one page of the manifest, or null when the answer is not a page of the contract. */
    fun decodeManifestPage(body: String): ApprovedMemoryManifestPage? {
        val root = objectOf(body) ?: return null
        val snapshot = root.text("snapshot")?.takeIf { it.isNotBlank() && it.length <= MAX_SNAPSHOT }
            ?: return null
        val entries = root.array("entries") ?: return null
        if (entries.size > MAX_PAGE_ENTRIES) return null
        val decoded = ArrayList<ApprovedMemoryManifestEntry>(entries.size)
        for (element in entries) {
            val entry = element as? JsonObject ?: return null
            val memoryId = entry.text("memoryId")?.takeIf(::isMemoryId) ?: return null
            val fingerprint = entry.text("fingerprint")?.takeIf(::isFingerprint) ?: return null
            val scopeType = entry.text("scopeType")?.let { ApprovedMemoryScopeType.of(it) } ?: return null
            val scopeId = entry.text("scopeId")?.takeIf { it.isNotBlank() && it.length <= MAX_SCOPE_ID }
                ?: return null
            decoded += ApprovedMemoryManifestEntry(memoryId, fingerprint, scopeType, scopeId)
        }
        val nextAfter = if ("nextAfter" in root) {
            val element = root["nextAfter"]
            if (element is JsonNull) {
                // A page that names no further page may say so with an empty value.
                null
            } else {
                val value = root.text("nextAfter") ?: return null
                if (!isMemoryId(value)) return null
                value
            }
        } else {
            null
        }
        return ApprovedMemoryManifestPage(snapshot, decoded, nextAfter)
    }

    /** Reads the bodies of one batch, or null when the answer is not a batch of the contract. */
    fun decodeBodies(body: String): ApprovedMemoryBodyBatch? {
        val root = objectOf(body) ?: return null
        val snapshot = root.text("snapshot")?.takeIf { it.isNotBlank() && it.length <= MAX_SNAPSHOT }
            ?: return null
        val records = root.array("records") ?: return null
        if (records.size > MAX_BODY_RECORDS) return null
        val decoded = ArrayList<ApprovedMemoryBodyRecord>(records.size)
        for (element in records) {
            val entry = element as? JsonObject ?: return null
            val memoryId = entry.text("memoryId")?.takeIf(::isMemoryId) ?: return null
            val fingerprint = entry.text("fingerprint")?.takeIf(::isFingerprint) ?: return null
            val scopeType = entry.text("scopeType")?.let { ApprovedMemoryScopeType.of(it) } ?: return null
            val scopeId = entry.text("scopeId")?.takeIf { it.isNotBlank() && it.length <= MAX_SCOPE_ID }
                ?: return null
            val content = entry.text("content") ?: return null
            if (content.length > MAX_CONTENT) return null
            decoded += ApprovedMemoryBodyRecord(memoryId, fingerprint, scopeType, scopeId, content)
        }
        return ApprovedMemoryBodyBatch(snapshot, decoded)
    }

    /** True when the text may be the id of a memory. */
    fun isMemoryId(value: String): Boolean =
        value.isNotBlank() && value.length <= MAX_MEMORY_ID &&
            value.none { it.isWhitespace() || it.isISOControl() }

    /**
     * The order of the control plane: the bytes of the id, one after the other.
     *
     * The manifest of the control plane is ordered by the memory id in the order of its
     * bytes, so a client that reads the pages checks the order with the very same rule
     * and never believes an order of its own. The order of the characters of a string is
     * not that order, because a character outside the basic plane is two characters in a
     * string and one in the bytes of the id.
     */
    fun compareIds(left: String, right: String): Int {
        val first = left.toByteArray(Charsets.UTF_8)
        val second = right.toByteArray(Charsets.UTF_8)
        val shared = minOf(first.size, second.size)
        for (index in 0 until shared) {
            val difference = (first[index].toInt() and 0xff) - (second[index].toInt() and 0xff)
            if (difference != 0) return difference
        }
        return first.size - second.size
    }

    /** True when the text is the fingerprint of a memory. */
    fun isFingerprint(value: String): Boolean =
        value.length == FINGERPRINT_LENGTH && value.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }

    /**
     * Writes a JSON string, the way the control plane writes it.
     *
     * A character outside the basic plane is written as it is and a surrogate that stands
     * alone is written as an escape, because the bytes of a lone surrogate are not bytes of
     * any character. The local cache is written with this escaping, so the file of the cache
     * can always be read back, even when a memory carries a character of its own.
     */
    fun quote(value: String): String {
        val text = StringBuilder(value.length + 2)
        text.append('"')
        var index = 0
        while (index < value.length) {
            val character = value[index]
            when {
                character == '"' -> text.append("\\\"")
                character == '\\' -> text.append("\\\\")
                character == '\b' -> text.append("\\b")
                character == '\t' -> text.append("\\t")
                character == '\n' -> text.append("\\n")
                character == '\u000c' -> text.append("\\f")
                character == '\r' -> text.append("\\r")
                character < ' ' -> text.append(unicodeEscape(character.code))
                character.isHighSurrogate() -> {
                    val next = value.getOrNull(index + 1)
                    if (next != null && next.isLowSurrogate()) {
                        text.append(character).append(next)
                        index += 1
                    } else {
                        text.append(unicodeEscape(character.code))
                    }
                }
                character.isLowSurrogate() -> text.append(unicodeEscape(character.code))
                else -> text.append(character)
            }
            index += 1
        }
        text.append('"')
        return text.toString()
    }

    /** The escape of a code point that has no bytes of its own. */
    private fun unicodeEscape(code: Int): String = "\\u" + code.toString(16).padStart(4, '0')
}

/** The body of an answer, when it is an object. */
private fun objectOf(body: String): JsonObject? =
    runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()

/** The text of a field, or null when the field is not a text. */
private fun JsonObject.text(name: String): String? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (!element.isString) return null
    return element.content
}

/** The array of a field, or null when the field is not an array. */
private fun JsonObject.array(name: String): JsonArray? = this[name] as? JsonArray
