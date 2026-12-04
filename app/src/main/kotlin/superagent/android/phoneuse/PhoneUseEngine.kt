package superagent.android.phoneuse

import superagent.android.policy.PhoneUseAction
import superagent.android.policy.PhoneUsePolicyGateway
import superagent.android.policy.PhoneUseRefusal
import superagent.android.policy.PhoneUseTargetIdentity
import superagent.android.policy.PhoneUseTargetResolver
import superagent.android.policy.PhoneUseWindowLayer
import superagent.android.policy.PhoneUseWindowSource
import superagent.android.policy.PhoneUseWindowType
import superagent.android.policy.PolicySessionKey

/** What really happened when the engine was asked for something. */
internal enum class PhoneUseOutcome {
    /** The window of the target was read and an observation was handed out. */
    OBSERVED,

    /** Nothing was read and nothing was driven. */
    REFUSED,

    /** The accessibility service of this device is not bound, so nothing can be read or driven. */
    SERVICE_UNAVAILABLE,

    /** The platform really performed the action. */
    PERFORMED,

    /** The action was admitted, but the platform did not perform it. */
    NOT_PERFORMED,
}

/** The result of one observation. */
internal data class PhoneUseObserveResult(
    /** What really happened. */
    val outcome: PhoneUseOutcome,
    /** The code of the refusal, or null when the observation was taken. */
    val refusal: PhoneUseRefusal?,
    /** A short reason. It never names another app. */
    val reason: String,
    /** The observation, or null when none was taken. */
    val observation: PhoneUseObservation?,
)

/** The result of one action. */
internal data class PhoneUseActResult(
    /** What really happened. */
    val outcome: PhoneUseOutcome,
    /** The code of the refusal, or null when the action was admitted. */
    val refusal: PhoneUseRefusal?,
    /** A short reason. It never names another app. */
    val reason: String,
    /** True only when the platform really performed the action. */
    val performed: Boolean,
    /** True only when the screen after the action was checked and still shows the target. */
    val verified: Boolean,
    /** Why the check after the action failed, or null when it did not fail. */
    val verifyRefusal: PhoneUseRefusal?,
    /** What the platform really did, or null when nothing was driven. */
    val drive: PhoneUseDriveOutcome?,
    /** The request that waits for the user of this device, or null when none waits. */
    val pendingRequestId: String?,
)

/**
 * The engine of the controlled phone use of this device.
 *
 * The engine is the only place that turns a request into something the platform does, and it
 * turns nothing into anything on its own. Every request follows the same three steps:
 *
 * 1. **Observe.** The engine asks the gateway of the policy whether the session may look at the
 *    target right now, reads the windows of the screen again, and hands out a one time
 *    observation that is bound to the session, to the identity the platform resolved, to the id
 *    of the window and to the place of that window.
 * 2. **Act.** The engine takes the observation for the very session that asks, checks that the
 *    action is one of the two it drives, that the identity of the target is still the identity
 *    that was observed, that the gateway still allows the action against the screen of now and
 *    that the window is still the window that was observed. A click additionally needs an allow
 *    of the user of this device for that exact resource. Only then the driver is asked, and the
 *    answer of the driver is the answer of the action.
 * 3. **Verify.** After an action the platform really performed, the engine reads the screen
 *    again and checks that the target is still the app in front of the user. The check reports
 *    a code and never a name, so a screen that jumped to a protected surface never leaks what
 *    it shows.
 *
 * The engine drives two actions and nothing else: a scroll of the window of the target and a
 * click on one exact resource the user of this device allowed. A coordinate, a screenshot, a
 * gesture, a text, a back, a home, a permission and anything that leaves the device are refused
 * here, whatever the request says.
 */
internal class PhoneUseEngine(
    private val gateway: PhoneUsePolicyGateway,
    private val windows: PhoneUseWindowSource,
    private val resolver: PhoneUseTargetResolver,
    private val structure: PhoneUseStructureReader,
    private val driver: PhoneUseDriver,
    private val approvals: PhoneUseUserApprovalStore,
    private val observations: PhoneUseObservationStore,
    /** True while the accessibility service of this device is really bound. */
    private val serviceBound: () -> Boolean,
    /** The clock the engine reads the moment of an observation from. */
    private val clock: () -> Long = System::currentTimeMillis,
) {

    /**
     * Observes the window of a target for one session.
     *
     * Nothing is read before the gateway allowed the request, and nothing is read from a window
     * that is not the ordinary window of the resolved target.
     */
    fun observe(session: PolicySessionKey, targetPackage: String): PhoneUseObserveResult {
        if (!serviceBound()) return unavailable()
        val decision = gateway.authorize(session, PhoneUseAction.Observe, targetPackage)
        if (!decision.allowed) {
            return refused(decision.refusal ?: PhoneUseRefusal.TARGET_UNRESOLVED, decision.reason)
        }
        val identity = decision.identity ?: return refused(PhoneUseRefusal.TARGET_UNRESOLVED, "The target has no identity")
        val layers = orderedLayers()
            ?: return refused(PhoneUseRefusal.NO_WINDOW_LAYER, "Nothing is known about the windows of the screen")
        val target = targetLayer(layers, identity)
            ?: return refused(PhoneUseRefusal.TARGET_NOT_FOREGROUND, "The target is not on the screen")
        val above = aboveOf(layers, target)
        if (above.any { it.isAccessibilityOverlay || it.type != PhoneUseWindowType.INPUT_METHOD }) {
            return refused(PhoneUseRefusal.OVERLAY_PRESENT, "Another window lies over the target")
        }
        val nodes = structure.read(target.windowId, identity.packageName)
            ?: return refused(PhoneUseRefusal.WINDOW_UNKNOWN, "The window of the target could not be read")
        val observation = observations.remember(
            PhoneUseObservation(
                id = PhoneUseObservationStore.newId(),
                session = session,
                identity = identity,
                windowId = target.windowId,
                bounds = target.bounds,
                observedAtMillis = clock(),
                nodes = nodes,
            ),
        )
        return PhoneUseObserveResult(
            outcome = PhoneUseOutcome.OBSERVED,
            refusal = null,
            reason = "observed",
            observation = observation,
        )
    }

    /**
     * Acts on an observation of the very session that asks.
     *
     * The observation is taken, so it can never drive a second action. The action has to be one
     * of the two the engine drives, the identity and the window have to be the ones that were
     * observed, and the gateway has to allow the action against the screen of right now.
     */
    fun act(session: PolicySessionKey, observationId: String, action: PhoneUseAction): PhoneUseActResult {
        if (!serviceBound()) return unavailableAct()
        // The kind of the action is checked before anything is taken: an action this build does
        // not drive is refused without touching an observation, so a request can never spend an
        // observation of a session on something that is refused anyway.
        if (action !is PhoneUseAction.ScrollWindow && action !is PhoneUseAction.ClickResource) {
            return refusedAct(PhoneUseRefusal.UNSUPPORTED_ACTION, "The phone use drives a scroll and an allowed click only")
        }
        val taken = observations.take(observationId, session)
        val observation = taken.observation
            ?: return refusedAct(taken.problem?.refusal ?: PhoneUseRefusal.OBSERVATION_UNKNOWN, "The observation cannot be used")
        val identity = resolve(observation.identity.packageName)
            ?: return refusedAct(PhoneUseRefusal.TARGET_UNRESOLVED, "The target could not be resolved")
        if (identity.token != observation.identity.token) {
            return refusedAct(PhoneUseRefusal.TARGET_CHANGED, "The identity of the target is not the observed one")
        }
        val decision = gateway.authorize(session, action, identity.packageName)
        if (!decision.allowed) {
            return refusedAct(decision.refusal ?: PhoneUseRefusal.TARGET_UNRESOLVED, decision.reason)
        }
        val layers = orderedLayers()
            ?: return refusedAct(PhoneUseRefusal.NO_WINDOW_LAYER, "Nothing is known about the windows of the screen")
        val target = targetLayer(layers, identity)
            ?: return refusedAct(PhoneUseRefusal.TARGET_NOT_FOREGROUND, "The target is not on the screen")
        // An action lands on the topmost real window, so nothing at all may lie over the target.
        if (aboveOf(layers, target).isNotEmpty()) {
            return refusedAct(PhoneUseRefusal.OVERLAY_PRESENT, "Another window lies over the target")
        }
        if (target.windowId != observation.windowId || target.bounds != observation.bounds) {
            return refusedAct(PhoneUseRefusal.WINDOW_CHANGED, "The window of the target is not the observed one")
        }
        if (action is PhoneUseAction.ClickResource) {
            if (!approvals.consume(session.sessionId, identity, action.resourceId)) {
                val request = approvals.request(session.sessionId, identity, action.resourceId)
                return refusedAct(
                    PhoneUseRefusal.NOT_APPROVED_BY_USER,
                    "The user of this device did not allow this resource",
                    pendingRequestId = request?.id,
                )
            }
        }
        val drive = when (action) {
            is PhoneUseAction.ScrollWindow ->
                driver.scrollWindow(target.windowId, identity.packageName, action.forward)
            is PhoneUseAction.ClickResource ->
                driver.clickResource(target.windowId, identity.packageName, action.resourceId.trim())
            else -> PhoneUseDriveOutcome.FAILED
        }
        if (drive != PhoneUseDriveOutcome.PERFORMED) {
            // The request was admitted, but the platform did not perform it. That is never
            // reported as an action that happened.
            return PhoneUseActResult(
                outcome = PhoneUseOutcome.NOT_PERFORMED,
                refusal = null,
                reason = "the platform did not perform the action",
                performed = false,
                verified = false,
                verifyRefusal = null,
                drive = drive,
                pendingRequestId = null,
            )
        }
        val verification = verify(session, identity, target.windowId)
        return PhoneUseActResult(
            outcome = PhoneUseOutcome.PERFORMED,
            refusal = null,
            reason = if (verification.first) "performed" else "performed, but the screen after it is not the target",
            performed = true,
            verified = verification.first,
            verifyRefusal = verification.second,
            drive = drive,
            pendingRequestId = null,
        )
    }

    /**
     * Checks the screen after an action.
     *
     * The check reads the screen again, resolves the target again and asks the gateway again. It
     * answers a code and never a name, so a screen that left the target, and above all a screen
     * that jumped to a surface of the system, never leaks what it shows.
     */
    private fun verify(
        session: PolicySessionKey,
        identity: PhoneUseTargetIdentity,
        windowId: Int,
    ): Pair<Boolean, PhoneUseRefusal?> {
        val decision = gateway.authorize(session, PhoneUseAction.Observe, identity.packageName)
        if (!decision.allowed) return false to (decision.refusal ?: PhoneUseRefusal.TARGET_UNRESOLVED)
        val current = resolve(identity.packageName) ?: return false to PhoneUseRefusal.TARGET_UNRESOLVED
        if (current.token != identity.token) return false to PhoneUseRefusal.TARGET_CHANGED
        val layers = orderedLayers() ?: return false to PhoneUseRefusal.NO_WINDOW_LAYER
        val target = targetLayer(layers, identity) ?: return false to PhoneUseRefusal.TARGET_NOT_FOREGROUND
        if (aboveOf(layers, target).any { it.isAccessibilityOverlay || it.type != PhoneUseWindowType.INPUT_METHOD }) {
            return false to PhoneUseRefusal.OVERLAY_PRESENT
        }
        if (target.windowId != windowId) return false to PhoneUseRefusal.WINDOW_CHANGED
        return true to null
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
            if (ordered[index].order == ordered[index - 1].order) return null
        }
        return ordered
    }

    /**
     * The ordinary window of the target on the screen, or null when it is not there.
     *
     * A window of another kind, a window the platform did not name and a window that covers
     * nothing are not the window of a target, so nothing is read from them and nothing is driven
     * in them.
     */
    private fun targetLayer(
        layers: List<PhoneUseWindowLayer>,
        identity: PhoneUseTargetIdentity,
    ): PhoneUseWindowLayer? = layers.firstOrNull { layer ->
        layer.packageName?.trim() == identity.packageName &&
            layer.type == PhoneUseWindowType.APPLICATION &&
            !layer.isAccessibilityOverlay &&
            layer.windowId != PhoneUseWindowLayer.UNKNOWN_WINDOW_ID &&
            !layer.bounds.isEmpty
    }

    /** The windows that lie over the target, topmost first. */
    private fun aboveOf(
        layers: List<PhoneUseWindowLayer>,
        target: PhoneUseWindowLayer,
    ): List<PhoneUseWindowLayer> = layers.filter { it.order < target.order }

    /** The identity of the target, or null when the platform cannot resolve it. */
    private fun resolve(packageName: String): PhoneUseTargetIdentity? = try {
        resolver.resolve(packageName)
    } catch (failure: Exception) {
        null
    }

    private fun refused(refusal: PhoneUseRefusal, reason: String): PhoneUseObserveResult =
        PhoneUseObserveResult(PhoneUseOutcome.REFUSED, refusal, reason, null)

    private fun unavailable(): PhoneUseObserveResult =
        PhoneUseObserveResult(PhoneUseOutcome.SERVICE_UNAVAILABLE, null, "The accessibility service is not bound", null)

    private fun refusedAct(
        refusal: PhoneUseRefusal,
        reason: String,
        pendingRequestId: String? = null,
    ): PhoneUseActResult = PhoneUseActResult(
        outcome = PhoneUseOutcome.REFUSED,
        refusal = refusal,
        reason = reason,
        performed = false,
        verified = false,
        verifyRefusal = null,
        drive = null,
        pendingRequestId = pendingRequestId,
    )

    private fun unavailableAct(): PhoneUseActResult = PhoneUseActResult(
        outcome = PhoneUseOutcome.SERVICE_UNAVAILABLE,
        refusal = null,
        reason = "The accessibility service is not bound",
        performed = false,
        verified = false,
        verifyRefusal = null,
        drive = null,
        pendingRequestId = null,
    )
}
