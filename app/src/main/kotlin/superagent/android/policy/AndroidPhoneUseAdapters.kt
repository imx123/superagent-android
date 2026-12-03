package superagent.android.policy

import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityWindowInfo
import java.security.MessageDigest

/**
 * The resolver of the identity of a target on this device.
 *
 * The resolver asks the platform who a package really is: the package itself, the user it
 * runs as, the digest of the certificate it is signed with and the component of the package
 * that would be driven. Nothing is taken from the request, so a request can never name an
 * identity that the platform does not confirm.
 *
 * A package that is not installed, a package that carries no launcher component and a package
 * whose certificate cannot be read have no identity. Such a target is never allowed.
 */
internal class AndroidPhoneUseTargetResolver(context: Context) : PhoneUseTargetResolver {

    private val appContext = context.applicationContext

    @Suppress("DEPRECATION")
    override fun resolve(packageName: String): PhoneUseTargetIdentity? {
        val trimmed = packageName.trim()
        if (trimmed.isEmpty()) return null
        val manager = appContext.packageManager ?: return null
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val info = runCatching {
            manager.getPackageInfo(trimmed, flags)
        }.getOrNull() ?: return null
        val uid = info.applicationInfo?.uid ?: return null
        val signature = signingDigest(info) ?: return null
        val component = mainComponent(manager, trimmed) ?: return null
        return PhoneUseTargetIdentity(
            packageName = trimmed,
            uid = uid,
            signatureSha256 = signature,
            component = component,
        )
    }

    /**
     * The digest of the certificate the package is signed with.
     *
     * The digest of the certificate of the package is the part of the identity that the
     * platform does not let anybody change: a package name can be taken over only after the
     * app was removed, and the certificate of the new app is a different one.
     */
    @Suppress("DEPRECATION")
    private fun signingDigest(info: PackageInfo): String? {
        val certificates = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val signing = info.signingInfo ?: return null
            if (signing.hasMultipleSigners()) signing.apkContentsSigners else signing.signingCertificateHistory
        } else {
            info.signatures
        }
        val certificate = certificates?.firstOrNull() ?: return null
        val digest = runCatching {
            MessageDigest.getInstance("SHA-256").digest(certificate.toByteArray())
        }.getOrNull() ?: return null
        return buildString {
            for (byte in digest) {
                val value = byte.toInt() and 0xff
                append(HEX[value ushr 4]).append(HEX[value and 0x0f])
            }
        }
    }

    /** The component of the package that the user would really open. */
    private fun mainComponent(manager: PackageManager, packageName: String): String? {
        val intent = runCatching { manager.getLaunchIntentForPackage(packageName) }.getOrNull() ?: return null
        val component = intent.component ?: return null
        val name = component.flattenToShortString()
        return name.takeIf { it.isNotEmpty() }
    }

    private companion object {
        const val HEX = "0123456789abcdef"
    }
}

/**
 * The state of the screen of this device.
 *
 * The state is read from the keyguard of the platform, so a locked screen is a locked screen
 * and not a guess. A keyguard that cannot be read is a locked screen, because a screen whose
 * state is not known may show anything.
 */
internal class AndroidPhoneUseScreenState(context: Context) : PhoneUseScreenState {

    private val keyguard = context.applicationContext.getSystemService(KeyguardManager::class.java)

    override fun isLocked(): Boolean {
        val service = keyguard ?: return true
        return service.isKeyguardLocked || service.isDeviceLocked
    }
}

/**
 * The windows of the screen of this device.
 *
 * This build has no accessibility service, so the windows of the screen are not known and the
 * source hands nothing to the gateway. Every request of the phone use is therefore refused,
 * and the refusal is the truth of the build: there is no engine that could drive the screen.
 *
 * The mapping of the windows of the platform into the layers of the gateway is here, so a
 * build that really reads the windows of the screen has one place that does it. The mapping
 * takes the package of a window from its root, so the package is the package that really owns
 * the window.
 */
internal class AndroidAccessibilityWindowSource : PhoneUseWindowSource {

    /** The layers of the screen. There is no service in this build, so there are none. */
    override fun currentLayers(): List<PhoneUseWindowLayer> = emptyList()

    companion object {

        /**
         * Maps the windows of the platform into the ordered layers of the gateway.
         *
         * The windows are handed in the order of the platform, so the first window is the
         * topmost one. A window whose root is not known carries no package, and the gateway
         * refuses a request whose topmost window has none.
         */
        fun layers(windows: List<AccessibilityWindowInfo>): List<PhoneUseWindowLayer> {
            val layers = ArrayList<PhoneUseWindowLayer>(windows.size)
            for (index in windows.indices) {
                layers += layer(windows[index], index)
            }
            return layers
        }

        /** Maps one window of the platform into a layer of the gateway. */
        private fun layer(window: AccessibilityWindowInfo, order: Int): PhoneUseWindowLayer {
            val root = window.root
            val bounds = Rect()
            window.getBoundsInScreen(bounds)
            val type = window.type
            return PhoneUseWindowLayer(
                packageName = root?.packageName?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                className = root?.className?.toString()?.trim()?.takeIf { it.isNotEmpty() },
                bounds = PhoneUseBounds(bounds.left, bounds.top, bounds.right, bounds.bottom),
                type = windowType(type),
                isAccessibilityOverlay = type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY,
                order = order,
            )
        }

        /** The kind of a window of the platform, in the vocabulary of the gateway. */
        private fun windowType(type: Int): PhoneUseWindowType = when (type) {
            AccessibilityWindowInfo.TYPE_APPLICATION -> PhoneUseWindowType.APPLICATION
            AccessibilityWindowInfo.TYPE_INPUT_METHOD -> PhoneUseWindowType.INPUT_METHOD
            AccessibilityWindowInfo.TYPE_SYSTEM -> PhoneUseWindowType.SYSTEM
            AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> PhoneUseWindowType.ACCESSIBILITY_OVERLAY
            else -> PhoneUseWindowType.OTHER
        }
    }
}
