package superagent.android.memory.downlink

/**
 * The control plane of a test.
 *
 * The fake holds the memories one device may read and answers the downlink out of them,
 * without a network and without the Android SDK, so the round of the sync can be driven
 * against a control plane that behaves like the real one.
 *
 * **The rules of the real control plane are the rules of the fake.** The manifest is
 * ordered by the memory id in the order of its bytes, every page is bounded, the cursor of
 * a page names the last entry of the page before it, the version of the view is checked
 * against the version of the round, and the bodies are answered whole or not at all.
 */
internal class FakeApprovedMemoryTransport : ApprovedMemoryTransport {

    /** The memories the control plane holds. */
    private val memories = LinkedHashMap<String, ApprovedMemoryRecord>()

    /** The version of the view the control plane answers with. */
    var snapshot: String = "snapshot-one"

    /** The number of entries one page of the manifest carries at most. */
    var pageSize: Int = ApprovedMemoryWire.MAX_PAGE_ENTRIES

    /** The number of the call of the manifest that fails, counted from one. */
    var failingManifestPage: Int? = null

    /** True when the next call of the bodies answers that the view changed. */
    var changeTheViewOnTheNextBodyCall: Boolean = false

    /** The answer of the manifest, when the test wants to answer something of its own. */
    var manifestAnswer: ((String?, String?) -> ApprovedMemoryAnswer<ApprovedMemoryManifestPage>)? = null

    /** The answer of the bodies, when the test wants to answer something of its own. */
    var bodyAnswer: ((List<String>) -> ApprovedMemoryAnswer<ApprovedMemoryBodyBatch>)? = null

    /** The number of the calls of the manifest. */
    var manifestCalls: Int = 0

    /** The number of the calls of the bodies. */
    var bodyCalls: Int = 0

    /** The ids of the last call of the bodies. */
    var lastAskedIds: List<String> = emptyList()

    /** True when the calls were cancelled. */
    var cancelled: Boolean = false

    /** Puts one memory into the control plane. */
    fun put(
        memoryId: String,
        content: String,
        scopeType: ApprovedMemoryScopeType,
        scopeId: String,
    ) {
        val fingerprint = ApprovedMemoryDigest.fingerprintOf(content, scopeType, scopeId)
        memories[memoryId] = ApprovedMemoryRecord(memoryId, fingerprint, scopeType, scopeId, content)
    }

    /** Takes one memory away from the control plane. */
    fun remove(memoryId: String) {
        memories.remove(memoryId)
    }

    /** Takes every memory away from the control plane. */
    fun clear() {
        memories.clear()
    }

    /** The number of the memories the control plane holds. */
    fun size(): Int = memories.size

    /** The fingerprint the control plane holds for one memory. */
    fun fingerprintOf(memoryId: String): String = memories[memoryId]?.fingerprint ?: ""

    override fun manifest(
        nodeId: String,
        snapshot: String?,
        after: String?,
    ): ApprovedMemoryAnswer<ApprovedMemoryManifestPage> {
        manifestCalls += 1
        manifestAnswer?.let { answer -> return answer(snapshot, after) }
        if (failingManifestPage != null && manifestCalls == failingManifestPage) {
            return ApprovedMemoryAnswer.Unreachable
        }
        if (snapshot != null && snapshot != this.snapshot) {
            return ApprovedMemoryAnswer.SnapshotChanged
        }
        val orderedRecords = ordered()
        val start = when {
            after == null -> 0
            orderedRecords.none { it.memoryId == after } -> return ApprovedMemoryAnswer.Refused("invalid_request")
            else -> orderedRecords.indexOfFirst { ApprovedMemoryWire.compareIds(it.memoryId, after) > 0 }
        }
        val page = orderedRecords.drop(start).take(pageSize)
        val more = orderedRecords.size > start + page.size
        val entries = page.map {
            ApprovedMemoryManifestEntry(it.memoryId, it.fingerprint, it.scopeType, it.scopeId)
        }
        return ApprovedMemoryAnswer.Ok(
            ApprovedMemoryManifestPage(
                snapshot = this.snapshot,
                entries = entries,
                nextAfter = if (more) entries.lastOrNull()?.memoryId else null,
            ),
        )
    }

    override fun bodies(
        nodeId: String,
        snapshot: String,
        memoryIds: List<String>,
    ): ApprovedMemoryAnswer<ApprovedMemoryBodyBatch> {
        if (memoryIds.isNotEmpty()) bodyCalls += 1
        lastAskedIds = memoryIds.toList()
        if (changeTheViewOnTheNextBodyCall) {
            changeTheViewOnTheNextBodyCall = false
            return ApprovedMemoryAnswer.SnapshotChanged
        }
        bodyAnswer?.let { answer -> return answer(memoryIds) }
        if (snapshot != this.snapshot) return ApprovedMemoryAnswer.SnapshotChanged
        val wanted = memoryIds.toSet()
        val records = ordered().filter { it.memoryId in wanted }
        if (records.size != wanted.size) {
            // A body that is not there is refused like any other body of another scope.
            return ApprovedMemoryAnswer.Refused("memory_not_found")
        }
        return ApprovedMemoryAnswer.Ok(
            ApprovedMemoryBodyBatch(
                snapshot = snapshot,
                records = records.map {
                    ApprovedMemoryBodyRecord(it.memoryId, it.fingerprint, it.scopeType, it.scopeId, it.content)
                },
            ),
        )
    }

    override fun cancel() {
        cancelled = true
    }

    /** The memories of the control plane, in the order of the control plane. */
    private fun ordered(): List<ApprovedMemoryRecord> = memories.values.sortedWith { left, right ->
        ApprovedMemoryWire.compareIds(left.memoryId, right.memoryId)
    }
}
