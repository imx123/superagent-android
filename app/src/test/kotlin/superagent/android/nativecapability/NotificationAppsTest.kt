package superagent.android.nativecapability

import org.junit.Assert.*
import org.junit.Test

class NotificationAppsTest {
    private val catalog = (1..45).map { i ->
        val ordinal = i.toString().padStart(2, '0')
        NotificationApp("example.source.app$ordinal", "应用 $ordinal")
    }

    @Test fun searchesEntireCatalogAndCanSelectPastThirty() {
        assertEquals(45, notificationAppRows(catalog, emptySet(), "").size)
        val forty = notificationAppRows(catalog, emptySet(), " 应用 40 ").single()
        assertEquals("example.source.app40", forty.packageName)
        assertEquals(forty, notificationAppRows(catalog, emptySet(), "SOURCE.APP40").single())
        assertEquals(setOf(catalog[0].packageName, forty.packageName),
            updateNotificationSelection(setOf(catalog[0].packageName), forty, checked = true))
    }

    @Test fun filteringKeepsTheStoredListAndMissingAppCanOnlyBeRemoved() {
        val selected = setOf(catalog[0].packageName, "example.missing")
        val rows = notificationAppRows(catalog + catalog[0], selected, "")
        assertEquals(46, rows.size)
        assertEquals(selected, rows.take(2).map { it.packageName }.toSet())
        assertTrue(notificationAppRows(catalog, selected, "unrelated").isEmpty())
        val missing = notificationAppRows(catalog, selected, "MISSING").single()
        assertFalse(missing.eligible)
        assertEquals(selected - missing.packageName, updateNotificationSelection(selected, missing, checked = false))
        assertEquals(emptySet<String>(), updateNotificationSelection(emptySet(), missing, checked = true))
        assertEquals(2, selected.size)
    }
}
