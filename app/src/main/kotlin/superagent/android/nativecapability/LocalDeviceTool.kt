package superagent.android.nativecapability

import android.content.Context
import cc.noharry.agent.runtime.functionTools
import java.util.ArrayDeque
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import superagent.android.local.LocalTool
import superagent.android.local.LocalToolGate

/**
 * The one local tool that reads this device.
 *
 * The tool reads the calendar the user selected on the screen of the native tools, inside a
 * range of at most 31 days, and it returns at most 50 events. It only reads: it never writes an
 * event, never sends an invitation and never touches a notification.
 *
 * The model never names a calendar. The calendar is the choice of the user of this device, and
 * the permission of the operating system is checked again at every call, so a permission the
 * user took back makes the next call fail instead of reading stale data.
 */
internal object LocalDeviceTool {

    /** The largest title one row of the result carries. */
    const val MAX_TITLE_LENGTH = 120

    /** Builds the tool and the gate of one local task. */
    fun tool(context: Context, isEnabled: () -> Boolean): LocalTool {
        val gate = LocalDeviceToolGate(
            store = NativeCapabilityStore(context.applicationContext),
            calendarStore = DeviceCalendarStore(context.applicationContext),
            isEnabled = isEnabled,
        )
        val provider = functionTools(LocalDeviceToolArguments.PROVIDER_NAME) {
            tool(
                LocalDeviceToolArguments.TOOL_NAME,
                LocalDeviceToolArguments.DESCRIPTION,
                LocalDeviceToolArguments.SCHEMA,
                readOnly = true,
            ) {
                gate.takeResult()
            }
        }
        return LocalTool(LocalDeviceToolArguments.QUALIFIED_NAME, provider, gate)
    }
}

/**
 * The gate of the local device tool.
 *
 * The gate is bound to exactly one session. It answers every call with a result the tool of the
 * runtime returns, and it records the name of the tool, the state of the call and a short
 * safety reason in the ledger of this process. The ledger never carries a title of a calendar,
 * the arguments of the model or a credential.
 */
internal class LocalDeviceToolGate(
    private val store: NativeCapabilityStore,
    private val calendarStore: DeviceCalendarStore,
    private val isEnabled: () -> Boolean,
    private val ledger: LocalDeviceToolLedger = LocalDeviceToolLedgers.device,
    private val clock: () -> Long = System::currentTimeMillis,
) : LocalToolGate {

    private val results = ArrayDeque<String>()
    private val selectedCalendarId = store.selectedCalendarId

    @Volatile
    private var boundSession: String? = null

    override fun bind(sessionId: String) {
        boundSession = sessionId
    }

    override fun invoke(sessionId: String, argumentsJson: String): String {
        val result = run(sessionId, argumentsJson)
        remember(result)
        return result
    }

    /**
     * The result the tool of the runtime returns.
     *
     * A call that the hook did not prepare still answers with a refusal, so the model is never
     * told that a read happened when it did not.
     */
    fun takeResult(): String = synchronized(results) {
        results.pollFirst() ?: refused(LocalDeviceToolReason.NOT_ENABLED)
    }

    private fun run(sessionId: String, argumentsJson: String): String {
        if (!isEnabled()) return refused(LocalDeviceToolReason.NOT_ENABLED)
        if (boundSession == null || boundSession != sessionId) {
            return refused(LocalDeviceToolReason.SESSION_MISMATCH)
        }
        val calendarId = selectedCalendarId
        if (calendarId != store.selectedCalendarId) return refused(LocalDeviceToolReason.NO_CALENDAR_SELECTED)
        if (calendarId <= 0L) return refused(LocalDeviceToolReason.NO_CALENDAR_SELECTED)
        // The permission of the operating system is checked here, at the moment of the call.
        if (!calendarStore.hasReadPermission()) return refused(LocalDeviceToolReason.PERMISSION_MISSING)
        val range = LocalDeviceToolArguments.parse(argumentsJson)
            ?: return refused(LocalDeviceToolReason.INVALID_ARGUMENTS)
        when (val refusal = CalendarRules.rangeRefusal(range.startMillis, range.endMillis)) {
            null -> Unit
            CalendarRules.RANGE_TOO_WIDE -> return refused(LocalDeviceToolReason.RANGE_TOO_WIDE)
            else -> return refused(refusal)
        }
        val rows = calendarStore.events(calendarId, range.startMillis, range.endMillis, CalendarRules.MAX_ROWS)
            ?: return failed(LocalDeviceToolReason.READ_FAILED)
        if (!isEnabled() || calendarId != store.selectedCalendarId) return refused(LocalDeviceToolReason.NOT_ENABLED)
        return succeeded(calendarId, range, rows)
    }

    private fun succeeded(calendarId: Long, range: CalendarRangeRequest, rows: List<CalendarEventRow>): String {
        val result = buildJsonObject {
            put("status", JsonPrimitive(LocalDeviceToolStatus.OK))
            put("calendarId", JsonPrimitive(calendarId))
            put("startMillis", JsonPrimitive(range.startMillis))
            put("endMillis", JsonPrimitive(range.endMillis))
            put("count", JsonPrimitive(rows.size))
            put("events", buildJsonArray {
                rows.forEach { row ->
                    add(
                        buildJsonObject {
                            row.eventId?.let { put("eventId", JsonPrimitive(it)) }
                            put("startMillis", JsonPrimitive(row.startMillis))
                            put("endMillis", JsonPrimitive(row.endMillis))
                            put("title", JsonPrimitive(row.title.take(LocalDeviceTool.MAX_TITLE_LENGTH)))
                        },
                    )
                }
            })
        }.toString()
        ledger.record(
            LocalDeviceToolRecord(
                sessionId = boundSession.orEmpty(),
                toolName = LocalDeviceToolArguments.TOOL_NAME,
                status = LocalDeviceToolStatus.OK,
                reason = "",
                atMillis = clock(),
            ),
        )
        return result
    }

    private fun refused(reason: String): String = answer(LocalDeviceToolStatus.REFUSED, reason)

    private fun failed(reason: String): String = answer(LocalDeviceToolStatus.FAILED, reason)

    private fun answer(status: String, reason: String): String {
        ledger.record(
            LocalDeviceToolRecord(
                sessionId = boundSession.orEmpty(),
                toolName = LocalDeviceToolArguments.TOOL_NAME,
                status = status,
                reason = reason,
                atMillis = clock(),
            ),
        )
        return buildJsonObject {
            put("status", JsonPrimitive(status))
            put("reason", JsonPrimitive(reason))
        }.toString()
    }

    private fun remember(result: String) {
        synchronized(results) {
            while (results.size >= MAX_PENDING_RESULTS) results.pollFirst()
            results.addLast(result)
        }
    }

    private companion object {
        const val MAX_PENDING_RESULTS = 8
    }
}
