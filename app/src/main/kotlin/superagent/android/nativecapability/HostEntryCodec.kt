package superagent.android.nativecapability

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * The stored form of the allow list of the host capabilities.
 *
 * The form is a json array of the entries, so a label that carries a separator can never turn
 * into another entry. A stored value that is not readable is an empty allow list: a damaged
 * store never opens a destination.
 */
internal object HostEntryCodec {

    fun encode(entries: List<HostEntry>): String = buildJsonArray {
        entries.forEach { entry ->
            add(
                buildJsonObject {
                    put("id", JsonPrimitive(entry.id))
                    put("label", JsonPrimitive(entry.label))
                    put("kind", JsonPrimitive(entry.kind.name))
                    entry.packageName?.let { put("packageName", JsonPrimitive(it)) }
                    entry.className?.let { put("className", JsonPrimitive(it)) }
                    entry.httpsUrl?.let { put("httpsUrl", JsonPrimitive(it)) }
                },
            )
        }
    }.toString()

    fun decode(stored: String?): List<HostEntry> {
        if (stored.isNullOrBlank()) return emptyList()
        val array = runCatching { Json.parseToJsonElement(stored) as? JsonArray }.getOrNull()
            ?: return emptyList()
        return array.mapNotNull { element -> decodeEntry(element as? JsonObject ?: return@mapNotNull null) }
    }

    private fun decodeEntry(value: JsonObject): HostEntry? {
        val id = value.text("id") ?: return null
        val label = value.text("label") ?: return null
        val kind = runCatching { HostEntryKind.valueOf(value.text("kind") ?: "") }.getOrNull()
            ?: return null
        return HostEntry(
            id = id,
            label = label,
            kind = kind,
            packageName = value.text("packageName"),
            className = value.text("className"),
            httpsUrl = value.text("httpsUrl"),
        )
    }

    private fun JsonObject.text(name: String): String? {
        val element = this[name] as? JsonPrimitive ?: return null
        return if (element.isString) element.content else null
    }
}
