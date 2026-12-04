package superagent.android.policy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The gateway of the phone use, checked without a device.
 *
 * The gateway decides whether a request of the phone use may be made. It never makes it, and
 * it refuses whenever anything about the screen or about the target is not known.
 */
class PhoneUsePolicyGatewayTest {

    private val ownPackage = "superagent.android"
    private val session = PolicySessionKey.canonical("session-a")
    private val target = PhoneUseTargetIdentity(
        packageName = "com.example.contacts",
        uid = 10_234,
        signatureSha256 = "aa".repeat(32),
        component = "com.example.contacts/.MainActivity",
    )

    @Test
    fun aSessionWithoutAnAllowIsRefused() {
        val gateway = newGateway(store = storeOfAuthorizedScope())

        val decision = gateway.authorize(session, PhoneUseAction.Screenshot, target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.NOT_ALLOWED, decision.refusal)
    }

    @Test
    fun anAllowOfTheResolvedIdentityIsEnough() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(store = store)

        val decision = gateway.authorize(session, PhoneUseAction.Screenshot, target.packageName)

        assertTrue(decision.allowed)
        assertNull(decision.refusal)
        assertNotNull(decision.identity)
        assertEquals(target.token, decision.identity?.token)
    }

    @Test
    fun anAllowOfTheNameOfThePackageIsNotAnAllowOfItsIdentity() {
        val store = storeOfAuthorizedScope()
        // The allow names the package, not the identity the platform resolved.
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.packageName)
        val gateway = newGateway(store = store)

        val decision = gateway.authorize(session, PhoneUseAction.Screenshot, target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.NOT_ALLOWED, decision.refusal)
    }

    @Test
    fun aLocalTaskNeverReachesThePhoneUse() {
        val store = storeOfAuthorizedScope()
        val local = PolicySessionKey.local("task-a")
        store.policyOperator().allow(local, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(store = store)

        val decision = gateway.authorize(local, PhoneUseAction.Screenshot, target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.SESSION_UNKNOWN, decision.refusal)
    }

    @Test
    fun aLockedScreenIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(store = store, screen = FixedScreen(locked = true))

        val decision = gateway.authorize(session, PhoneUseAction.Screenshot, target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.SCREEN_LOCKED, decision.refusal)
    }

    @Test
    fun aTargetThatCannotBeResolvedIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(store = store, resolver = FixedResolver(null))

        val decision = gateway.authorize(session, PhoneUseAction.Screenshot, target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.TARGET_UNRESOLVED, decision.refusal)
    }

    @Test
    fun thisAppIsNeverATarget() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(store = store, resolver = FixedResolver(target.copy(packageName = ownPackage)))

        val decision = gateway.authorize(session, PhoneUseAction.Screenshot, ownPackage)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.OWN_APP, decision.refusal)
    }

    @Test
    fun aSecuritySurfaceOfTheSystemIsNeverATarget() {
        val store = storeOfAuthorizedScope()
        val settings = target.copy(packageName = "com.android.settings")
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, settings.token)
        val gateway = newGateway(store = store, resolver = FixedResolver(settings))

        val decision = gateway.authorize(session, PhoneUseAction.Screenshot, settings.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.PROTECTED_SURFACE, decision.refusal)
    }

    @Test
    fun aScreenWithoutKnownWindowsIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(store = store, windows = FixedWindows(emptyList()))

        val decision = gateway.authorize(session, PhoneUseAction.Screenshot, target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.NO_WINDOW_LAYER, decision.refusal)
    }

    @Test
    fun anAmbiguousOrderOfTheWindowsIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(
            store = store,
            windows = FixedWindows(
                listOf(
                    layer(target.packageName, order = 0),
                    layer(target.packageName, order = 0),
                ),
            ),
        )

        val decision = gateway.authorize(session, PhoneUseAction.Screenshot, target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.NO_WINDOW_LAYER, decision.refusal)
    }

    @Test
    fun aTopmostWindowWithoutAPackageIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(
            store = store,
            windows = FixedWindows(listOf(layer(packageName = null, order = 0))),
        )

        val decision = gateway.authorize(session, PhoneUseAction.Screenshot, target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.TOPMOST_UNKNOWN, decision.refusal)
    }

    @Test
    fun aTargetThatIsNotOnTheScreenIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(
            store = store,
            windows = FixedWindows(listOf(layer("com.example.other", order = 0))),
        )

        val decision = gateway.authorize(session, PhoneUseAction.Screenshot, target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.TARGET_NOT_FOREGROUND, decision.refusal)
    }

    @Test
    fun aWindowOverTheTargetIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(
            store = store,
            windows = FixedWindows(
                listOf(
                    layer("com.example.overlay", order = 0, type = PhoneUseWindowType.APPLICATION),
                    layer(target.packageName, order = 1),
                ),
            ),
        )

        val decision = gateway.authorize(session, PhoneUseAction.Screenshot, target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.OVERLAY_PRESENT, decision.refusal)
    }

    @Test
    fun anAccessibilityOverlayOverTheTargetIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(
            store = store,
            windows = FixedWindows(
                listOf(
                    layer(
                        packageName = "com.example.overlay",
                        order = 0,
                        type = PhoneUseWindowType.INPUT_METHOD,
                        isAccessibilityOverlay = true,
                    ),
                    layer(target.packageName, order = 1),
                ),
            ),
        )

        val decision = gateway.authorize(session, PhoneUseAction.Screenshot, target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.OVERLAY_PRESENT, decision.refusal)
    }

    @Test
    fun aCoordinateOutsideTheWindowOfTheTargetIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(store = store)

        val decision = gateway.authorize(session, PhoneUseAction.Coordinate(1200, 1400), target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.COORDINATE_OUTSIDE_WINDOW, decision.refusal)
    }

    @Test
    fun aCoordinateInsideTheWindowOfTheTargetIsAllowed() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(store = store)

        val decision = gateway.authorize(session, PhoneUseAction.Coordinate(50, 60), target.packageName)

        assertTrue(decision.allowed)
        assertNull(decision.refusal)
    }

    @Test
    fun theKeyboardOfTheUserMayLieOverTheTarget() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(
            store = store,
            windows = FixedWindows(
                listOf(
                    layer(
                        packageName = "com.example.keyboard",
                        order = 0,
                        type = PhoneUseWindowType.INPUT_METHOD,
                        bounds = PhoneUseBounds(0, 1000, 1000, 2000),
                    ),
                    layer(target.packageName, order = 1),
                ),
            ),
        )

        val decision = gateway.authorize(session, PhoneUseAction.Coordinate(50, 60), target.packageName)

        assertTrue(decision.allowed)
    }

    @Test
    fun aCoordinateOnTheKeyboardOfTheUserIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(
            store = store,
            windows = FixedWindows(
                listOf(
                    layer(
                        packageName = "com.example.keyboard",
                        order = 0,
                        type = PhoneUseWindowType.INPUT_METHOD,
                        bounds = PhoneUseBounds(0, 1000, 1000, 2000),
                    ),
                    layer(target.packageName, order = 1),
                ),
            ),
        )

        val decision = gateway.authorize(session, PhoneUseAction.Coordinate(50, 1500), target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.COORDINATE_OUTSIDE_WINDOW, decision.refusal)
    }

    @Test
    fun aScreenshotOfAnotherAppIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(
            store = store,
            windows = FixedWindows(
                listOf(
                    layer("com.example.keyboard", order = 0, type = PhoneUseWindowType.INPUT_METHOD),
                    layer(target.packageName, order = 1),
                ),
            ),
        )

        val decision = gateway.authorize(session, PhoneUseAction.Screenshot, target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.TARGET_NOT_FOREGROUND, decision.refusal)
    }

    @Test
    fun anObservationOfTheTargetIsAllowed() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(store = store, windows = FixedWindows(listOf(layer(target.packageName, order = 0, windowId = 7))))

        val decision = gateway.authorize(session, PhoneUseAction.Observe, target.packageName)

        assertTrue(decision.allowed)
        assertNull(decision.refusal)
    }

    @Test
    fun anObservationOfAWindowThePlatformDidNotNameIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(store = store)

        val decision = gateway.authorize(session, PhoneUseAction.Observe, target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.WINDOW_UNKNOWN, decision.refusal)
    }

    @Test
    fun anObservationOfAWindowThatIsNotAWindowOfAnAppIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(
            store = store,
            windows = FixedWindows(
                listOf(layer(target.packageName, order = 0, type = PhoneUseWindowType.OTHER, windowId = 7)),
            ),
        )

        val decision = gateway.authorize(session, PhoneUseAction.Observe, target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.WINDOW_NOT_APPLICATION, decision.refusal)
    }

    @Test
    fun anActionUnderTheKeyboardOfTheUserIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(
            store = store,
            windows = FixedWindows(
                listOf(
                    layer(
                        packageName = "com.example.keyboard",
                        order = 0,
                        type = PhoneUseWindowType.INPUT_METHOD,
                        bounds = PhoneUseBounds(0, 1000, 1000, 2000),
                    ),
                    layer(target.packageName, order = 1, windowId = 7),
                ),
            ),
        )

        val decision = gateway.authorize(session, PhoneUseAction.ScrollWindow(forward = true), target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.OVERLAY_PRESENT, decision.refusal)
    }

    @Test
    fun aScrollOfTheWindowOfTheTargetIsAllowed() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(store = store, windows = FixedWindows(listOf(layer(target.packageName, order = 0, windowId = 7))))

        val decision = gateway.authorize(session, PhoneUseAction.ScrollWindow(forward = false), target.packageName)

        assertTrue(decision.allowed)
    }

    @Test
    fun aClickOnAResourceOfTheTargetIsAllowed() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(store = store, windows = FixedWindows(listOf(layer(target.packageName, order = 0, windowId = 7))))

        val decision = gateway.authorize(
            session,
            PhoneUseAction.ClickResource("${target.packageName}:id/ok"),
            target.packageName,
        )

        assertTrue(decision.allowed)
    }

    @Test
    fun aClickOnAResourceOfAnotherAppIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(store = store, windows = FixedWindows(listOf(layer(target.packageName, order = 0, windowId = 7))))

        val decision = gateway.authorize(
            session,
            PhoneUseAction.ClickResource("com.example.other:id/ok"),
            target.packageName,
        )

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.RESOURCE_NOT_IN_TARGET, decision.refusal)
    }

    @Test
    fun aClickWithoutAResourceIsRefused() {
        val store = storeOfAuthorizedScope()
        store.policyOperator().allow(session, PolicyCapability.PHONE_USE, target.token)
        val gateway = newGateway(store = store, windows = FixedWindows(listOf(layer(target.packageName, order = 0, windowId = 7))))

        val decision = gateway.authorize(session, PhoneUseAction.ClickResource("   "), target.packageName)

        assertFalse(decision.allowed)
        assertEquals(PhoneUseRefusal.RESOURCE_NOT_IN_TARGET, decision.refusal)
    }

    // ---------------------------------------------------------------- helpers

    private val accountScope = PolicyAppScope.account("https://node.example.ts.net", "node-a")

    private fun storeOfAuthorizedScope(): PolicyStore = PolicyStore.inMemory(
        accountScope,
        configuration = PolicyScopeConfiguration(localGrantConfersCanonicalAuthority = true),
    )

    /** A gateway that looks at a screen of the device. */
    private fun newGateway(
        store: PolicyStore,
        resolver: PhoneUseTargetResolver = FixedResolver(target),
        screen: PhoneUseScreenState = FixedScreen(locked = false),
        windows: PhoneUseWindowSource = FixedWindows(listOf(layer(target.packageName, order = 0))),
    ): PhoneUsePolicyGateway = PhoneUsePolicyGateway(
        gate = store,
        resolver = resolver,
        screen = screen,
        windows = windows,
        ownPackage = ownPackage,
    )

    /** One window of the screen. */
    private fun layer(
        packageName: String?,
        order: Int,
        type: PhoneUseWindowType = PhoneUseWindowType.APPLICATION,
        isAccessibilityOverlay: Boolean = false,
        bounds: PhoneUseBounds = PhoneUseBounds(0, 0, 1000, 1000),
        windowId: Int = PhoneUseWindowLayer.UNKNOWN_WINDOW_ID,
    ): PhoneUseWindowLayer = PhoneUseWindowLayer(
        packageName = packageName,
        className = packageName?.let { "$it.MainActivity" },
        bounds = bounds,
        type = type,
        isAccessibilityOverlay = isAccessibilityOverlay,
        order = order,
        windowId = windowId,
    )

    /** A resolver that always answers the same identity. */
    private class FixedResolver(private val identity: PhoneUseTargetIdentity?) : PhoneUseTargetResolver {
        override fun resolve(packageName: String): PhoneUseTargetIdentity? = identity
    }

    /** A screen that is either locked or not. */
    private class FixedScreen(private val locked: Boolean) : PhoneUseScreenState {
        override fun isLocked(): Boolean = locked
    }

    /** A screen with a fixed list of windows. */
    private class FixedWindows(private val layers: List<PhoneUseWindowLayer>) : PhoneUseWindowSource {
        override fun currentLayers(): List<PhoneUseWindowLayer> = layers
    }
}
