package superagent.android.policy

import android.content.Context

/**
 * The bridge between the local tasks of this device and the policy store.
 *
 * The bridge holds the read only gate and the privileged writer of the local scope. The
 * writer is used by the trusted code of the user, which is the local task controller of this
 * device, and the gate is used by the runtime of a local task, which may only read.
 *
 * The bridge never mixes the namespaces. A local task is decided in the local namespace, so
 * the grant of a local task is never read for a canonical session and the revoke of a
 * canonical session never reaches a local task.
 */
internal class PolicyLocalBridge(
    /** The read only gate of the local scope. */
    val gate: PolicyGate,
    /** The privileged writer of the local scope. */
    private val writer: PolicyWriter,
) {

    /**
     * Grants or revokes the tool of one local task.
     *
     * The change is about the qualified name of the tool, so the grant of one tool is never
     * read for another tool of the same task.
     */
    fun setToolGrant(sessionId: String, qualifiedTool: String, granted: Boolean): PolicyWriteResult {
        val session = PolicySessionKey.localOrNull(sessionId)
            ?: return PolicyWriteResult.Refused(PolicyWriteRefusal.SUBJECT_REFUSED)
        return writer.record(
            PolicyChangeRequest(
                session = session,
                capability = PolicyCapability.LOCAL_TOOL,
                subject = qualifiedTool,
                effect = if (granted) PolicyEffect.ALLOW else PolicyEffect.DENY,
                authority = PolicyAuthority.LOCAL,
                note = "",
            ),
        )
    }

    /**
     * True when the tool of the local task may run.
     *
     * The answer comes from the gate, so it is the truth of the store and not the truth of a
     * variable of the process. A task that was never granted is denied.
     */
    fun isToolGranted(sessionId: String, qualifiedTool: String): Boolean {
        val session = PolicySessionKey.localOrNull(sessionId) ?: return false
        return gate.decide(session, PolicyCapability.LOCAL_TOOL, qualifiedTool).allowed
    }

    companion object {
        fun open(context: Context): PolicyLocalBridge {
            val store = PolicyStore.open(context, PolicyAppScope.local())
            return PolicyLocalBridge(store, store.operatorWriter())
        }

        /**
         * A bridge that lives in the memory of the process.
         *
         * The bridge is used where a durable store is not wanted, for example in the checks of
         * the local tasks. The scope of the local tasks is the scope of this device, so the
         * grant of a local task is never read for an account.
         */
        fun inMemory(): PolicyLocalBridge {
            val store = PolicyStore.inMemory(PolicyAppScope.local())
            return PolicyLocalBridge(store, store.operatorWriter())
        }
    }
}
