package superagent.android.nativecapability

import java.util.concurrent.atomic.AtomicBoolean
import superagent.android.local.LocalSessionId
import superagent.android.local.LocalTaskController

/** Consumes the user's opt-in once and binds it to the one running local session. */
internal object LocalDeviceToolSwitch {
    private val lock = Any()
    private var next = false
    private var active: AtomicBoolean? = null
    private var controller: LocalTaskController? = null
    private var sessionId: LocalSessionId? = null

    val enabled: Boolean get() = synchronized(lock) { next }
    val attached: Boolean get() = synchronized(lock) { active?.get() == true }

    fun setEnabled(value: Boolean) {
        synchronized(lock) { next = value }
    }

    fun takeNext(): AtomicBoolean? = synchronized(lock) {
        if (!next) return@synchronized null
        next = false
        AtomicBoolean(true).also { active = it }
    }

    fun attach(owner: LocalTaskController, session: LocalSessionId, permit: AtomicBoolean): Boolean = synchronized(lock) {
        if (active !== permit || !permit.get()) return@synchronized false
        owner.grant(session)
        controller = owner
        sessionId = session
        true
    }

    fun end(permit: AtomicBoolean) {
        synchronized(lock) {
            if (active !== permit) return
            permit.set(false)
            revokeBound()
            active = null
        }
    }

    fun revoke() {
        synchronized(lock) {
            next = false
            active?.set(false)
            revokeBound()
        }
    }

    private fun revokeBound() {
        val owner = controller
        val session = sessionId
        controller = null
        sessionId = null
        if (owner != null && session != null) runCatching { owner.revoke(session) }
    }
}
