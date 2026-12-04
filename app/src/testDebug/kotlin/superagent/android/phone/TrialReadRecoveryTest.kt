package superagent.android.phone

import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.net.SocketTimeoutException
import java.security.cert.CertificateException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException

class TrialReadRecoveryTest {
    @Test fun transientOutageBacksOffCapsAndRestartsAfterSuccess() {
        val recovery = TrialReadRecovery()
        assertEquals(listOf(1,2,4,8,16,30,30,30).map { it * 1000L },
            (1..8).map { recovery.afterFailure(SocketTimeoutException()) })
        recovery.reset()
        assertEquals(1_000L, recovery.afterFailure(PhoneRefused(503, "")))
        assertEquals(2_000L, recovery.afterFailure(PhoneRefused(429, "")))
        assertEquals(4_000L, recovery.afterFailure(PhoneRefused(408, "")))
    }
    @Test fun refusalsUnknownTasksProtocolAndTrustChangesAreNotOutages() {
        val recovery = TrialReadRecovery()
        for (code in listOf(301,400,401,403,404,409,410,422)) assertNull(recovery.afterFailure(PhoneRefused(code, "")))
        assertNull(recovery.afterFailure(SSLPeerUnverifiedException("test.invalid")))
        assertNull(recovery.afterFailure(SSLHandshakeException("tls").apply { initCause(CertificateException()) }))
        assertNull(recovery.afterFailure(IllegalArgumentException("recipient_changed")))
        assertNull(recovery.afterFailure(PhoneProtocolFailure()))
    }
    @Test fun onlyTheOriginalVisibleDetailCanConsumeAReadAfterDisconnect() {
        val ticket = TrialReadTicket("one", 7)
        assertTrue(ticket.isCurrent("one", 7, true))
        assertFalse(ticket.isCurrent("other", 7, true))
        assertFalse(ticket.isCurrent("one", 7, false))
        assertFalse(ticket.isCurrent("one", 8, true))
    }
}
