package superagent.android.permission

import java.util.concurrent.atomic.AtomicLong
import superagent.android.worker.AndroidWorkerRuntime

/**
 * The work of this device that a permission of the control plane reaches.
 *
 * The bridge only touches a session of the control plane that this device really runs, so a
 * permission of another session never stops the work of this one. The interruption ends the
 * turn that runs right now; it never stops the session itself, because the session of the
 * control plane is stopped by the control plane and by nothing else.
 *
 * Every interruption carries a key of its own, so a permission that is taken away twice
 * interrupts the turn that runs right now both times and the second interruption is not
 * swallowed as a repetition of the first one.
 */
internal class AndroidWorkerPermissionSyncBridge(
    private val runtime: AndroidWorkerRuntime,
) : PermissionSyncWorker {

    /** The number of the interruptions of this bridge. */
    private val interruptions = AtomicLong(0L)

    override fun owns(sessionId: String): Boolean =
        runCatching { runtime.inspectSession(sessionId).found }.getOrDefault(false)

    override fun interrupt(sessionId: String): Boolean = runCatching {
        val key = "permission-sync:$sessionId:${interruptions.incrementAndGet()}"
        runtime.interruptSession(sessionId, null, key).ok
    }.getOrDefault(false)
}
