package superagent.android.nativecapability

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri

/** The answer of the launcher to one request of the user. */
internal sealed interface HostLaunchResult {

    /** The platform started the destination. */
    data class Launched(val label: String) : HostLaunchResult

    /** The allow list of this app refused the request. Nothing was started. */
    data class Refused(val reason: String) : HostLaunchResult

    /** The allow list allowed the request and the platform refused or blocked the start. */
    data class Blocked(val reason: String) : HostLaunchResult
}

/**
 * Starts one destination the user selected.
 *
 * The launcher is the only place that builds an intent for another app. It builds the intent
 * from the entry of the allow list, it lets the platform resolve it, and it checks that the
 * component the platform resolved is exactly the component of the entry. A start that the
 * platform blocks, or that fails, is reported as a state of its own: the screen never claims
 * that something opened when it did not.
 */
internal class HostCapabilityLauncher(
    private val activity: Activity,
    private val store: NativeCapabilityStore,
) {

    /** Opens one entry of the allow list. The request is always built here, never by a model. */
    fun launch(entryId: String, inForeground: Boolean): HostLaunchResult {
        val entry = store.hostEntries().firstOrNull { it.id == entryId }
        val intent = intentOf(entry) ?: return HostLaunchResult.Refused(HostEntryRefusal.UNKNOWN_ENTRY)
        val request = HostIntentRequest(
            entryId = entryId,
            enabled = store.hostEntriesEnabled,
            inForeground = inForeground,
            isChooser = false,
            selfPackage = activity.packageName,
            action = intent.action,
            dataUri = intent.data?.toString(),
            componentPackage = intent.component?.packageName,
            componentClass = intent.component?.className,
        )
        return when (val decision = HostIntentPolicy.decide(request, store.hostEntries())) {
            is HostIntentDecision.Refused -> HostLaunchResult.Refused(decision.reason)
            is HostIntentDecision.Allowed -> start(decision.entry, intent)
        }
    }

    private fun start(entry: HostEntry, intent: Intent): HostLaunchResult {
        val resolved = runCatching {
            activity.packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        }.getOrNull() ?: return HostLaunchResult.Blocked(BLOCKED_NOT_RESOLVED)
        val info = resolved.activityInfo ?: return HostLaunchResult.Blocked(BLOCKED_NOT_RESOLVED)
        // The identity of the destination is the identity the platform resolved, and it has to
        // be the identity of the entry the user selected.
        if (info.packageName == activity.packageName) {
            return HostLaunchResult.Refused(HostEntryRefusal.SELF_PACKAGE)
        }
        if (info.packageName in HostIntentPolicy.SYSTEM_PACKAGES) {
            return HostLaunchResult.Refused(HostEntryRefusal.SYSTEM_PACKAGE)
        }
        if (HostIntentPolicy.looksLikeResolver(info.name)) {
            return HostLaunchResult.Refused(HostEntryRefusal.RESOLVER_COMPONENT)
        }
        if (entry.kind == HostEntryKind.APP_COMPONENT &&
            (info.packageName != entry.packageName || info.name != entry.className)
        ) {
            return HostLaunchResult.Refused(HostEntryRefusal.NOT_MATCHING_ENTRY)
        }
        return try {
            activity.startActivity(intent)
            HostLaunchResult.Launched(entry.label)
        } catch (failure: ActivityNotFoundException) {
            HostLaunchResult.Blocked(BLOCKED_NOT_FOUND)
        } catch (failure: SecurityException) {
            HostLaunchResult.Blocked(BLOCKED_SECURITY)
        } catch (failure: Exception) {
            // The platform refuses a start from the background on newer releases. The name of
            // the failure is read instead of the type, so no release specific type is needed.
            if (failure.javaClass.simpleName.contains("BackgroundActivityStart")) {
                HostLaunchResult.Blocked(BLOCKED_BACKGROUND)
            } else {
                HostLaunchResult.Blocked(BLOCKED_FAILED)
            }
        }
    }

    /** The intent of one entry, or null when the entry is not one this app can build. */
    private fun intentOf(entry: HostEntry?): Intent? = when (entry?.kind) {
        HostEntryKind.APP_COMPONENT -> {
            val pkg = entry.packageName
            val cls = entry.className
            if (pkg.isNullOrBlank() || cls.isNullOrBlank()) {
                null
            } else {
                Intent(HostIntentPolicy.ACTION_MAIN).setClassName(pkg, cls)
            }
        }
        HostEntryKind.HTTPS_LINK -> {
            val url = entry.httpsUrl
            if (url.isNullOrBlank()) null else Intent(HostIntentPolicy.ACTION_VIEW, Uri.parse(url))
        }
        null -> null
    }

    private companion object {
        const val BLOCKED_NOT_RESOLVED = "not-resolved"
        const val BLOCKED_NOT_FOUND = "not-found"
        const val BLOCKED_SECURITY = "security"
        const val BLOCKED_BACKGROUND = "background-start-blocked"
        const val BLOCKED_FAILED = "start-failed"
    }
}
