package superagent.android.nativecapability

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The allow list of the host capabilities.
 *
 * Every refusal is checked on the pure rules, so no device is needed to know that a chooser, a
 * system settings package, this app itself, a foreign component, a foreign action or a foreign
 * address never reaches the platform.
 */
class HostIntentPolicyTest {

    private val selfPackage = "superagent.android"

    private val appEntry = HostEntry(
        id = "app:com.example.notes/com.example.notes.MainActivity",
        label = "Notes",
        kind = HostEntryKind.APP_COMPONENT,
        packageName = "com.example.notes",
        className = "com.example.notes.MainActivity",
    )

    private val linkEntry = HostEntry(
        id = "https-doc",
        label = "Doc",
        kind = HostEntryKind.HTTPS_LINK,
        httpsUrl = "https://developer.android.com/identity/providers/calendar-provider",
    )

    private fun appRequest(
        entryId: String = appEntry.id,
        enabled: Boolean = true,
        inForeground: Boolean = true,
        isChooser: Boolean = false,
        action: String? = HostIntentPolicy.ACTION_MAIN,
        dataUri: String? = null,
        componentPackage: String? = appEntry.packageName,
        componentClass: String? = appEntry.className,
    ) = HostIntentRequest(
        entryId = entryId,
        enabled = enabled,
        inForeground = inForeground,
        isChooser = isChooser,
        selfPackage = selfPackage,
        action = action,
        dataUri = dataUri,
        componentPackage = componentPackage,
        componentClass = componentClass,
    )

    private fun linkRequest(
        entryId: String = linkEntry.id,
        action: String? = HostIntentPolicy.ACTION_VIEW,
        dataUri: String? = linkEntry.httpsUrl,
        componentPackage: String? = null,
    ) = appRequest(
        entryId = entryId,
        action = action,
        dataUri = dataUri,
        componentPackage = componentPackage,
        componentClass = null,
    )

    private fun reasonOf(decision: HostIntentDecision): String =
        (decision as HostIntentDecision.Refused).reason

    @Test
    fun theEntryTheUserSelectedIsAllowed() {
        val decision = HostIntentPolicy.decide(appRequest(), listOf(appEntry))
        assertEquals(appEntry, (decision as HostIntentDecision.Allowed).entry)
    }

    @Test
    fun nothingOpensUntilTheUserTurnsTheEntriesOn() {
        assertEquals(HostEntryRefusal.NOT_ENABLED, reasonOf(HostIntentPolicy.decide(appRequest(enabled = false), listOf(appEntry))))
    }

    @Test
    fun nothingOpensWhileTheAppIsNotInTheForeground() {
        assertEquals(
            HostEntryRefusal.NOT_IN_FOREGROUND,
            reasonOf(HostIntentPolicy.decide(appRequest(inForeground = false), listOf(appEntry))),
        )
    }

    @Test
    fun aChooserIsNeverAHostCapability() {
        assertEquals(HostEntryRefusal.CHOOSER, reasonOf(HostIntentPolicy.decide(appRequest(isChooser = true), listOf(appEntry))))
    }

    @Test
    fun anEntryThatIsNotOnTheAllowListIsRefused() {
        assertEquals(HostEntryRefusal.UNKNOWN_ENTRY, reasonOf(HostIntentPolicy.decide(appRequest(entryId = "app:other"), listOf(appEntry))))
    }

    @Test
    fun aComponentThatIsNotTheComponentOfTheEntryIsRefused() {
        val request = appRequest(componentClass = "com.example.notes.SecretActivity")
        assertEquals(HostEntryRefusal.NOT_MATCHING_ENTRY, reasonOf(HostIntentPolicy.decide(request, listOf(appEntry))))
    }

    @Test
    fun thisAppItselfIsNeverADestination() {
        val entry = appEntry.copy(packageName = selfPackage)
        val request = appRequest(componentPackage = selfPackage)
        assertEquals(HostEntryRefusal.SELF_PACKAGE, reasonOf(HostIntentPolicy.decide(request, listOf(entry))))
    }

    @Test
    fun theSystemSettingsAreNeverADestination() {
        val entry = appEntry.copy(packageName = "com.android.settings")
        val request = appRequest(componentPackage = "com.android.settings")
        assertEquals(HostEntryRefusal.SYSTEM_PACKAGE, reasonOf(HostIntentPolicy.decide(request, listOf(entry))))
    }

    @Test
    fun aResolverComponentIsNeverADestination() {
        val entry = appEntry.copy(className = "com.example.notes.IntentResolverActivity")
        val request = appRequest(componentClass = entry.className)
        assertEquals(HostEntryRefusal.RESOLVER_COMPONENT, reasonOf(HostIntentPolicy.decide(request, listOf(entry))))
    }

    @Test
    fun anAppEntryCarriesNoAddressAndOnlyTheMainAction() {
        assertEquals(
            HostEntryRefusal.SCHEME,
            reasonOf(HostIntentPolicy.decide(appRequest(dataUri = "https://developer.android.com/"), listOf(appEntry))),
        )
        assertEquals(
            HostEntryRefusal.ACTION,
            reasonOf(HostIntentPolicy.decide(appRequest(action = "android.intent.action.SEND"), listOf(appEntry))),
        )
    }

    @Test
    fun theExactHttpsAddressOfTheEntryIsAllowed() {
        val decision = HostIntentPolicy.decide(linkRequest(), listOf(linkEntry))
        assertEquals(linkEntry, (decision as HostIntentDecision.Allowed).entry)
    }

    @Test
    fun anAddressThatIsNotTheAddressOfTheEntryIsRefused() {
        val request = linkRequest(dataUri = "https://developer.android.com/reference/android/app/Activity")
        assertEquals(HostEntryRefusal.HOST, reasonOf(HostIntentPolicy.decide(request, listOf(linkEntry))))
    }

    @Test
    fun onlyHttpsAddressesOfAllowedHostsPass() {
        assertTrue(HostIntentPolicy.isAllowedHttps("https://developer.android.com/x"))
        assertFalse(HostIntentPolicy.isAllowedHttps("http://developer.android.com/x"))
        assertFalse(HostIntentPolicy.isAllowedHttps("intent://scan/#Intent;scheme=zxing;end"))
        assertFalse(HostIntentPolicy.isAllowedHttps("file:///data/local/tmp/x"))
        assertFalse(HostIntentPolicy.isAllowedHttps("content://media/external/images/media/1"))
        assertFalse(HostIntentPolicy.isAllowedHttps("https://developer.android.com.evil.example/x"))
        assertFalse(HostIntentPolicy.isAllowedHttps("https://user@developer.android.com/x"))
        assertFalse(HostIntentPolicy.isAllowedHttps("https://developer.android.com:8443/x"))
    }

    @Test
    fun aLinkEntryMayNotCarryAComponent() {
        val request = linkRequest(componentPackage = "com.example.browser")
        assertEquals(HostEntryRefusal.NOT_MATCHING_ENTRY, reasonOf(HostIntentPolicy.decide(request, listOf(linkEntry))))
    }

    @Test
    fun theAllowListIsBoundedAndRefusesTheEntriesThatCouldNeverOpen() {
        assertEquals(
            HostEntryRefusal.CATALOG_FULL,
            HostIntentPolicy.entryRefusal(appEntry, selfPackage, HostIntentPolicy.MAX_ENTRIES),
        )
        assertEquals(HostEntryRefusal.SELF_PACKAGE, HostIntentPolicy.entryRefusal(appEntry.copy(packageName = selfPackage), selfPackage, 0))
        assertEquals(
            HostEntryRefusal.SYSTEM_PACKAGE,
            HostIntentPolicy.entryRefusal(appEntry.copy(packageName = "com.android.documentsui"), selfPackage, 0),
        )
        assertEquals(
            HostEntryRefusal.HOST,
            HostIntentPolicy.entryRefusal(linkEntry.copy(httpsUrl = "https://example.com/"), selfPackage, 0),
        )
        assertEquals(null, HostIntentPolicy.entryRefusal(appEntry, selfPackage, 0))
    }
}
