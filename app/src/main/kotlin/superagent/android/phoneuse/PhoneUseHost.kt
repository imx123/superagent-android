package superagent.android.phoneuse

import android.content.Context
import superagent.android.policy.AndroidAccessibilityWindowSource
import superagent.android.policy.AndroidPhoneUseScreenState
import superagent.android.policy.AndroidPhoneUseTargetResolver
import superagent.android.policy.PhoneUsePolicyGateway
import superagent.android.policy.PolicyCapability
import superagent.android.policy.PolicyGate
import superagent.android.policy.PolicySessionKey

/** What the trusted screen shows about the phone use of this device. */
internal data class PhoneUseHostStatus(
    /** True when the node installed a policy gate for the phone use. */
    val installed: Boolean,
    /** True while the accessibility service of this device is really bound. */
    val serviceBound: Boolean,
    /** The last real outcome of the engine, or a word that says that nothing ran yet. */
    val lastOutcome: String,
    /** The number of the clicks that wait for the user of this device. */
    val pendingRequests: Int,
    /** The number of the clicks the user of this device allowed. */
    val allowedClicks: Int,
    /** The number of the observations that wait for an action. */
    val waitingObservations: Int,
)

/**
 * The one place that builds the engine of the phone use of this process.
 *
 * The host holds a read only gate of the policy of the account scope, the package of this app
 * and the two stores that live in the memory of this process. It holds no writer of the policy,
 * no credential and no session: a session is named by the caller every time, and the policy is
 * read again for every request.
 *
 * The engine exists only while the accessibility service is really bound. The platform unbinds
 * the service when the user of this device turns it off, and the host then forgets every
 * observation and every allow of the user, so a service that is turned on again starts from
 * nothing. A request that arrives while no service is bound is refused, and it is never turned
 * into a result that looks like a real action.
 */
internal object PhoneUseHost {

    /** The allows of the user of this device. Only the trusted screen writes them. */
    private val approvals = PhoneUseUserApprovalStore()

    /** The observations that wait for an action. */
    private val observations = PhoneUseObservationStore()

    /** The read only gate of the policy of the account scope, or null when none was installed. */
    @Volatile
    private var gate: PolicyGate? = null

    /** The package of this app. */
    @Volatile
    private var ownPackage: String = ""

    /** The application context of this process, or null when nothing was installed. */
    @Volatile
    private var context: Context? = null

    /** The last real outcome of the engine. */
    @Volatile
    private var lastOutcome: String = "nothing ran yet"

    /**
     * Installs the gate of the policy of one account scope.
     *
     * The gate is read only. Installing it grants nothing: a session still needs an explicit
     * allow of the policy for the tools of the phone use and for the identity of every target.
     */
    fun install(context: Context, gate: PolicyGate, ownPackage: String) {
        this.context = context.applicationContext
        this.gate = gate
        this.ownPackage = ownPackage
    }

    /** Forgets the gate, for example when the node of this device stops. */
    fun uninstall() {
        gate = null
        observations.clear()
        approvals.clear()
    }

    /**
     * Called when the platform bound or unbound the accessibility service.
     *
     * Every observation and every allow of the user of this device is dropped, so nothing that
     * was true for the service that was turned off is true for the service that is turned on.
     */
    fun onServiceChanged() {
        observations.clear()
        approvals.clear()
        lastOutcome = if (PhoneUseServiceHolder.isBound) "service bound" else "service unbound"
    }

    /** True when a policy gate of an account scope is installed for the phone use. */
    val isInstalled: Boolean get() = gate != null && context != null

    /** The engine of the phone use, or null when no request may be made right now. */
    fun engine(): PhoneUseEngine? {
        val service = PhoneUseServiceHolder.bound() ?: return null
        val policy = gate ?: return null
        val app = context ?: return null
        val io = PhoneUseAccessibilityIo(service)
        val resolver = AndroidPhoneUseTargetResolver(app)
        val source = AndroidAccessibilityWindowSource { service.defaultDisplayWindows() }
        return PhoneUseEngine(
            gateway = PhoneUsePolicyGateway(
                gate = policy,
                resolver = resolver,
                screen = AndroidPhoneUseScreenState(app),
                windows = source,
                ownPackage = ownPackage,
            ),
            windows = source,
            resolver = resolver,
            structure = io,
            driver = io,
            approvals = approvals,
            observations = observations,
            serviceBound = { gate === policy && PhoneUseServiceHolder.bound() === service },
        )
    }

    /**
     * True when the policy of this device allows one tool of the phone use for one canonical
     * session.
     *
     * The session has to be a session of the control plane: a local task of this device has no
     * canonical id and never reaches this check. The blanket of the session and the scope of the
     * tool are both read, and a store that cannot be read refuses.
     */
    fun toolAllowed(sessionId: String, qualifiedTool: String): Boolean {
        val policy = gate ?: return false
        val session = PolicySessionKey.canonicalOrNull(sessionId) ?: return false
        return try {
            policy.decide(session, PolicyCapability.SESSION).allowed &&
                policy.decide(session, PolicyCapability.TOOL, qualifiedTool).allowed
        } catch (failure: Exception) {
            false
        }
    }

    /** The store of the allows of the user of this device. Only the trusted screen writes it. */
    fun approvals(): PhoneUseUserApprovalStore = approvals

    /** Remembers the last real outcome, so the trusted screen can show what really happened. */
    fun record(outcome: String) {
        lastOutcome = outcome
    }

    /** What the trusted screen shows about the phone use of this device. */
    fun status(): PhoneUseHostStatus = PhoneUseHostStatus(
        installed = gate != null,
        serviceBound = PhoneUseServiceHolder.isBound,
        lastOutcome = lastOutcome,
        pendingRequests = approvals.pending().size,
        allowedClicks = approvals.allowed().size,
        waitingObservations = observations.size(),
    )
}
