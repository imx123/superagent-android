
package superagent.android.policy

import java.util.concurrent.CopyOnWriteArrayList

/** Notifies the owning Android node after a trusted local revoke has reached disk. */
internal object PolicyRestrictionEvents {
    private data class Watcher(val scopeDigest: String, val interrupt: (String) -> Unit)
    private val watchers = CopyOnWriteArrayList<Watcher>()

    fun observe(scope: PolicyAppScope, interrupt: (String) -> Unit): AutoCloseable {
        val watcher = Watcher(scope.digest, interrupt)
        watchers += watcher
        return AutoCloseable { watchers -= watcher }
    }

    fun publish(change: PolicyChange) {
        if (change.namespace != PolicySessionNamespace.CANONICAL || change.effect != PolicyEffect.DENY ||
            (change.origin != PolicyChange.ORIGIN_TRUSTED_UI && change.origin != PolicyChange.ORIGIN_TRUSTED_EXACT_REVOKE)
        ) return
        for (watcher in watchers) {
            if (watcher.scopeDigest == change.scopeDigest) runCatching { watcher.interrupt(change.sessionId) }
        }
    }
}
