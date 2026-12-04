package superagent.android.phoneuse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import superagent.android.policy.PhoneUseAction
import superagent.android.policy.PhoneUseBounds
import superagent.android.policy.PhoneUsePolicyGateway
import superagent.android.policy.PhoneUseRefusal
import superagent.android.policy.PhoneUseScreenState
import superagent.android.policy.PhoneUseTargetIdentity
import superagent.android.policy.PhoneUseTargetResolver
import superagent.android.policy.PhoneUseWindowLayer
import superagent.android.policy.PhoneUseWindowSource
import superagent.android.policy.PhoneUseWindowType
import superagent.android.policy.PolicyAppScope
import superagent.android.policy.PolicyCapability
import superagent.android.policy.PolicyScopeConfiguration
import superagent.android.policy.PolicySessionKey
import superagent.android.policy.PolicyStore

/**
 * The engine of the controlled phone use, checked without a device.
 *
 * The engine reads nothing before the gateway allowed a request, drives nothing before every
 * check passed, and reports what the platform really did. The checks here use a fake screen, a
 * fake reader and a fake driver, so nothing here needs an accessibility service.
 */
class PhoneUseEngineTest {

    private val ownPackage = "superagent.android"
    private val sessionA = PolicySessionKey.canonical("session-a")
    private val sessionB = PolicySessionKey.canonical("session-b")
    private val target = PhoneUseTargetIdentity(
        packageName = "com.example.contacts",
        uid = 10_234,
        signatureSha256 = "aa".repeat(32),
        component = "com.example.contacts/.MainActivity",
    )
    private val resourceId = "com.example.contacts:id/ok"

    private var now = 1_000L
    private var bound = true
    private var identity: PhoneUseTargetIdentity? = target
    private var locked = false
    private var layers = listOf(layer(target.packageName, order = 0, windowId = 7))
    private val reads = mutableListOf<Int>()
    private val drives = mutableListOf<String>()
    private var driveOutcome = PhoneUseDriveOutcome.PERFORMED
    private var layersAfterDrive: List<PhoneUseWindowLayer>? = null
    private val approvals = PhoneUseUserApprovalStore { now }

    private fun engine(store: PolicyStore): PhoneUseEngine {
        val resolver = object : PhoneUseTargetResolver {
            override fun resolve(packageName: String): PhoneUseTargetIdentity? = identity
        }
        val screen = object : PhoneUseScreenState {
            override fun isLocked(): Boolean = locked
        }
        val source = object : PhoneUseWindowSource {
            override fun currentLayers(): List<PhoneUseWindowLayer> = layers
        }
        return PhoneUseEngine(
            gateway = PhoneUsePolicyGateway(
                gate = store,
                resolver = resolver,
                screen = screen,
                windows = source,
                ownPackage = ownPackage,
            ),
            windows = source,
            resolver = resolver,
            structure = object : PhoneUseStructureReader {
                override fun read(windowId: Int, expectedPackage: String): List<PhoneUseNode>? {
                    reads += windowId
                    return listOf(
                        PhoneUseNode(
                            depth = 0,
                            className = "android.widget.FrameLayout",
                            resourceId = null,
                            clickable = false,
                            scrollable = true,
                            visible = true,
                            bounds = PhoneUseBounds(0, 0, 1000, 1000),
                            childCount = 1,
                        ),
                    )
                }
            },
            driver = object : PhoneUseDriver {
                override fun scrollWindow(windowId: Int, expectedPackage: String, forward: Boolean): PhoneUseDriveOutcome {
                    drives += "scroll:$windowId:$forward"
                    layersAfterDrive?.let { layers = it }
                    return driveOutcome
                }

                override fun clickResource(windowId: Int, expectedPackage: String, resourceId: String): PhoneUseDriveOutcome {
                    drives += "click:$windowId:$resourceId"
                    return driveOutcome
                }
            },
            approvals = approvals,
            observations = PhoneUseObservationStore(clock = { now }),
            serviceBound = { bound },
            clock = { now },
        )
    }

    private fun allowedStore(): PolicyStore {
        val store = PolicyStore.inMemory(
            PolicyAppScope.account("https://node.example.ts.net", "node-a"),
            configuration = PolicyScopeConfiguration(localGrantConfersCanonicalAuthority = true),
        )
        store.policyOperator().allow(sessionA, PolicyCapability.PHONE_USE, target.token)
        store.policyOperator().allow(sessionB, PolicyCapability.PHONE_USE, target.token)
        return store
    }

    private fun observed(store: PolicyStore = allowedStore()): Pair<PhoneUseEngine, PhoneUseObservation> {
        val engine = engine(store)
        val result = engine.observe(sessionA, target.packageName)
        val observation = result.observation
        assertNotNull("The observation was refused: ${result.refusal}", observation)
        return engine to observation!!
    }

    @Test
    fun nothingIsReadWhileTheServiceIsNotBound() {
        bound = false
        val result = engine(allowedStore()).observe(sessionA, target.packageName)

        assertEquals(PhoneUseOutcome.SERVICE_UNAVAILABLE, result.outcome)
        assertNull(result.observation)
        assertTrue(reads.isEmpty())
    }

    @Test
    fun nothingIsReadWithoutAnAllowOfTheSession() {
        val store = PolicyStore.inMemory(
            PolicyAppScope.account("https://node.example.ts.net", "node-a"),
            configuration = PolicyScopeConfiguration(localGrantConfersCanonicalAuthority = true),
        )

        val result = engine(store).observe(sessionA, target.packageName)

        assertEquals(PhoneUseOutcome.REFUSED, result.outcome)
        assertEquals(PhoneUseRefusal.NOT_ALLOWED, result.refusal)
        assertTrue(reads.isEmpty())
    }

    @Test
    fun aLocalTaskNeverObserves() {
        val store = allowedStore()
        store.policyOperator().allow(PolicySessionKey.local("task-a"), PolicyCapability.PHONE_USE, target.token)

        val result = engine(store).observe(PolicySessionKey.local("task-a"), target.packageName)

        assertEquals(PhoneUseRefusal.SESSION_UNKNOWN, result.refusal)
        assertTrue(reads.isEmpty())
    }

    @Test
    fun aLockedScreenIsNeverRead() {
        locked = true

        val result = engine(allowedStore()).observe(sessionA, target.packageName)

        assertEquals(PhoneUseRefusal.SCREEN_LOCKED, result.refusal)
        assertTrue(reads.isEmpty())
    }

    @Test
    fun anOverlayOverTheTargetIsNeverRead() {
        layers = listOf(
            layer("com.example.overlay", order = 0, type = PhoneUseWindowType.SYSTEM),
            layer(target.packageName, order = 1, windowId = 7),
        )

        val result = engine(allowedStore()).observe(sessionA, target.packageName)

        assertEquals(PhoneUseRefusal.OVERLAY_PRESENT, result.refusal)
        assertTrue(reads.isEmpty())
    }

    @Test
    fun aWindowThePlatformDidNotNameIsNeverRead() {
        layers = listOf(layer(target.packageName, order = 0))

        val result = engine(allowedStore()).observe(sessionA, target.packageName)

        assertEquals(PhoneUseRefusal.WINDOW_UNKNOWN, result.refusal)
        assertTrue(reads.isEmpty())
    }

    @Test
    fun anObservationIsBoundToTheSessionTheWindowAndTheIdentity() {
        val (_, observation) = observed()

        assertEquals(sessionA, observation.session)
        assertEquals(target.token, observation.identity.token)
        assertEquals(7, observation.windowId)
        assertEquals(1, reads.size)
        assertEquals(7, reads.first())
    }

    @Test
    fun anObservationOfAnotherSessionDrivesNothing() {
        val (engine, observation) = observed()

        val result = engine.act(sessionB, observation.id, PhoneUseAction.ScrollWindow(forward = true))

        assertEquals(PhoneUseRefusal.OBSERVATION_OTHER_SESSION, result.refusal)
        assertFalse(result.performed)
        assertTrue(drives.isEmpty())
    }

    @Test
    fun anObservationThatIsTooOldDrivesNothing() {
        val (engine, observation) = observed()
        now += PhoneUseObservationStore.DEFAULT_LIFETIME_MILLIS + 1

        val result = engine.act(sessionA, observation.id, PhoneUseAction.ScrollWindow(forward = true))

        assertEquals(PhoneUseRefusal.OBSERVATION_EXPIRED, result.refusal)
        assertTrue(drives.isEmpty())
    }

    @Test
    fun anObservationDrivesOneActionOnly() {
        val (engine, observation) = observed()

        val first = engine.act(sessionA, observation.id, PhoneUseAction.ScrollWindow(forward = true))
        val second = engine.act(sessionA, observation.id, PhoneUseAction.ScrollWindow(forward = true))

        assertEquals(PhoneUseOutcome.PERFORMED, first.outcome)
        assertEquals(PhoneUseRefusal.OBSERVATION_UNKNOWN, second.refusal)
        assertEquals(1, drives.size)
    }

    @Test
    fun aCoordinateAndAScreenshotAreNeverDriven() {
        val (engine, observation) = observed()

        val tap = engine.act(sessionA, observation.id, PhoneUseAction.Coordinate(10, 10))
        assertEquals(PhoneUseRefusal.UNSUPPORTED_ACTION, tap.refusal)
        val shot = engine.act(sessionA, observation.id, PhoneUseAction.Screenshot)
        assertEquals(PhoneUseRefusal.UNSUPPORTED_ACTION, shot.refusal)

        assertTrue(drives.isEmpty())
    }

    @Test
    fun aScrollOfTheObservedWindowIsPerformedAndVerified() {
        val (engine, observation) = observed()

        val result = engine.act(sessionA, observation.id, PhoneUseAction.ScrollWindow(forward = true))

        assertEquals(PhoneUseOutcome.PERFORMED, result.outcome)
        assertTrue(result.performed)
        assertTrue(result.verified)
        assertNull(result.verifyRefusal)
        assertEquals(listOf("scroll:7:true"), drives)
    }

    @Test
    fun aClickWithoutTheAllowOfTheUserIsRefusedAndWaits() {
        val (engine, observation) = observed()

        val result = engine.act(sessionA, observation.id, PhoneUseAction.ClickResource(resourceId))

        assertEquals(PhoneUseRefusal.NOT_APPROVED_BY_USER, result.refusal)
        assertFalse(result.performed)
        assertTrue(drives.isEmpty())
        assertNotNull(result.pendingRequestId)
        assertEquals(1, approvals.pending().size)
    }

    @Test
    fun aClickTheUserAllowedIsPerformed() {
        val (engine, observation) = observed()
        val request = requireNotNull(approvals.request(sessionA.sessionId, target, resourceId))
        approvals.answer(request.id, approved = true)

        val result = engine.act(sessionA, observation.id, PhoneUseAction.ClickResource(resourceId))

        assertEquals(PhoneUseOutcome.PERFORMED, result.outcome)
        assertTrue(result.performed)
        assertTrue(result.verified)
        assertEquals(listOf("click:7:$resourceId"), drives)
    }

    @Test
    fun aClickTheUserWithdrewIsRefusedAgain() {
        val (engine, observation) = observed()
        val request = requireNotNull(approvals.request(sessionA.sessionId, target, resourceId))
        approvals.answer(request.id, approved = true)
        approvals.withdraw(request.id)

        val result = engine.act(sessionA, observation.id, PhoneUseAction.ClickResource(resourceId))

        assertEquals(PhoneUseRefusal.NOT_APPROVED_BY_USER, result.refusal)
        assertTrue(drives.isEmpty())
    }

    @Test
    fun anActionOnAWindowThatIsNotTheObservedOneIsRefused() {
        val (engine, observation) = observed()
        layers = listOf(layer(target.packageName, order = 0, windowId = 9))

        val result = engine.act(sessionA, observation.id, PhoneUseAction.ScrollWindow(forward = true))

        assertEquals(PhoneUseRefusal.WINDOW_CHANGED, result.refusal)
        assertTrue(drives.isEmpty())
    }

    @Test
    fun anActionOnATargetWhoseIdentityChangedIsRefused() {
        val (engine, observation) = observed()
        identity = target.copy(uid = 10_235)

        val result = engine.act(sessionA, observation.id, PhoneUseAction.ScrollWindow(forward = true))

        assertEquals(PhoneUseRefusal.TARGET_CHANGED, result.refusal)
        assertTrue(drives.isEmpty())
    }

    @Test
    fun anActionUnderAWindowThatAppearedIsRefused() {
        val (engine, observation) = observed()
        layers = listOf(
            layer("com.example.overlay", order = 0, type = PhoneUseWindowType.APPLICATION),
            layer(target.packageName, order = 1, windowId = 7),
        )

        val result = engine.act(sessionA, observation.id, PhoneUseAction.ScrollWindow(forward = true))

        assertEquals(PhoneUseRefusal.OVERLAY_PRESENT, result.refusal)
        assertTrue(drives.isEmpty())
    }

    @Test
    fun anActionThePlatformDidNotPerformIsNotReportedAsPerformed() {
        val (engine, observation) = observed()
        driveOutcome = PhoneUseDriveOutcome.FAILED

        val result = engine.act(sessionA, observation.id, PhoneUseAction.ScrollWindow(forward = true))

        assertEquals(PhoneUseOutcome.NOT_PERFORMED, result.outcome)
        assertFalse(result.performed)
        assertFalse(result.verified)
        assertEquals(PhoneUseDriveOutcome.FAILED, result.drive)
    }

    @Test
    fun anActionThatLeavesTheTargetIsPerformedButNotVerified() {
        val (engine, observation) = observed()
        // The action really happened, and the screen behind it is a surface of the system.
        driveOutcome = PhoneUseDriveOutcome.PERFORMED
        layersAfterDrive = listOf(layer("com.android.settings", order = 0, windowId = 11))

        val result = engine.act(sessionA, observation.id, PhoneUseAction.ScrollWindow(forward = true))

        assertTrue(result.performed)
        assertFalse(result.verified)
        assertEquals(PhoneUseRefusal.TARGET_NOT_FOREGROUND, result.verifyRefusal)
        assertFalse(result.reason.contains("com.android.settings"))
    }

    @Test
    fun anActionAfterTheScreenWasLockedIsRefused() {
        val (engine, observation) = observed()
        locked = true

        val result = engine.act(sessionA, observation.id, PhoneUseAction.ScrollWindow(forward = true))

        assertEquals(PhoneUseRefusal.SCREEN_LOCKED, result.refusal)
        assertTrue(drives.isEmpty())
    }

    // ---------------------------------------------------------------- helpers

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
}
