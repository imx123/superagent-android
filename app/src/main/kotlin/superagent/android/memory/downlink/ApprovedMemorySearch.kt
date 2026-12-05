package superagent.android.memory.downlink

import android.content.Context

/**
 * The read only search of the approved memories of one account.
 *
 * **The search is local and it is bounded.** It reads the cache of the account of this
 * device and nothing else: the queue of the control plane, the proposals that wait for
 * their review and the facts of another account are not on this device and cannot be read
 * through this door.
 *
 * **The scopes are named by the caller.** A reader says which scopes it may see before it
 * reads anything, so a reader never reads a scope it did not ask for and a record of
 * another scope is not even counted. The daily work of this device asks for the facts of
 * the user and for the facts of this device; a fact of another project belongs to the
 * control plane, and the control plane decides which projects a task of the control plane
 * may read.
 *
 * **The candidates never reach this index.** The index is built from the committed view of
 * the approved memories, and the committed view holds nothing but the memories the control
 * plane confirmed. A proposal that waits for its review is in no view and in no index.
 */
internal class ApprovedMemorySearch(private val store: ApprovedMemoryCache) {
    val partitionKey: String get() = store.partitionKey

    companion object {
        /** The number of records one search returns at most. */
        const val DEFAULT_LIMIT = 20

        /** The largest number of records one search may return. */
        const val MAX_LIMIT = 50

        /**
         * Opens the cache of one account of one control plane.
         *
         * The cache lives in the private directory of the app and outside of the backup, and
         * it is named by the verified control plane, node and installation identity,
         * so accounts and installation epochs never share a cache.
         */
        fun open(context: Context, account: ApprovedMemoryAccount): ApprovedMemorySearch =
            ApprovedMemorySearch(ApprovedMemorySqliteCache.open(context.applicationContext, account))
    }

    /**
     * Searches the cache of the account and returns the records the reader may read.
     *
     * The result is short: a hit carries the identity of the memory, its scope and an
     * excerpt of its text, so a result never carries the whole account into a log or into
     * the context of a model.
     */
    fun search(
        query: String,
        access: ApprovedMemoryAccess,
        limit: Int = DEFAULT_LIMIT,
    ): List<ApprovedMemoryHit> {
        val bound = limit.coerceIn(0, MAX_LIMIT)
        if (bound == 0) return emptyList()
        return store.search(query, access, bound)
    }

    /** The number of records the cache holds. */
    fun size(): Int = store.count()

    /** The version of the view the cache holds. */
    fun snapshot(): String = store.view().snapshot

}
