package superagent.android.nativecapability

/**
 * The allow list of the host capabilities of this device.
 *
 * An entry of the allow list is one exact app component or one exact https address that the
 * user of this device picked by hand. Nothing here is implicit: an intent that does not carry
 * the exact component of the entry, or the exact address of the entry, is refused before it
 * reaches the platform.
 *
 * This file is pure Kotlin. It knows no Android type, so the rules can be checked on the JVM.
 */
internal enum class HostEntryKind { APP_COMPONENT, HTTPS_LINK }

/** One exact destination the user selected. */
internal data class HostEntry(
    val id: String,
    val label: String,
    val kind: HostEntryKind,
    val packageName: String? = null,
    val className: String? = null,
    val httpsUrl: String? = null,
)

/** The reasons why a host capability request is refused. No reason names a secret. */
internal object HostEntryRefusal {
    /** The user has not turned the host capability entries on. */
    const val NOT_ENABLED = "not-enabled"

    /** The app is not in the foreground, so the platform would block the start anyway. */
    const val NOT_IN_FOREGROUND = "not-in-foreground"

    /** A chooser would let the user pick a destination that is not on the allow list. */
    const val CHOOSER = "chooser"

    /** The entry is not on the allow list of this device. */
    const val UNKNOWN_ENTRY = "unknown-entry"

    /** The destination is this app itself. */
    const val SELF_PACKAGE = "self-package"

    /** The destination is a system settings, permission or picker package. */
    const val SYSTEM_PACKAGE = "system-package"

    /** The destination is a resolver or a chooser component. */
    const val RESOLVER_COMPONENT = "resolver-component"

    /** The action is not the one action the entry kind allows. */
    const val ACTION = "action"

    /** The address is not an https address, or it carries a user info or a port. */
    const val SCHEME = "scheme"

    /** The host of the address is not on the allow list of https hosts. */
    const val HOST = "host"

    /** The request does not match the entry the user selected. */
    const val NOT_MATCHING_ENTRY = "not-matching-entry"

    /** The allow list already holds the largest number of entries. */
    const val CATALOG_FULL = "catalog-full"

    /** The entry itself is not a well formed entry. */
    const val MALFORMED_ENTRY = "malformed-entry"
}

/** What the code of this app asks to open. It is always built by the app, never by a model. */
internal data class HostIntentRequest(
    val entryId: String,
    val enabled: Boolean,
    val inForeground: Boolean,
    val isChooser: Boolean,
    val selfPackage: String,
    val action: String?,
    val dataUri: String?,
    val componentPackage: String?,
    val componentClass: String?,
)

/** The answer of the allow list to one request. */
internal sealed interface HostIntentDecision {

    /** The request names exactly the entry the user selected, so the platform may resolve it. */
    data class Allowed(val entry: HostEntry) : HostIntentDecision

    /** The request is refused. The reason is one of [HostEntryRefusal]. */
    data class Refused(val reason: String) : HostIntentDecision
}

internal object HostIntentPolicy {

    const val ACTION_MAIN = "android.intent.action.MAIN"
    const val ACTION_VIEW = "android.intent.action.VIEW"

    /** The largest number of entries the allow list of this device holds. */
    const val MAX_ENTRIES = 8

    /**
     * The packages that are never a destination of a host capability.
     *
     * They are the settings of the system, the permission controllers, the package installer
     * and the pickers of the platform. Opening one of them from an entry would be a way around
     * the grant of the user, so they can never be an entry.
     */
    val SYSTEM_PACKAGES = setOf(
        "android",
        "com.android.settings",
        "com.android.systemui",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.packageinstaller",
        "com.android.intentresolver",
        "com.android.documentsui",
        "com.android.externalstorage",
        "com.android.mtp",
        "com.android.providers.downloads.ui",
    )

    /** The only https hosts an entry may name. */
    val HTTPS_HOSTS = setOf("developer.android.com")

    /** The https entries the user may add. Every one of them is an exact address. */
    val DEFAULT_HTTPS_LINKS: List<HostEntry> = listOf(
        HostEntry(
            id = "https-calendar-provider-doc",
            label = "Android 日历 Provider 官方文档",
            kind = HostEntryKind.HTTPS_LINK,
            httpsUrl = "https://developer.android.com/identity/providers/calendar-provider",
        ),
        HostEntry(
            id = "https-notification-listener-doc",
            label = "NotificationListenerService 官方文档",
            kind = HostEntryKind.HTTPS_LINK,
            httpsUrl = "https://developer.android.com/reference/android/service/notification/NotificationListenerService.html",
        ),
    )

    /**
     * Decides one request against the allow list of this device.
     *
     * The order of the checks is the order of the refusals the user sees: the switch of the
     * user first, then the foreground, then the entry, then the exact shape of the intent.
     */
    fun decide(request: HostIntentRequest, catalog: List<HostEntry>): HostIntentDecision {
        if (!request.enabled) return HostIntentDecision.Refused(HostEntryRefusal.NOT_ENABLED)
        if (!request.inForeground) return HostIntentDecision.Refused(HostEntryRefusal.NOT_IN_FOREGROUND)
        if (request.isChooser) return HostIntentDecision.Refused(HostEntryRefusal.CHOOSER)
        val entry = catalog.firstOrNull { it.id == request.entryId }
            ?: return HostIntentDecision.Refused(HostEntryRefusal.UNKNOWN_ENTRY)
        return when (entry.kind) {
            HostEntryKind.APP_COMPONENT -> decideComponent(request, entry)
            HostEntryKind.HTTPS_LINK -> decideHttps(request, entry)
        }
    }

    /** True when the entry itself may be added to the allow list. */
    fun entryRefusal(entry: HostEntry, selfPackage: String, catalogSize: Int): String? {
        if (catalogSize >= MAX_ENTRIES) return HostEntryRefusal.CATALOG_FULL
        if (entry.id.isBlank() || entry.label.isBlank()) return HostEntryRefusal.MALFORMED_ENTRY
        return when (entry.kind) {
            HostEntryKind.APP_COMPONENT -> {
                val pkg = entry.packageName
                val cls = entry.className
                when {
                    pkg.isNullOrBlank() || cls.isNullOrBlank() -> HostEntryRefusal.MALFORMED_ENTRY
                    pkg == selfPackage -> HostEntryRefusal.SELF_PACKAGE
                    pkg in SYSTEM_PACKAGES -> HostEntryRefusal.SYSTEM_PACKAGE
                    looksLikeResolver(cls) -> HostEntryRefusal.RESOLVER_COMPONENT
                    else -> null
                }
            }
            HostEntryKind.HTTPS_LINK -> {
                val url = entry.httpsUrl
                when {
                    url.isNullOrBlank() -> HostEntryRefusal.MALFORMED_ENTRY
                    !isAllowedHttps(url) -> HostEntryRefusal.HOST
                    else -> null
                }
            }
        }
    }

    /**
     * True when the address is an https address of an allowed host.
     *
     * The scheme has to be https, the host has to be on the allow list, and the address may not
     * carry a user info or a port, because both can make one address mean another one.
     */
    fun isAllowedHttps(url: String): Boolean {
        val schemeEnd = url.indexOf("://")
        if (schemeEnd <= 0) return false
        if (!url.substring(0, schemeEnd).equals("https", ignoreCase = true)) return false
        val rest = url.substring(schemeEnd + 3)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val authority = if (authorityEnd < 0) rest else rest.substring(0, authorityEnd)
        if (authority.isEmpty()) return false
        if (authority.contains('@') || authority.contains(':')) return false
        return authority.lowercase() in HTTPS_HOSTS
    }

    /** True when the name of a component is a resolver or a chooser of the platform. */
    fun looksLikeResolver(className: String): Boolean {
        val simple = className.substringAfterLast('.')
        return simple.contains("Resolver", ignoreCase = true) ||
            simple.contains("Chooser", ignoreCase = true) ||
            simple.contains("IntentResolver", ignoreCase = true)
    }

    private fun decideComponent(request: HostIntentRequest, entry: HostEntry): HostIntentDecision {
        val pkg = request.componentPackage
        val cls = request.componentClass
        if (pkg.isNullOrBlank() || cls.isNullOrBlank()) {
            return HostIntentDecision.Refused(HostEntryRefusal.NOT_MATCHING_ENTRY)
        }
        if (pkg == request.selfPackage) return HostIntentDecision.Refused(HostEntryRefusal.SELF_PACKAGE)
        if (pkg in SYSTEM_PACKAGES) return HostIntentDecision.Refused(HostEntryRefusal.SYSTEM_PACKAGE)
        if (looksLikeResolver(cls)) return HostIntentDecision.Refused(HostEntryRefusal.RESOLVER_COMPONENT)
        if (pkg != entry.packageName || cls != entry.className) {
            return HostIntentDecision.Refused(HostEntryRefusal.NOT_MATCHING_ENTRY)
        }
        // An app entry is opened with the main action only, and it carries no address at all.
        if (request.action != null && request.action != ACTION_MAIN) {
            return HostIntentDecision.Refused(HostEntryRefusal.ACTION)
        }
        if (request.dataUri != null) return HostIntentDecision.Refused(HostEntryRefusal.SCHEME)
        return HostIntentDecision.Allowed(entry)
    }

    private fun decideHttps(request: HostIntentRequest, entry: HostEntry): HostIntentDecision {
        if (request.action != ACTION_VIEW) return HostIntentDecision.Refused(HostEntryRefusal.ACTION)
        if (request.componentPackage != null || request.componentClass != null) {
            return HostIntentDecision.Refused(HostEntryRefusal.NOT_MATCHING_ENTRY)
        }
        val url = request.dataUri ?: return HostIntentDecision.Refused(HostEntryRefusal.SCHEME)
        if (!isAllowedHttps(url)) return HostIntentDecision.Refused(HostEntryRefusal.SCHEME)
        if (url != entry.httpsUrl) return HostIntentDecision.Refused(HostEntryRefusal.HOST)
        return HostIntentDecision.Allowed(entry)
    }
}
