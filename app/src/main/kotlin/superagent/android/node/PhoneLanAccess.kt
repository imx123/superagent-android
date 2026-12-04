package superagent.android.node

import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import java.net.URI
import java.util.Locale

/** Only explicit foreground taps request a grant. Public, overlay and ambiguous DNS routes remain OS-enforced. */
internal object PhoneLanAccess {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"
    const val REQUEST = 1210

    fun knownDirectLan(endpoint: String): Boolean {
        val host = runCatching { URI(endpoint).host }.getOrNull()?.trim('[', ']')?.lowercase(Locale.ROOT) ?: return false
        if (host.endsWith(".local") || host.endsWith(".local.")) return true
        if (':' in host) return host.startsWith("fc") || host.startsWith("fd") || Regex("^fe[89ab]").containsMatchIn(host)
        val parts = host.split('.').map { it.toIntOrNull() ?: return false }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        return parts[0] == 10 || parts[0] == 172 && parts[1] in 16..31 ||
            parts[0] == 192 && parts[1] == 168 || parts[0] == 169 && parts[1] == 254
    }
    fun missing(context: Context, endpoint: String): Boolean =
        Build.VERSION.SDK_INT >= 37 && knownDirectLan(endpoint) &&
            context.checkSelfPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED &&
            !runCatching {
                val cm=context.getSystemService(android.net.ConnectivityManager::class.java)
                cm.getNetworkCapabilities(cm.activeNetwork)?.hasTransport(android.net.NetworkCapabilities.TRANSPORT_VPN)==true
            }.getOrDefault(false)

    fun request(activity: Activity) {
        if (Build.VERSION.SDK_INT >= 37) activity.requestPermissions(arrayOf(PERMISSION), REQUEST)
    }
}
