package superagent.android.policy

/**
 * The action a request of the phone use wants to do.
 *
 * The action names what is asked for. It never names how it is done: the gateway of this
 * package authorizes and inspects, and it never drives the screen of the device.
 */
internal sealed interface PhoneUseAction {

    /** A tap on a coordinate of the screen. */
    data class Coordinate(val x: Int, val y: Int) : PhoneUseAction

    /** A screenshot of the screen. */
    data object Screenshot : PhoneUseAction

    /**
     * A bounded structural read of the window of the target.
     *
     * The read is the metadata of the nodes of the window of the target: the class of a node,
     * the resource it carries, whether it can be clicked or scrolled and where it lies. It
     * never carries the text of a node and never carries the content of another window.
     */
    data object Observe : PhoneUseAction

    /** A scroll of the content of the window of the target. */
    data class ScrollWindow(val forward: Boolean) : PhoneUseAction

    /**
     * A click on one exact resource of the window of the target.
     *
     * The resource is named by the identity of the target itself, so a resource of another app
     * can never be named. The resource still has to be one the user of this device allowed on
     * the trusted screen: the gateway knows nothing of that allow, and the engine of the phone
     * use checks it before anything is driven.
     */
    data class ClickResource(val resourceId: String) : PhoneUseAction
}

/**
 * The reasons a request of the phone use can be refused.
 *
 * The reasons are codes. A refusal never names a package of another app in a message that
 * could leave the device, so a refusal can be logged and shown to the user as it is.
 */
internal enum class PhoneUseRefusal(val wire: String) {
    /** The session that asked is not a session of the control plane. */
    SESSION_UNKNOWN("session-unknown"),

    /** The screen of the device is locked, so the state of the screen is not known. */
    SCREEN_LOCKED("screen-locked"),

    /** The package of the target could not be resolved to a real identity. */
    TARGET_UNRESOLVED("target-unresolved"),

    /** The target is this app itself. */
    OWN_APP("own-app"),

    /** The target is a permission or a security surface of the system. */
    PROTECTED_SURFACE("protected-surface"),

    /** The session has no explicit allow for the target. */
    NOT_ALLOWED("not-allowed"),

    /** Nothing is known about the windows of the screen. */
    NO_WINDOW_LAYER("no-window-layer"),

    /** The topmost window of the screen is not known. */
    TOPMOST_UNKNOWN("topmost-unknown"),

    /** The target is not on the screen. */
    TARGET_NOT_FOREGROUND("target-not-foreground"),

    /** Another window lies over the target. */
    OVERLAY_PRESENT("overlay-present"),

    /** The coordinate is not inside the window of the target. */
    COORDINATE_OUTSIDE_WINDOW("coordinate-outside-window"),

    /** The window of the target is not an ordinary window of an app. */
    WINDOW_NOT_APPLICATION("window-not-application"),

    /** The window of the target carries no identity of the platform, or it covers nothing. */
    WINDOW_UNKNOWN("window-unknown"),

    /** The named resource does not belong to the resolved identity of the target. */
    RESOURCE_NOT_IN_TARGET("resource-not-in-target"),

    /** The observation the request names is not known any more. */
    OBSERVATION_UNKNOWN("observation-unknown"),

    /** The observation the request names was taken too long ago. */
    OBSERVATION_EXPIRED("observation-expired"),

    /** The observation the request names belongs to another session. */
    OBSERVATION_OTHER_SESSION("observation-other-session"),

    /** The action is not one the phone use of this build drives. */
    UNSUPPORTED_ACTION("unsupported-action"),

    /** The identity of the target is not the identity the observation was taken against. */
    TARGET_CHANGED("target-changed"),

    /** The window of the target is not the window the observation was taken against. */
    WINDOW_CHANGED("window-changed"),

    /** The user of this device did not allow this exact resource on the trusted screen. */
    NOT_APPROVED_BY_USER("not-approved-by-user"),
}

/**
 * The real identity of a target of the phone use.
 *
 * The identity is the one the platform resolved, never the one a request claims. It names the
 * package, the user the package runs as, the digest of the certificate the package is signed
 * with and the component of the package that would be driven. The token of the identity is the
 * key of the allowlist of a session, so an allowlist entry names the app that was resolved and
 * not a name that a request made up.
 */
internal data class PhoneUseTargetIdentity(
    /** The package of the target. */
    val packageName: String,
    /** The user the package runs as. */
    val uid: Int,
    /** The digest of the signing certificate of the package. */
    val signatureSha256: String,
    /** The component of the package that would be driven. */
    val component: String,
) {
    /** The token the allowlist of a session is keyed by. */
    val token: String get() = packageName + "|" + uid + "|" + signatureSha256 + "|" + component
}

/**
 * The resolver of the identity of a target.
 *
 * The resolver asks the platform who the target really is. A target that the platform cannot
 * resolve has no identity, and a target without an identity is never allowed.
 */
internal interface PhoneUseTargetResolver {

    /** The identity of the package, or null when the platform cannot resolve it. */
    fun resolve(packageName: String): PhoneUseTargetIdentity?
}

/**
 * The kind of a window of the screen.
 *
 * The kinds are the ones the platform reports for a window. Only the input method is allowed
 * to lie over the target of a request, because the keyboard of the user is a normal part of
 * the screen and the target of the request is still the app below it.
 */
internal enum class PhoneUseWindowType {
    /** An ordinary window of an app. */
    APPLICATION,

    /** The keyboard of the user. */
    INPUT_METHOD,

    /** A window of the system. */
    SYSTEM,

    /** A window of an accessibility overlay. */
    ACCESSIBILITY_OVERLAY,

    /** A window of a kind this device does not know. */
    OTHER,
}

/**
 * The bounds of a window of the screen, in the coordinates of the screen.
 */
internal data class PhoneUseBounds(
    /** The left edge of the window. */
    val left: Int,
    /** The top edge of the window. */
    val top: Int,
    /** The right edge of the window. */
    val right: Int,
    /** The bottom edge of the window. */
    val bottom: Int,
) {
    /** True when the window covers nothing. */
    val isEmpty: Boolean get() = right <= left || bottom <= top

    /** True when the point lies inside the window. */
    fun contains(x: Int, y: Int): Boolean = x >= left && x < right && y >= top && y < bottom
}

/**
 * One window of the screen.
 *
 * The package of the window is the package of its root, so it is the package that really owns
 * the window. A window whose root is not known carries no package at all, and a request whose
 * topmost window has no package is refused.
 */
internal data class PhoneUseWindowLayer(
    /** The package of the root of the window, or null when the root is not known. */
    val packageName: String?,
    /** The class of the root of the window, or null when the root is not known. */
    val className: String?,
    /** The bounds of the window on the screen. */
    val bounds: PhoneUseBounds,
    /** The kind of the window. */
    val type: PhoneUseWindowType,
    /** True when the window is an overlay of an accessibility service. */
    val isAccessibilityOverlay: Boolean,
    /** The place of the window in the order of the layers, where zero is the topmost. */
    val order: Int,
    /**
     * The id the platform gave to the window, or [UNKNOWN_WINDOW_ID] when it is not known.
     *
     * The id is the handle of the window itself. An observation names the window it was taken
     * from, so an action can be refused when the window that lies under the target now is not
     * the window that was observed.
     */
    val windowId: Int = UNKNOWN_WINDOW_ID,
) {
    companion object {
        /** The id of a window the platform did not name. */
        const val UNKNOWN_WINDOW_ID = -1
    }
}

/**
 * The windows of the screen.
 *
 * The source hands the layers of the screen in the order they lie in. An empty list means that
 * nothing is known about the screen, and every request is refused in that case.
 */
internal interface PhoneUseWindowSource {

    /** The layers of the screen, topmost first. */
    fun currentLayers(): List<PhoneUseWindowLayer>
}

/**
 * The state of the screen of the device.
 */
internal interface PhoneUseScreenState {

    /** True while the screen of the device is locked. */
    fun isLocked(): Boolean
}

/**
 * The boundary of the phone use of this device.
 *
 * The policy of this package stays a decision. The gateway authorizes and inspects, and it
 * drives nothing: it has no gesture, it has no global action, it has no screen capture and it
 * has no shell. The narrow engine that reads a window and drives one action lives in the package
 * of the phone use, it is bound to the accessibility service the user enabled by hand, and it
 * never decides anything: every request passes this gateway before and after the action.
 *
 * The boundary is a property of the build and not a promise: it is checked by the checks of
 * the policy, which read the sources of this package and the manifest of the app.
 */
internal object PhoneUseBoundary {

    /**
     * True when this build drives the screen of the device.
     *
     * It is true, and it is narrow: the engine scrolls the window of the target or clicks one
     * resource of the target that the user of this device allowed on the trusted screen. It
     * has no gesture, no text input, no global action and no shell.
     */
    const val DRIVES_THE_SCREEN = true

    /** True when this build captures the screen of the device. It is false in this build. */
    const val CAPTURES_THE_SCREEN = false

    /** True when this build declares an accessibility service. It is true in this build. */
    const val DECLARES_AN_ACCESSIBILITY_SERVICE = true

    /**
     * True when this build exposes a tool of the phone use to a model.
     *
     * It is true, and the tool is only ever installed for a role profile that names it, for a
     * canonical session whose tool scope the policy store allows, and while the accessibility
     * service the user enabled by hand is really bound.
     */
    const val EXPOSES_A_PHONE_USE_TOOL = true
}

/**
 * The gateway of the phone use.
 *
 * The gateway decides whether a request of the phone use may be made. It never makes it: it
 * has no way to tap, to swipe, to read the screen or to run anything on the device. It only
 * answers, and it answers with a refusal whenever anything is unknown.
 *
 * The gateway refuses in these cases:
 *
 * - the session that asks is not a session of the control plane, so a local task never reaches
 *   the phone use;
 * - the screen of the device is locked, so the state of the screen is not known;
 * - the package of the target cannot be resolved to a real identity;
 * - the target is this app itself, so the screen of the policy can never be driven;
 * - the target is a permission or a security surface of the system;
 * - the session has no explicit allow for the resolved identity of the target;
 * - nothing is known about the windows of the screen, or the order of the windows is not
 *   unambiguous;
 * - the topmost window of the screen is not known, or the target is not on the screen;
 * - another window lies over the target, or it is an overlay of an accessibility service;
 * - the coordinate of the request is not inside the window of the target.
 *
 * The allowlist of a session is explicit. A session that was never given an allow for a target
 * has none, so the phone use of a session is denied until the user of this device allows the
 * resolved identity of the target.
 */
internal class PhoneUsePolicyGateway(
    private val gate: PolicyGate,
    private val resolver: PhoneUseTargetResolver,
    private val screen: PhoneUseScreenState,
    private val windows: PhoneUseWindowSource,
    /** The package of this app. */
    private val ownPackage: String,
    /** The packages that are never a target. */
    private val protectedSurfaces: Set<String> = DEFAULT_PROTECTED_SURFACES,
) {

    /**
     * The decision for one request of the phone use.
     *
     * The decision names the resolved identity of the target, so a reader of the decision sees
     * the app that was really looked at and never the name that was asked for.
     */
    fun authorize(
        session: PolicySessionKey,
        action: PhoneUseAction,
        targetPackage: String,
    ): PhoneUseDecision {
        if (session.namespace != PolicySessionNamespace.CANONICAL) {
            return refuse(PhoneUseRefusal.SESSION_UNKNOWN, "A local task never holds the phone use of a session")
        }
        if (isLocked()) {
            return refuse(PhoneUseRefusal.SCREEN_LOCKED, "The screen of the device is locked")
        }
        val identity = resolve(targetPackage)
            ?: return refuse(PhoneUseRefusal.TARGET_UNRESOLVED, "The target could not be resolved")
        if (identity.packageName == ownPackage) {
            return refuse(PhoneUseRefusal.OWN_APP, "This app is never a target of the phone use")
        }
        if (identity.packageName in protectedSurfaces) {
            return refuse(PhoneUseRefusal.PROTECTED_SURFACE, "The target is a security surface of the system")
        }
        if (!gate.decide(session, PolicyCapability.PHONE_USE, identity.token).allowed) {
            return refuse(PhoneUseRefusal.NOT_ALLOWED, "The session has no allow for this target")
        }
        return authorizeAgainstScreen(action, identity)
    }

    /**
     * The decision against the real state of the screen.
     *
     * The layers of the screen have to be known and have to be ordered, so the topmost window
     * of the screen is known and the target is the app that is really in front of the user.
     */
    private fun authorizeAgainstScreen(
        action: PhoneUseAction,
        identity: PhoneUseTargetIdentity,
    ): PhoneUseDecision {
        val layers = orderedLayers()
            ?: return refuse(PhoneUseRefusal.NO_WINDOW_LAYER, "Nothing is known about the windows of the screen")
        val topmost = layers.first()
        val topmostPackage = topmost.packageName?.trim()?.takeIf { it.isNotEmpty() }
            ?: return refuse(PhoneUseRefusal.TOPMOST_UNKNOWN, "The topmost window of the screen is not known")
        val targetIndex = layers.indexOfFirst { it.packageName?.trim() == identity.packageName }
        if (targetIndex < 0) {
            return refuse(PhoneUseRefusal.TARGET_NOT_FOREGROUND, "The target is not on the screen")
        }
        // An action has to land on the topmost real window of the screen, so nothing at all may
        // lie over the target: not another app, not an overlay and not the keyboard of the user.
        // A read of the structure of the target stays allowed under the keyboard of the user,
        // because the keyboard is not read and the target is still the app below it.
        val acts = action is PhoneUseAction.ScrollWindow || action is PhoneUseAction.ClickResource
        // Every window above the target has to be the keyboard of the user. Another window
        // above the target would take the tap and would be seen on a screenshot.
        for (index in 0 until targetIndex) {
            val above = layers[index]
            if (above.isAccessibilityOverlay || above.type != PhoneUseWindowType.INPUT_METHOD || acts) {
                return refuse(PhoneUseRefusal.OVERLAY_PRESENT, "Another window lies over the target")
            }
        }
        if (action is PhoneUseAction.Screenshot && topmostPackage != identity.packageName) {
            // A screenshot shows the topmost window, so a screenshot of the target is only a
            // screenshot of the target when the target is the topmost window.
            return refuse(PhoneUseRefusal.TARGET_NOT_FOREGROUND, "The target is not the window in front of the user")
        }
        val target = layers[targetIndex]
        if (action is PhoneUseAction.Observe || acts) {
            // A window of a kind this build does not know is a window nothing may be read from
            // and nothing may be driven in.
            if (target.type != PhoneUseWindowType.APPLICATION) {
                return refuse(PhoneUseRefusal.WINDOW_NOT_APPLICATION, "The window of the target is not a window of an app")
            }
            if (target.windowId == PhoneUseWindowLayer.UNKNOWN_WINDOW_ID || target.bounds.isEmpty) {
                return refuse(PhoneUseRefusal.WINDOW_UNKNOWN, "The window of the target is not known")
            }
        }
        if (action is PhoneUseAction.ClickResource) {
            // The resource has to be a resource of the app the platform resolved. A resource of
            // another package can never be named, whatever the request says.
            val resource = action.resourceId.trim()
            if (resource.isEmpty() || resource.length > MAX_RESOURCE_ID_LENGTH ||
                !resource.startsWith(identity.packageName + RESOURCE_ID_SEPARATOR)
            ) {
                return refuse(PhoneUseRefusal.RESOURCE_NOT_IN_TARGET, "The resource does not belong to the target")
            }
        }
        if (action is PhoneUseAction.Coordinate) {
            if (target.bounds.isEmpty || !target.bounds.contains(action.x, action.y)) {
                return refuse(
                    PhoneUseRefusal.COORDINATE_OUTSIDE_WINDOW,
                    "The coordinate is not inside the window of the target",
                )
            }
            // The keyboard of the user lies over the target, so a tap on a coordinate of the
            // keyboard would reach the keyboard and not the target.
            for (index in 0 until targetIndex) {
                val above = layers[index]
                if (above.bounds.contains(action.x, action.y)) {
                    return refuse(
                        PhoneUseRefusal.COORDINATE_OUTSIDE_WINDOW,
                        "The coordinate is not inside the window of the target",
                    )
                }
            }
        }
        return PhoneUseDecision(
            allowed = true,
            refusal = null,
            reason = "allowed",
            identity = identity,
        )
    }

    /** The layers of the screen, ordered, or null when the order is not known. */
    private fun orderedLayers(): List<PhoneUseWindowLayer>? {
        val layers = try {
            windows.currentLayers()
        } catch (failure: Exception) {
            return null
        }
        if (layers.isEmpty()) return null
        val ordered = layers.sortedBy { it.order }
        for (index in 1 until ordered.size) {
            // Two windows with the same place cannot be told apart, so the order of the
            // layers is not known and nothing may be driven.
            if (ordered[index].order == ordered[index - 1].order) return null
        }
        return ordered
    }

    /** True while the screen of the device is locked. */
    private fun isLocked(): Boolean = try {
        screen.isLocked()
    } catch (failure: Exception) {
        // A screen whose state cannot be read is a screen that is not known.
        true
    }

    /** The identity of the target, or null when the platform cannot resolve it. */
    private fun resolve(targetPackage: String): PhoneUseTargetIdentity? {
        val trimmed = targetPackage.trim()
        if (trimmed.isEmpty()) return null
        return try {
            resolver.resolve(trimmed)
        } catch (failure: Exception) {
            null
        }
    }

    /** The refusal of a request. */
    private fun refuse(refusal: PhoneUseRefusal, reason: String): PhoneUseDecision =
        PhoneUseDecision(allowed = false, refusal = refusal, reason = reason, identity = null)

    companion object {
        /** The largest accepted length of the name of a resource of the target. */
        const val MAX_RESOURCE_ID_LENGTH = 256

        /** The separator the platform puts between the package and the id of a resource. */
        const val RESOURCE_ID_SEPARATOR = ":id/"

        /**
         * The packages that are never a target of the phone use.
         *
         * The list holds the surfaces that carry the permissions of the device and the
         * security of the system: the screen of the settings, the screen of the permissions,
         * the installer of the packages, the windows of the system and the shell. A request
         * for one of them is refused even when a session holds an allow for it, so a session
         * can never reach a consent of the system.
         */
        val DEFAULT_PROTECTED_SURFACES: Set<String> = setOf(
            "android",
            "com.android.settings",
            "com.android.permissioncontroller",
            "com.android.packageinstaller",
            "com.android.systemui",
            "com.android.shell",
            "com.android.providers.settings",
            "com.android.keychain",
            "com.android.server.telecom",
        )
    }
}

/**
 * The decision of the gateway of the phone use.
 *
 * The decision names the resolved identity of the target when the request was allowed, so a
 * reader of a decision sees the app that was really looked at.
 */
internal data class PhoneUseDecision(
    /** True when the request may be made. */
    val allowed: Boolean,
    /** The reason of the refusal, or null when the request was allowed. */
    val refusal: PhoneUseRefusal?,
    /** A short reason, never the name of another app. */
    val reason: String,
    /** The identity of the target, or null when the request was refused. */
    val identity: PhoneUseTargetIdentity?,
)
