package superagent.android.phoneuse

import java.util.UUID
import superagent.android.policy.PhoneUseTargetIdentity

internal data class PhoneUsePendingRequest(
    val id: String,
    val sessionId: String,
    val target: PhoneUseTargetIdentity,
    val resourceId: String,
    val requestedAtMillis: Long,
) {
    val packageName: String get() = target.packageName
}

/** In-memory user confirmation for a single click in one canonical session and app installation. */
internal class PhoneUseUserApprovalStore(
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val pending = LinkedHashMap<String, PhoneUsePendingRequest>()
    private val approved = LinkedHashMap<String, PhoneUsePendingRequest>()

    fun request(sessionId: String, target: PhoneUseTargetIdentity, resourceId: String): PhoneUsePendingRequest? =
        synchronized(lock) {
            discardExpired()
            if (sessionId.isBlank() || resourceId.length > 256 || !resourceId.startsWith(target.packageName + ":id/") ||
                resourceId.endsWith('/')
            ) return@synchronized null
            pending.values.firstOrNull { it.matches(sessionId, target, resourceId) }?.let { return@synchronized it }
            val request = PhoneUsePendingRequest(UUID.randomUUID().toString(), sessionId, target, resourceId, clock())
            if (pending.size >= MAX_REQUESTS) pending.remove(pending.keys.first())
            pending[request.id] = request
            request
        }

    /** Only the trusted screen can confirm. A stale entry grants nothing. */
    fun answer(id: String, approved: Boolean): Boolean = synchronized(lock) {
        discardExpired()
        val request = pending.remove(id) ?: return@synchronized false
        if (approved) {
            if (this.approved.size >= MAX_REQUESTS) this.approved.remove(this.approved.keys.first())
            this.approved[id] = request
        }
        true
    }

    fun consume(sessionId: String, target: PhoneUseTargetIdentity, resourceId: String): Boolean = synchronized(lock) {
        discardExpired()
        val entry = approved.values.firstOrNull { it.matches(sessionId, target, resourceId) } ?: return@synchronized false
        approved.remove(entry.id)
        true
    }

    fun withdraw(id: String): Boolean = synchronized(lock) { approved.remove(id) != null }

    fun pending(): List<PhoneUsePendingRequest> = synchronized(lock) {
        discardExpired()
        pending.values.toList()
    }

    fun allowed(): List<PhoneUsePendingRequest> = synchronized(lock) {
        discardExpired()
        approved.values.toList()
    }

    fun clear() = synchronized(lock) {
        pending.clear()
        approved.clear()
    }

    private fun discardExpired() {
        val now = clock()
        pending.values.removeAll { now - it.requestedAtMillis !in 0..VALID_MILLIS }
        approved.values.removeAll { now - it.requestedAtMillis !in 0..VALID_MILLIS }
    }

    private fun PhoneUsePendingRequest.matches(sessionId: String, target: PhoneUseTargetIdentity, resourceId: String): Boolean =
        this.sessionId == sessionId && this.target == target && this.resourceId == resourceId

    private companion object {
        const val MAX_REQUESTS = 16
        const val VALID_MILLIS = 120_000L
    }
}
