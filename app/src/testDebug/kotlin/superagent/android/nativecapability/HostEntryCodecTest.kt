package superagent.android.nativecapability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The stored form of the allow list. A damaged store never opens a destination. */
class HostEntryCodecTest {

    private val entries = listOf(
        HostEntry(
            id = "app:com.example.notes/com.example.notes.MainActivity",
            label = "Notes | with a separator",
            kind = HostEntryKind.APP_COMPONENT,
            packageName = "com.example.notes",
            className = "com.example.notes.MainActivity",
        ),
        HostEntry(
            id = "https-doc",
            label = "Doc",
            kind = HostEntryKind.HTTPS_LINK,
            httpsUrl = "https://developer.android.com/reference/android/service/notification/NotificationListenerService.html",
        ),
    )

    @Test
    fun everyEntrySurvivesTheStoredForm() {
        assertEquals(entries, HostEntryCodec.decode(HostEntryCodec.encode(entries)))
    }

    @Test
    fun aDamagedStoreIsAnEmptyAllowList() {
        assertTrue(HostEntryCodec.decode(null).isEmpty())
        assertTrue(HostEntryCodec.decode("").isEmpty())
        assertTrue(HostEntryCodec.decode("not json").isEmpty())
        assertTrue(HostEntryCodec.decode("""{"id":"x"}""").isEmpty())
        assertTrue(HostEntryCodec.decode("""[{"id":"x","label":"y","kind":"OTHER"}]""").isEmpty())
    }
}
