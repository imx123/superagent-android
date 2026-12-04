package superagent.android.nativecapability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The arguments of the local device tool and the record of its calls. */
class LocalDeviceToolTest {

    @Test
    fun onlyTheTwoBoundsOfTheRangeAreRead() {
        val range = LocalDeviceToolArguments.parse("""{"startMillis":1000,"endMillis":2000}""")
        assertEquals(CalendarRangeRequest(1000L, 2000L), range)
    }

    @Test
    fun aFieldThatIsNotABoundIsRefused() {
        assertNull(LocalDeviceToolArguments.parse("""{"startMillis":1,"endMillis":2,"calendarId":9}"""))
        assertNull(LocalDeviceToolArguments.parse("""{"startMillis":"1","endMillis":2}"""))
        assertNull(LocalDeviceToolArguments.parse("""{"startMillis":1}"""))
        assertNull(LocalDeviceToolArguments.parse("not json"))
        assertNull(LocalDeviceToolArguments.parse("""[1,2]"""))
    }

    @Test
    fun theQualifiedNameIsTheNameTheRuntimeUses() {
        assertEquals(
            "mcp__${LocalDeviceToolArguments.PROVIDER_NAME}__${LocalDeviceToolArguments.TOOL_NAME}",
            LocalDeviceToolArguments.QUALIFIED_NAME,
        )
    }

    @Test
    fun theLedgerIsBoundedAndKeepsOnlyTheNameTheStateAndTheReason() {
        val ledger = LocalDeviceToolLedger(capacity = 2)
        ledger.record(record(1L, LocalDeviceToolStatus.OK, ""))
        ledger.record(record(2L, LocalDeviceToolStatus.REFUSED, LocalDeviceToolReason.PERMISSION_MISSING))
        ledger.record(record(3L, LocalDeviceToolStatus.FAILED, LocalDeviceToolReason.READ_FAILED))

        val snapshot = ledger.snapshot()
        assertEquals(2, snapshot.size)
        assertEquals(2L, snapshot.first().atMillis)
        assertEquals(LocalDeviceToolStatus.FAILED, ledger.newest()?.status)
        assertEquals(LocalDeviceToolReason.READ_FAILED, ledger.newest()?.reason)
        assertTrue(snapshot.none { it.reason.contains("牙医") })
    }

    private fun record(atMillis: Long, status: String, reason: String) = LocalDeviceToolRecord(
        sessionId = "session-1",
        toolName = LocalDeviceToolArguments.TOOL_NAME,
        status = status,
        reason = reason,
        atMillis = atMillis,
    )
}
