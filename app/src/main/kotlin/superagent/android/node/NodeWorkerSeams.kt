package superagent.android.node

import superagent.android.worker.AndroidWorkerStopped

/**
 * The seams between the node and the worker runtime.
 *
 * The runtime owns the sessions of the control plane, so only it knows the binding of a session
 * and the permission of a session. The node needs both for two commands of the control plane:
 * the archive of a session whose stop is already durable, and the narrowing of the permission of
 * a session.
 *
 * Both seams are narrow on purpose. They read the state of a session and they narrow a
 * permission. They never change a setting of the device, never touch a local task, never lift a
 * durable local revoke and never unlock a tool.
 *
 * Both seams are optional. The node works without them: it keeps what it really did in the
 * memory of the run, and it refuses the command it cannot prove. The runtime may offer the
 * seams later, and the node picks them up by their shape, so no wiring changes when it does.
 */
internal interface NodeWorkerArchiveBridge {

    /**
     * The binding of a session whose stop is already durable.
     *
     * The result is null when the runtime does not know the session or when the stop of the
     * session is not durable yet. The node asks for the binding only after the runtime told it
     * that the session is already stopped, so a session that runs is never touched.
     *
     * The binding names the ticket, the assignment and the generations of the session, so it is
     * the only thing a receipt of the control plane can be built from.
     */
    fun stoppedBindingOf(sessionId: String): AndroidWorkerStopped?
}

/**
 * The seam between the node and the worker runtime for the permission of a session.
 *
 * The permission of a session is the authority the control plane gave it when the session was
 * created. The remote policy may narrow it and never widen it, so the seam only ever narrows.
 */
internal interface NodeWorkerPermissionBridge {

    /**
     * The permission of the session, or null when the runtime does not know the session.
     *
     * The permission is the mode of the session as the runtime knows it, so it is the mode every
     * later narrowing is measured against.
     */
    fun permissionOf(sessionId: String): String?

    /**
     * Applies the permission to the session.
     *
     * The result is true when the runtime took the permission. The runtime may narrow the
     * permission of the session and nothing else: it may not widen it, it may not lift a durable
     * local revoke, it may not change a setting of the user and it may not unlock a tool. The
     * internal operations of a turn, the read of the schema of a tool and the end of the turn,
     * stay allowed in every mode.
     */
    fun applyPermission(sessionId: String, permission: String): Boolean
}

/**
 * Finds the archive bridge of a worker, when the worker offers one.
 *
 * The bridge is found by its shape, so the runtime may grow it without a change of the wiring of
 * the node. A worker that offers no bridge leaves the archive of a session whose stop is already
 * durable to the memory of the run.
 */
internal fun archiveBridgeOf(candidate: Any?): NodeWorkerArchiveBridge? =
    candidate as? NodeWorkerArchiveBridge

/**
 * Finds the permission bridge of a worker, when the worker offers one.
 *
 * The bridge is found by its shape, so the runtime may grow it without a change of the wiring of
 * the node. A worker that offers no bridge leaves the permission of a session to the memory of
 * the run.
 */
internal fun permissionBridgeOf(candidate: Any?): NodeWorkerPermissionBridge? =
    candidate as? NodeWorkerPermissionBridge
