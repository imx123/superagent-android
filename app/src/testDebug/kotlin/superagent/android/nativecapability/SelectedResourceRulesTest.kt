package superagent.android.nativecapability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The addresses this app may keep a read grant for. */
class SelectedResourceRulesTest {

    @Test
    fun onlyAContentAddressIsAResource() {
        assertTrue(SelectedResourceRules.isContentUri("content://com.android.providers.media.documents/document/image%3A1"))
        assertFalse(SelectedResourceRules.isContentUri("file:///storage/emulated/0/DCIM/a.jpg"))
        assertFalse(SelectedResourceRules.isContentUri("/storage/emulated/0/DCIM/a.jpg"))
        assertFalse(SelectedResourceRules.isContentUri("https://example.com/a.jpg"))
        assertFalse(SelectedResourceRules.isContentUri("content://"))
        assertFalse(SelectedResourceRules.isContentUri(""))
    }

    @Test
    fun theNumberOfKeptResourcesIsBounded() {
        assertNull(SelectedResourceRules.uriRefusal("content://a/b", 0))
        assertEquals(
            SelectedResourceRules.TOO_MANY,
            SelectedResourceRules.uriRefusal("content://a/b", SelectedResourceRules.MAX_RESOURCES),
        )
        assertEquals(
            SelectedResourceRules.NOT_CONTENT,
            SelectedResourceRules.uriRefusal("file:///a", 0),
        )
    }
}
