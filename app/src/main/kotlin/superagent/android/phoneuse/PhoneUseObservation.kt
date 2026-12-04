package superagent.android.phoneuse

import java.util.UUID
import superagent.android.policy.PhoneUseBounds
import superagent.android.policy.PhoneUseRefusal
import superagent.android.policy.PhoneUseTargetIdentity
import superagent.android.policy.PolicySessionKey

/**
 * The bounded metadata of one node of the window of a target.
 *
 * The metadata is structural: the class of the node, the resource it carries, whether it can be
 * clicked or scrolled, where it lies on the screen and how many children it has. The text of a
 * node is never part of it and the content of a node is never part of it, so an observation
 * describes the shape of a window and never carries what the user of this device typed or read.
 */
internal data class PhoneUseNode(
    /** The depth of the node under the root of the window. */
    val depth: Int,
    /** The class of the node, or null when the platform names none. */
    val className: String?,
    /** The resource of the node, or null when it carries none. */
    val resourceId: String?,
    /** True when the node itself takes a click. */
    val clickable: Boolean,
    /** True when the node itself scrolls its content. */
    val scrollable: Boolean,
    /** True when the node is visible to the user right now. */
    val visible: Boolean,
    /** The bounds of the node on the screen. */
    val bounds: PhoneUseBounds,
    /** The number of the children of the node. */
    val childCount: Int,
)

/**
 * One observation of the window of a target.
 *
 * The observation is bound to everything an action needs to be sure it acts on what was seen:
 * the session that asked for it, the identity the platform resolved for the target, the id of
 * the window it was taken from and the place of that window on the screen. An action names an
 * observation, so an action can never act on a screen that was not observed by the same session.
 */
internal data class PhoneUseObservation(
    /** The one time id of the observation. */
    val id: String,
    /** The session that asked for the observation. */
    val session: PolicySessionKey,
    /** The identity the platform resolved for the target. */
    val identity: PhoneUseTargetIdentity,
    /** The id of the window the observation was taken from. */
    val windowId: Int,
    /** The place of that window on the screen when the observation was taken. */
    val bounds: PhoneUseBounds,
    /** The moment the observation was taken. */
    val observedAtMillis: Long,
    /** The bounded structure of the window. */
    val nodes: List<PhoneUseNode>,
)

/** The reason why an observation cannot be used any more. */
internal enum class PhoneUseObservationProblem(val refusal: PhoneUseRefusal) {
    /** No observation carries this id any more. */
    UNKNOWN(PhoneUseRefusal.OBSERVATION_UNKNOWN),

    /** The observation was taken too long ago. */
    EXPIRED(PhoneUseRefusal.OBSERVATION_EXPIRED),

    /** The observation belongs to another session. */
    OTHER_SESSION(PhoneUseRefusal.OBSERVATION_OTHER_SESSION),
}

/**
 * The observations that wait for an action.
 *
 * An observation is one time: taking it removes it, so the same observation can never drive two
 * actions. An observation that is too old is refused, and the store holds only a few of them, so
 * a session can never pile up observations of a screen it is not looking at any more.
 *
 * The store knows no package and no window: it only remembers what the engine handed to it.
 */
internal class PhoneUseObservationStore(
    /** The clock the store reads the moment from. */
    private val clock: () -> Long = System::currentTimeMillis,
    /** The largest age an observation may have when an action names it. */
    private val lifetimeMillis: Long = DEFAULT_LIFETIME_MILLIS,
    /** The largest number of observations that wait. */
    private val capacity: Int = DEFAULT_CAPACITY,
) {

    private val lock = Any()
    private val waiting = LinkedHashMap<String, PhoneUseObservation>()

    /** Remembers one observation and answers its id. */
    fun remember(observation: PhoneUseObservation): PhoneUseObservation {
        synchronized(lock) {
            while (waiting.size >= capacity) {
                val oldest = waiting.keys.firstOrNull() ?: break
                waiting.remove(oldest)
            }
            waiting[observation.id] = observation
        }
        return observation
    }

    /**
     * Takes one observation for one session.
     *
     * The observation is removed whatever the answer is, so an id can never be tried again.
     */
    fun take(id: String, session: PolicySessionKey): PhoneUseObservationTake {
        val observation = synchronized(lock) { waiting.remove(id.trim()) }
            ?: return PhoneUseObservationTake.refused(PhoneUseObservationProblem.UNKNOWN)
        if (observation.session != session) {
            return PhoneUseObservationTake.refused(PhoneUseObservationProblem.OTHER_SESSION)
        }
        if (clock() - observation.observedAtMillis > lifetimeMillis) {
            return PhoneUseObservationTake.refused(PhoneUseObservationProblem.EXPIRED)
        }
        return PhoneUseObservationTake.taken(observation)
    }

    /** Forgets every observation, for example when the platform unbound the service. */
    fun clear() {
        synchronized(lock) { waiting.clear() }
    }

    /** The number of the observations that wait right now. */
    fun size(): Int = synchronized(lock) { waiting.size }

    companion object {
        /** The largest age of an observation. A screen that old is not the screen of now. */
        const val DEFAULT_LIFETIME_MILLIS = 30_000L

        /** The largest number of observations that wait. */
        const val DEFAULT_CAPACITY = 8

        /** A fresh id of an observation. */
        fun newId(): String = UUID.randomUUID().toString()
    }
}

/** The answer of the store of the observations to one request of an action. */
internal data class PhoneUseObservationTake(
    /** The observation, or null when it cannot be used. */
    val observation: PhoneUseObservation?,
    /** Why the observation cannot be used, or null when it can. */
    val problem: PhoneUseObservationProblem?,
) {
    companion object {
        /** The observation was taken for this session. */
        fun taken(observation: PhoneUseObservation): PhoneUseObservationTake =
            PhoneUseObservationTake(observation, null)

        /** The observation cannot be used. */
        fun refused(problem: PhoneUseObservationProblem): PhoneUseObservationTake =
            PhoneUseObservationTake(null, problem)
    }
}
