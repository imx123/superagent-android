package superagent.android.nativecapability

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The arguments of the one local device tool.
 *
 * The tool reads the calendar the user of this device selected, inside a range the model names.
 * The model never names a calendar: the calendar is the choice of the user, and the only two
 * fields the model owns are the bounds of the range.
 */
internal object LocalDeviceToolArguments {

    const val PROVIDER_NAME = "device"

    const val TOOL_NAME = "calendar_range_read"

    /** The name of the tool, as the runtime names it. */
    const val QUALIFIED_NAME = "mcp__device__calendar_range_read"

    const val DESCRIPTION =
        "Read the calendar the user of this device selected, inside a bounded time range. " +
            "The arguments are a json object with the field \"startMillis\" and the field " +
            "\"endMillis\", both epoch milliseconds. The range may not be wider than 31 days " +
            "and at most 50 events are returned. The calendar itself is chosen by the user and " +
            "can not be named here. The tool only reads: it never writes an event."

    const val SCHEMA =
        """{"type":"object","required":["startMillis","endMillis"],"additionalProperties":false,""" +
            """"properties":{"startMillis":{"type":"integer"},"endMillis":{"type":"integer"}}}"""

    /**
     * Reads the range of the model.
     *
     * The result is null when the arguments are not exactly the two integers of the range, so
     * a model can never smuggle a calendar id, a path or a query into the call.
     */
    fun parse(argumentsJson: String): CalendarRangeRequest? {
        val root = runCatching { Json.parseToJsonElement(argumentsJson) as? JsonObject }.getOrNull()
            ?: return null
        if (root.keys.any { it != "startMillis" && it != "endMillis" }) return null
        val start = root.long("startMillis") ?: return null
        val end = root.long("endMillis") ?: return null
        return CalendarRangeRequest(start, end)
    }

    private fun JsonObject.long(name: String): Long? {
        val element = this[name] as? JsonPrimitive ?: return null
        if (element.isString) return null
        return element.content.toLongOrNull()
    }
}

/** The range one call of the tool asks for. */
internal data class CalendarRangeRequest(val startMillis: Long, val endMillis: Long)
