package superagent.android.nativecapability

import org.junit.Assert.*
import org.junit.Test

class NoticeAdmissionTest {
    @Test fun platformBeforeApi31NeverSendsNotificationText() {
        for (api in 24..30) {
            assertEquals(NoticeMode.Metadata, noticeModeForSdk(api, NoticeMode.Title))
            assertEquals(NoticeMode.Metadata, noticeModeForSdk(api, NoticeMode.Full))
            assertEquals(NoticeMode.Off, noticeModeForSdk(api, NoticeMode.Off))
        }
        assertEquals(NoticeMode.Title, noticeModeForSdk(31, NoticeMode.Title))
        assertEquals(NoticeMode.Full, noticeModeForSdk(37, NoticeMode.Full))
    }

    @Test fun invalidateDropsEarlierQueuedWorkAndOldBackgroundReadsCannotReopen() {
        val admission = NoticeAdmission()
        val packageName = "example.publisher"
        val before = admission.invalidate()
        assertNull(admission.forPackage(packageName))
        admission.publish(before, setOf(packageName))
        assertEquals(before, admission.forPackage(packageName))
        val replacement = admission.invalidate()
        admission.publish(before, setOf(packageName))
        assertNull(admission.forPackage(packageName))
        admission.publish(replacement, setOf(packageName))
        assertEquals(replacement, admission.forPackage(packageName))
        assertNotEquals(before, admission.forPackage(packageName))
        assertNull(admission.forPackage("example.ungranted"))
    }

    @Test fun listenerOnlyCarriesSmallFactsAndDoesNotRevealRawKeyInDiagnostics() {
        val facts = PostedNoticeFacts.capture("example.app","device-specific-key",44)!!
        assertFalse(facts.toString().contains(facts.key))
        assertNull(PostedNoticeFacts.capture("example.app","x".repeat(4097),44))
        assertNull(PostedNoticeFacts.capture("example.app","same",0))
        assertNull(PostedNoticeFacts.capture("","same",44))
    }
}
