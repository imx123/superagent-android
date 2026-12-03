package superagent.android.memory.downlink

/** The last complete view confirmed by the control plane. */
internal data class ApprovedMemoryView(val snapshot: String, val records: List<ApprovedMemoryRecord>)

/** Storage shared by the sync writer and the local read-only search. */
internal interface ApprovedMemoryCache {
    val partitionKey: String
    fun view(): ApprovedMemoryView
    fun records(): List<ApprovedMemoryRecord> = view().records
    fun count(): Int = records().size
    fun claim(): String
    fun release(token: String)
    fun commit(snapshot: String, records: List<ApprovedMemoryRecord>, token: String): Boolean
    fun search(query: String, access: ApprovedMemoryAccess, limit: Int): List<ApprovedMemoryHit>
}

internal class ApprovedMemoryStoreException(message: String, cause: Throwable? = null) :
    IllegalStateException(message, cause)
