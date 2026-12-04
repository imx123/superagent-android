package superagent.android.nativecapability

/**
 * What the notification listener of this device keeps about one notification.
 *
 * The digest is the package, the time the platform posted it and two facts about its shape.
 * The text of a notification is never kept, so a digest can be shown on the screen of this
 * device. A separate confirmed task may send the displayed package/time, never the local key.
 */
internal data class NotificationDigest(
    val packageName: String,
    val postedAtMillis: Long,
    val category: String?,
    val hasText: Boolean,
    val localKey: String? = null, // OS key, in memory only. Never sent in a task.
)

/**
 * The bounded list of the digests of the applications the user selected.
 *
 * A notification of a package that is not selected is dropped before anything is read from
 * it. The buffer never grows past its capacity and it lives in the memory of the process
 * only: nothing of it is written to the disk.
 */
internal class NotificationDigestBuffer(val capacity: Int = DEFAULT_CAPACITY) {

    init {
        require(capacity in 1..MAX_CAPACITY) { "The digest buffer is bounded" }
    }

    private val lock = Any()
    private val digests = ArrayDeque<NotificationDigest>()

    /** True when the package is one of the applications the user selected. */
    fun accepts(packageName: String, selected: Set<String>): Boolean =
        packageName.isNotBlank() && packageName in selected

    /**
     * Records one digest of a selected package.
     *
     * The result is false when the package is not selected, so the caller knows that it must
     * read nothing more from that notification.
     */
    fun offer(digest: NotificationDigest, selected: Set<String>): Boolean {
        if (!accepts(digest.packageName, selected)) return false
        synchronized(lock) {
            while (digests.size >= capacity) digests.removeFirst()
            digests.addLast(digest)
        }
        return true
    }

    /** The digests, oldest first. The copy never changes under the caller. */
    fun snapshot(): List<NotificationDigest> = synchronized(lock) { digests.toList() }

    /** Forgets every digest. */
    fun clear() {
        synchronized(lock) { digests.clear() }
    }

    companion object {
        const val DEFAULT_CAPACITY = 20
        const val MAX_CAPACITY = 100
    }
}

/** The state of the notification listener of this process. */
internal object NotificationListenerStatus {
    const val CONNECTED = "connected"
    const val DISCONNECTED = "disconnected"
    const val UNBOUND = "unbound"
    const val REVOKED = "revoked"
}
