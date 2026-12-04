package superagent.android.nativecapability

import android.content.Context
import android.content.Intent

/** Keeps Android package visibility and the existing launcher eligibility boundary unchanged. */
internal fun Context.notificationAppCatalog(): List<NotificationApp> {
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    return runCatching { packageManager.queryIntentActivities(intent, 0) }.getOrNull().orEmpty()
        .mapNotNull { result ->
            val info = result.activityInfo ?: return@mapNotNull null
            val pkg = info.packageName ?: return@mapNotNull null
            val cls = info.name ?: return@mapNotNull null
            if (pkg == packageName || pkg in HostIntentPolicy.SYSTEM_PACKAGES || HostIntentPolicy.looksLikeResolver(cls)) {
                return@mapNotNull null
            }
            val label = runCatching { result.loadLabel(packageManager).toString() }.getOrDefault(pkg)
            NotificationApp(pkg, label.ifBlank { pkg })
        }
}
