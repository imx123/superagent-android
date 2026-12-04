package superagent.android.permission

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * One entry a conflict took away, remembered so that it can be given back — and only that entry.
 *
 * While a fork waits for the person, the stricter of the two sides is in force and this device takes away what the
 * stricter state does not hold. That taking away is written to the log of the policy as a denial of the control plane,
 * and from the outside it looks exactly like a denial that is there to stay. It is not: it is an **overlay** over what
 * the person really has, it belongs to one conflict, and it is lifted when — and only when — the person decided and the
 * control plane publishes a state that holds the entry again.
 *
 * The entry is the whole memory of that fact:
 *
 * - [conflictId] is the stable identity of the conflict that caused the denial, so an overlay of one conflict is never
 *   read as an overlay of another;
 * - [denyChangeId] is the identity of the denial this conflict wrote. The entry is lifted only while that very denial
 *   is still the last word of this device: a later deny of the person, or a later term of the person, is a decision of
 *   its own and is never touched;
 * - [priorAuthority] and [priorExpiresAt] are what the entry was before the conflict took it away. The restore writes
 *   the same authority back and never a wider one, and it takes the stricter of the two terms — a term the control
 *   plane published may shorten what the person has, it may never lengthen it.
 *
 * The overlay holds no secret and no text of the person. It is bounded: when it is full, the oldest entries are dropped,
 * and a dropped entry means only that the denial stays — which is the safe side.
 */
internal data class PermissionConflictOverlayEntry(
    val conflictId: String,
    val scopeKey: String,
    val sessionId: String,
    val capability: String,
    val subject: String,
    val denyChangeId: String,
    val priorAuthority: String,
    val priorExpiresAt: String? = null,
)

/** The durable overlay of the entries the conflicts of this account took away. */
internal object PermissionConflictOverlay {

    /** The largest number of entries the overlay holds; the oldest entries are dropped beyond it. */
    const val MAX_ENTRIES = 256

    /** The body of the overlay, as it is written to the disk. */
    fun encode(entries: List<PermissionConflictOverlayEntry>): String =
        "{\"entries\":[" + entries.joinToString(separator = ",") { entry ->
            val parts = ArrayList<String>(9)
            parts += "\"conflictId\":" + PermissionSyncWire.jsonString(entry.conflictId)
            parts += "\"scopeKey\":" + PermissionSyncWire.jsonString(entry.scopeKey)
            parts += "\"sessionId\":" + PermissionSyncWire.jsonString(entry.sessionId)
            parts += "\"capability\":" + PermissionSyncWire.jsonString(entry.capability)
            parts += "\"subject\":" + PermissionSyncWire.jsonString(entry.subject)
            parts += "\"denyChangeId\":" + PermissionSyncWire.jsonString(entry.denyChangeId)
            parts += "\"priorAuthority\":" + PermissionSyncWire.jsonString(entry.priorAuthority)
            entry.priorExpiresAt?.let { parts += "\"priorExpiresAt\":" + PermissionSyncWire.jsonString(it) }
            "{" + parts.joinToString(separator = ",") + "}"
        } + "]}"

    /**
     * Reads the overlay, or null when a file that is there cannot be read as one.
     *
     * A file that was never written is an empty overlay. A file that is damaged is **not** an empty overlay: an empty
     * overlay would mean that the denials of the conflicts are there to stay, which is not known.
     */
    fun decode(body: String): List<PermissionConflictOverlayEntry>? {
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull() ?: return null
        val array = root["entries"] as? JsonArray ?: return null
        val entries = ArrayList<PermissionConflictOverlayEntry>(array.size)
        for (item in array) {
            val entry = item as? JsonObject ?: return null
            entries += PermissionConflictOverlayEntry(
                conflictId = entry.text("conflictId") ?: return null,
                scopeKey = entry.text("scopeKey") ?: return null,
                sessionId = entry.text("sessionId") ?: return null,
                capability = entry.text("capability") ?: return null,
                subject = entry.text("subject") ?: return null,
                denyChangeId = entry.text("denyChangeId") ?: return null,
                priorAuthority = entry.text("priorAuthority") ?: return null,
                priorExpiresAt = entry.text("priorExpiresAt"),
            )
        }
        return entries
    }

    /** Keeps the newest entries when the overlay is full; the oldest entries are the ones that are dropped. */
    fun bounded(entries: List<PermissionConflictOverlayEntry>): List<PermissionConflictOverlayEntry> =
        if (entries.size <= MAX_ENTRIES) entries else entries.subList(entries.size - MAX_ENTRIES, entries.size)
}

/** The text of a field, or null when the field is not a text. */
private fun JsonObject.text(name: String): String? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (!element.isString) return null
    return element.content
}
