package superagent.android.nativecapability

import org.junit.Assert.*
import org.junit.Test

class ExternalNoticeTest {
    private fun event(key: String = "synthetic-alert.raw", time: Long = 123) =
        ExternalNotice.create("example.publisher","example.phone",key,time,false)!!
    @Test fun metadataOnlyAndStable() {
        val e = event()
        assertEquals(e,event()); assertNotEquals(e.eventId,event(time=124).eventId)
        assertNotEquals(e.eventId,event(key="another").eventId)
        assertTrue(e.eventId.matches(Regex("[0-9a-f]{64}")))
        assertFalse(e.toString().contains("synthetic-alert.raw"))
        assertEquals("2:é1:A",ExternalNotice.frame("é","A"))
        assertEquals("83252c033c618d834f174049f215257d11fb844fc8b20e280db5b7596ffefb92",e.eventId)
        assertEquals("43:superagent.android.external-notification.v11:n1:i1:k64:" + e.eventId +
            "17:example.publisher3:123", e.signingInput("n","i","k"))
    }
    @Test fun payloadHasNoRawNoticeFieldsOrCredential() {
        val body = event().wireBody("install-test","key-test","test-signature")
        assertEquals(setOf("installationId","keyId","eventId","packageName","postedAt","signature"),body.keys)
        assertEquals("\"123\"",body["postedAt"].toString())
        assertFalse(body.toString().contains("synthetic-alert.raw"))
    }
    @Test fun dropsOldOrFutureInsteadOfSendingBacklog() {
        val now = 1_800_000_000_000L
        assertTrue(event(time=now-120_000).isFresh(now))
        assertFalse(event(time=now-120_001).isFresh(now))
        assertTrue(event(time=now+30_000).isFresh(now))
        assertFalse(event(time=now+30_001).isFresh(now))
        assertFalse(event(time=123).isFresh(now))
    }
    @Test fun ignoreSummarySelfAndMalformed() {
        assertNull(ExternalNotice.create("example.app","my.app","k",1,true))
        assertNull(ExternalNotice.create("my.app","my.app","k",1,false))
        assertNull(ExternalNotice.create("example.app","my.app","",1,false))
        assertNull(ExternalNotice.create("example.app","my.app","k",-1,false))
    }
    @Test fun permissionLossDuringRetrySendsNoMore() {
        var enabled = true; var count = 0
        deliverNotice({ enabled }, { count++; 503 }, { enabled = false })
        assertEquals(1,count)
    }
    @Test fun retryIsBoundedAndRejectedCredentialIsTerminal() {
        for (code in listOf(200, 401, 403, 404, 413, 429, 503, 0)) {
            var count=0
            deliverNotice({true}, {count++; code}, {})
            assertEquals(if (code in listOf(429,503,0)) 3 else 1,count)
        }
        var count=0
        deliverNotice({false}, {count++; 200}, {})
        assertEquals(0,count)
    }
    @Test fun limitsBurstsWithMonotonicWindow() {
        val gate = NoticeRateGate(2)
        assertTrue(gate.take(0)); assertTrue(gate.take(40)); assertFalse(gate.take(59_999))
        assertTrue(gate.take(60_000)); assertFalse(gate.take(60_001))
    }
}
