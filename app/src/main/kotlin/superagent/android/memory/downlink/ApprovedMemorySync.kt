package superagent.android.memory.downlink

import android.content.Context
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import superagent.android.node.NodeConnectionConfig

/**
 * The result of one round of the downlink.
 *
 * The result says what happened and nothing else. It never carries the text of a memory, an
 * endpoint or a secret, so it may be shown to a program and written into a log.
 */
internal data class ApprovedMemorySyncResult(
    /** True when the round committed a whole view. */
    val ok: Boolean,
    /** The stable code of the outcome. It is empty when the round succeeded. */
    val code: String,
    /** The version of the view the round was read under. */
    val snapshot: String,
    /** The number of records the local cache holds. */
    val records: Int,
    /** The number of bodies the round had to read. */
    val downloaded: Int,
    /** The number of records the round took away. */
    val removed: Int,
) {
    companion object {
        /** The result of a round that did not commit a view. */
        fun failed(code: String, records: Int): ApprovedMemorySyncResult =
            ApprovedMemorySyncResult(false, code, "", records, 0, 0)
    }
}

/**
 * The downlink of the approved memories of one account of one control plane.
 *
 * **The downlink pulls, it never pushes.** The device asks for the whole list of the
 * memories it may read, compares that list with what it holds and asks for the bodies it
 * does not have yet or whose fingerprint changed. The control plane is the only authority of
 * that list: the device never decides on its own which memory it may keep.
 *
 * **A round is whole or it is nothing.** The list of the control plane is read page by
 * page under one version of the view, the bodies are read under that very version, and the
 * new view is written to the disk in one step. A round that breaks halfway leaves the last
 * whole view of the cache exactly as it was: there is no half written view, no record that
 * waits for its body, and no marker that says "this is complete" while it is not. The next
 * round therefore starts from the truth of the disk and never believes a state that an
 * interrupted round left behind.
 *
 * **One partition has one writer.** The client takes the partition of its account before it
 * writes anything, and the store refuses the write of a client whose partition was taken
 * over, so an older process never writes its older view over the newer one.
 *
 * **The downlink is bounded.** The polling waits between two rounds, every call may be
 * cancelled, and a round that cannot finish simply fails and keeps the cache as it is.
 */
internal class ApprovedMemorySync(
    /** The node this device is. */
    private val nodeId: String,
    /** The local cache of the account of this device. */
    private val store: ApprovedMemoryCache,
    /** The way to the control plane. */
    private val transport: ApprovedMemoryTransport,
    /** The time between two rounds of the background polling, in milliseconds. */
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
) : AutoCloseable {

    companion object {
        /** The number of times a round starts again after the view of the control plane changed. */
        const val MAX_ATTEMPTS = 3

        /** The number of pages of the manifest one round reads at most. */
        const val MAX_MANIFEST_PAGES = 64

        /** The number of bodies one batch asks for at most. */
        const val MAX_BODY_BATCH = ApprovedMemoryWire.MAX_BODY_RECORDS

        /** The time between two rounds of the background polling, in milliseconds. */
        const val POLL_INTERVAL_MS = 15 * 60 * 1000L

        /** The code of a round that could not reach the control plane. */
        const val CODE_UNREACHABLE = "unreachable"

        /** The code of an answer the client cannot read. */
        const val CODE_PROTOCOL = "protocol-error"

        /** The code of a round that was stopped. */
        const val CODE_CLOSED = "closed"

        /** The code of a round that found another writer of the partition. */
        const val CODE_BUSY = "busy"

        /** The code of a round whose partition was taken over by a newer writer. */
        const val CODE_SUPERSEDED = "superseded"

        /** The code of a round that could not write the cache. */
        const val CODE_STORE = "store-error"

        /** The code of a round that gave up because the view kept changing. */
        const val CODE_SNAPSHOT_CHANGED = "snapshot-changed"

        /**
         * Opens the downlink of one node.
         *
         * The client of the node and the trust of the node are used, so the downlink leaves
         * the device the same way the commands of the node do and reaches the same
         * deployment. The credential of the node is the only secret it holds.
         */
        fun open(context: Context, config: NodeConnectionConfig): ApprovedMemorySync {
            val account = requireNotNull(ApprovedMemoryAccount.current(context)) { "No verified memory account" }
            require(account.matches(config)) { "Memory account changed" }
            val store = ApprovedMemorySqliteCache.open(context.applicationContext, account)
            return ApprovedMemorySync(config.nodeId, store, OkHttpApprovedMemoryTransport(config))
        }
    }

    /** The lock of the client. */
    private val lock = Any()
    val partitionKey: String get() = store.partitionKey

    /** The lock of the round. Only one round runs at a time. */
    private val roundLock = Any()

    /** The number of this client, so the partition of the account has one writer. */
    private val owner: Long = ApprovedMemoryRuntime.nextOwner()

    /** True when this client holds the partition of the account. */
    private val owns: Boolean = ApprovedMemoryRuntime.claim(store.partitionKey, owner)

    /** The token of the writer of the partition, when this client holds it. */
    private val token: String? = if (owns) {
        try {
            store.claim()
        } catch (failure: RuntimeException) {
            ApprovedMemoryRuntime.release(store.partitionKey, owner)
            throw failure
        }
    } else {
        null
    }

    /** The thread of the background polling. */
    private var scheduler: ScheduledExecutorService? = null

    /** True once the client was closed. */
    @Volatile
    private var closed: Boolean = false

    // ------------------------------------------------------------------ round

    /**
     * Reads the manifest of the control plane once and reconciles the cache with it.
     *
     * The round runs on the thread of the caller, so a caller that wants to know what
     * happened waits for the answer. The background polling and the screen of the user call
     * the very same round, and only one of them runs at a time.
     */
    fun syncNow(): ApprovedMemorySyncResult = synchronized(roundLock) {
        if (closed) return ApprovedMemorySyncResult.failed(CODE_CLOSED, store.count())
        if (!owns) return ApprovedMemorySyncResult.failed(CODE_BUSY, store.count())
        val held = store.count()
        publish(ApprovedMemoryPhase.SYNCING, "", held)
        var attempt = 0
        while (attempt < MAX_ATTEMPTS) {
            attempt += 1
            when (val outcome = reconcile()) {
                is Attempt.Committed -> {
                    publish(ApprovedMemoryPhase.IDLE, "", outcome.records, System.currentTimeMillis())
                    return ApprovedMemorySyncResult(
                        ok = true,
                        code = "",
                        snapshot = outcome.snapshot,
                        records = outcome.records,
                        downloaded = outcome.downloaded,
                        removed = outcome.removed,
                    )
                }
                is Attempt.Changed -> continue
                is Attempt.Failed -> {
                    if (outcome.code == OkHttpApprovedMemoryTransport.CODE_UNAUTHORIZED) {
                        // An authenticated refusal is not an outage. Invalidate the committed
                        // view so that a restart cannot expose the revoked account offline.
                        publish(ApprovedMemoryPhase.BLOCKED, outcome.code, 0)
                        val invalidated = token?.let { writer ->
                            runCatching { store.commit("", emptyList(), writer) }.getOrDefault(false)
                        } ?: false
                        return ApprovedMemorySyncResult.failed(outcome.code, if (invalidated) 0 else held)
                    }
                    publish(ApprovedMemoryPhase.FAILED, outcome.code, held)
                    return ApprovedMemorySyncResult.failed(outcome.code, held)
                }
            }
        }
        publish(ApprovedMemoryPhase.FAILED, CODE_SNAPSHOT_CHANGED, held)
        ApprovedMemorySyncResult.failed(CODE_SNAPSHOT_CHANGED, held)
    }

    /**
     * Reconciles the cache with the manifest of the control plane, once.
     *
     * The local view is read first, so the bodies that are already there and whose
     * fingerprint did not change are not asked for again. A record the control plane took
     * away is not written, so it is gone from the cache and from the index with the very
     * same step that writes the new view.
     */
    private fun reconcile(): Attempt {
        val local = store.view()
        val cached = local.records.associateBy { it.memoryId }
        val manifest = when (val step = readManifest()) {
            is ManifestStep.Whole -> step
            is ManifestStep.Changed -> return Attempt.Changed
            is ManifestStep.Failed -> return Attempt.Failed(step.code)
        }
        val wanted = ArrayList<ApprovedMemoryManifestEntry>()
        for (entry in manifest.entries) {
            val held = cached[entry.memoryId]
            val unchanged = held != null &&
                held.scopeType == entry.scopeType && held.scopeId == entry.scopeId &&
                held.fingerprint.equals(entry.fingerprint, ignoreCase = true) &&
                ApprovedMemoryDigest.matches(held.content, entry.fingerprint, entry.scopeType, entry.scopeId)
            if (!unchanged) {
                // The record is missing, its fingerprint changed, or the local copy does not
                // match its own fingerprint any more: the body is asked for again.
                wanted += entry
            }
        }
        val bodies = when (val step = readBodies(manifest.snapshot, wanted)) {
            is BodiesStep.Whole -> step.records
            is BodiesStep.Changed -> return Attempt.Changed
            is BodiesStep.Failed -> return Attempt.Failed(step.code)
        }
        val records = ArrayList<ApprovedMemoryRecord>(manifest.entries.size)
        for (entry in manifest.entries) {
            val body = bodies[entry.memoryId]
            if (body != null) {
                records += ApprovedMemoryRecord(
                    memoryId = entry.memoryId,
                    fingerprint = entry.fingerprint,
                    scopeType = entry.scopeType,
                    scopeId = entry.scopeId,
                    content = body.content,
                )
            } else {
                records += cached[entry.memoryId] ?: return Attempt.Failed(CODE_PROTOCOL)
            }
        }
        if (closed) return Attempt.Failed(CODE_CLOSED)
        val writer = token ?: return Attempt.Failed(CODE_BUSY)
        val committed = try {
            store.commit(manifest.snapshot, records, writer)
        } catch (failure: ApprovedMemoryStoreException) {
            return Attempt.Failed(CODE_STORE)
        }
        if (!committed) {
            // Another writer of the partition took it over: this view is older than the one
            // that is on the disk, so it is not written.
            return Attempt.Failed(CODE_SUPERSEDED)
        }
        val kept = records.map { it.memoryId }.toSet()
        val removed = local.records.count { it.memoryId !in kept }
        return Attempt.Committed(manifest.snapshot, records.size, bodies.size, removed)
    }

    /**
     * Reads the whole manifest of the round.
     *
     * Every page of the round carries the same version of the view, and the pages are read
     * in the order of the control plane. A page that breaks that order, a page that names
     * an entry twice and a page that belongs to another view are all refused: a manifest
     * that cannot be read is never a manifest that is half believed.
     */
    private fun readManifest(): ManifestStep {
        var snapshot: String? = null
        var after: String? = null
        var previous: String? = null
        val entries = ArrayList<ApprovedMemoryManifestEntry>()
        var pages = 0
        while (true) {
            pages += 1
            if (pages > MAX_MANIFEST_PAGES) return ManifestStep.Failed(CODE_PROTOCOL)
            val answer = transport.manifest(nodeId, snapshot, after)
            if (answer.viewChanged()) return ManifestStep.Changed
            val page = answer.valueOrNull()
                ?: return ManifestStep.Failed(answer.refusalCode() ?: CODE_UNREACHABLE)
            if (snapshot == null) {
                snapshot = page.snapshot
            } else if (page.snapshot != snapshot) {
                // The page belongs to another view: the round starts again with the whole
                // manifest, because a half read list is no list at all.
                return ManifestStep.Changed
            }
            for (entry in page.entries) {
                val last = previous
                if (last != null && ApprovedMemoryWire.compareIds(entry.memoryId, last) <= 0) {
                    // The order of the control plane is broken or an entry is there twice.
                    return ManifestStep.Failed(CODE_PROTOCOL)
                }
                previous = entry.memoryId
                entries += entry
            }
            val next = page.nextAfter ?: break
            if (page.entries.isEmpty() || next != page.entries.last().memoryId) {
                // The cursor of the next page has to name the last entry of this one.
                return ManifestStep.Failed(CODE_PROTOCOL)
            }
            after = next
        }
        return ManifestStep.Whole(snapshot.orEmpty(), entries)
    }

    /**
     * Reads the bodies of the records the cache does not hold yet.
     *
     * The bodies are read under the version of the round, in batches the contract allows.
     * An answer that carries a record that was not asked for, a record of another scope, a
     * record whose fingerprint is not the one of the manifest and a body whose digest does
     * not match its fingerprint are all refused: a body that cannot be checked is never
     * written to the cache.
     */
    private fun readBodies(
        snapshot: String,
        wanted: List<ApprovedMemoryManifestEntry>,
    ): BodiesStep {
        if (wanted.isEmpty()) {
            val check = transport.bodies(nodeId, snapshot, emptyList())
            if (check.viewChanged()) return BodiesStep.Changed
            val result = check.valueOrNull() ?: return BodiesStep.Failed(check.refusalCode() ?: CODE_UNREACHABLE)
            if (result.snapshot != snapshot) return BodiesStep.Changed
            if (result.records.isNotEmpty()) return BodiesStep.Failed(CODE_PROTOCOL)
            return BodiesStep.Whole(emptyMap())
        }
        val bodies = LinkedHashMap<String, ApprovedMemoryBodyRecord>()
        var index = 0
        while (index < wanted.size) {
            val size = minOf(MAX_BODY_BATCH, wanted.size - index)
            val batch = wanted.subList(index, index + size)
            val answer = transport.bodies(nodeId, snapshot, batch.map { it.memoryId })
            if (answer.viewChanged()) return BodiesStep.Changed
            val result = answer.valueOrNull()
                ?: return BodiesStep.Failed(answer.refusalCode() ?: CODE_UNREACHABLE)
            if (result.snapshot != snapshot) return BodiesStep.Changed
            for (record in result.records) {
                val entry = batch.firstOrNull { it.memoryId == record.memoryId }
                    ?: return BodiesStep.Failed(CODE_PROTOCOL)
                if (record.scopeType != entry.scopeType || record.scopeId != entry.scopeId) {
                    return BodiesStep.Failed(CODE_PROTOCOL)
                }
                if (!record.fingerprint.equals(entry.fingerprint, ignoreCase = true)) {
                    return BodiesStep.Failed(CODE_PROTOCOL)
                }
                if (!ApprovedMemoryDigest.matches(
                        record.content,
                        entry.fingerprint,
                        entry.scopeType,
                        entry.scopeId,
                    )
                ) {
                    return BodiesStep.Failed(CODE_PROTOCOL)
                }
                bodies[record.memoryId] = record
            }
            for (entry in batch) {
                // The batch is answered whole or not at all, so every id that was asked for
                // has to be in the answer.
                if (!bodies.containsKey(entry.memoryId)) return BodiesStep.Failed(CODE_PROTOCOL)
            }
            index += size
        }
        return BodiesStep.Whole(bodies)
    }

    // -------------------------------------------------------------- lifecycle

    /**
     * Starts the background polling of the control plane.
     *
     * The first round runs right away and the later ones wait between them, so the downlink
     * of a phone that is on a slow network never keeps the radio busy. The polling is
     * short and it may be stopped at any time.
     */
    fun start() {
        synchronized(lock) {
            if (closed || scheduler != null) return
            val executor = Executors.newSingleThreadScheduledExecutor { runnable ->
                Thread(runnable, "approved-memory-sync").apply { isDaemon = true }
            }
            scheduler = executor
            executor.scheduleWithFixedDelay(
                { roundQuietly() },
                0L,
                pollIntervalMs,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    /**
     * Asks for a round right away.
     *
     * The round runs on the thread of the downlink, never on the thread of the caller, so a
     * screen may ask for it without waiting for the network.
     */
    fun requestSync(): Boolean = synchronized(lock) {
        val executor = scheduler ?: return@synchronized false
        executor.execute { roundQuietly() }
        true
    }

    /**
     * Stops the polling, cancels the calls that are in flight and gives the partition back.
     *
     * The client may be closed twice and it may be closed while a round runs: the round
     * then cannot write anything any more, because the partition is not its own any more.
     */
    override fun close() {
        val executor = synchronized(lock) {
            if (closed) return
            closed = true
            val running = scheduler
            scheduler = null
            running
        }
        executor?.shutdownNow()
        try {
            transport.cancel()
            token?.let { writer -> store.release(writer) }
        } finally {
            if (owns) ApprovedMemoryRuntime.release(store.partitionKey, owner)
            ApprovedMemorySyncHost.clear(this)
        }
    }

    /** Runs one round and keeps every failure of it inside the state of the downlink. */
    private fun roundQuietly() {
        try {
            syncNow()
        } catch (failure: RuntimeException) {
            publish(ApprovedMemoryPhase.FAILED, CODE_STORE, ApprovedMemoryRuntime.snapshot().records)
        }
    }

    // ------------------------------------------------------------------ state

    /** Publishes the state of the downlink, so a screen may show it without a client. */
    private fun publish(phase: ApprovedMemoryPhase, code: String, records: Int, lastSyncAt: Long? = null) {
        if (closed) return
        val previous = ApprovedMemoryRuntime.snapshot().takeIf { it.partitionKey == partitionKey }
        ApprovedMemoryRuntime.publish(
            ApprovedMemoryState(
                phase = phase,
                code = code,
                records = records,
                lastSyncAt = lastSyncAt ?: previous?.lastSyncAt ?: 0L,
                syncing = phase == ApprovedMemoryPhase.SYNCING,
                partitionKey = partitionKey,
            ),
        )
    }

    // ------------------------------------------------------------------ types

    /** What the reading of the manifest found. */
    private sealed interface ManifestStep {
        /** The whole manifest of the round. */
        data class Whole(
            val snapshot: String,
            val entries: List<ApprovedMemoryManifestEntry>,
        ) : ManifestStep

        /** The view of the control plane changed while the manifest was read. */
        data object Changed : ManifestStep

        /** The manifest could not be read. */
        data class Failed(val code: String) : ManifestStep
    }

    /** What the reading of the bodies found. */
    private sealed interface BodiesStep {
        /** The bodies of every record that was asked for. */
        data class Whole(val records: Map<String, ApprovedMemoryBodyRecord>) : BodiesStep

        /** The view of the control plane changed while the bodies were read. */
        data object Changed : BodiesStep

        /** The bodies could not be read. */
        data class Failed(val code: String) : BodiesStep
    }

    /** What one attempt of the round found. */
    private sealed interface Attempt {
        /** The round committed a whole view. */
        data class Committed(
            val snapshot: String,
            val records: Int,
            val downloaded: Int,
            val removed: Int,
        ) : Attempt

        /** The view of the control plane changed; the round starts again. */
        data object Changed : Attempt

        /** The round failed; the cache keeps its last whole view. */
        data class Failed(val code: String) : Attempt
    }
}

/**
 * The instance of the downlink that this device runs.
 *
 * The service of the node holds the one instance that reads the manifest in the background,
 * and the screen of the user asks that very instance to read it again. There is therefore
 * one writer of the partition of the account and one state that both of them see.
 *
 * The service clears its instance on close.
 */
internal object ApprovedMemorySyncHost {

    /** The lock of the registry. */
    private val lock = Any()

    /** The instance that runs right now. */
    private var current: ApprovedMemorySync? = null

    /** Registers the instance the service of this device runs. */
    fun publish(sync: ApprovedMemorySync) {
        synchronized(lock) { current = sync }
    }

    /** Removes the instance when it is closed. */
    fun clear(sync: ApprovedMemorySync) {
        synchronized(lock) { if (current === sync) current = null }
    }

    /** The instance that runs right now, or null when none runs. */
    fun current(): ApprovedMemorySync? = synchronized(lock) { current }

    /**
     * Asks the running instance to read the manifest again.
     *
     * The answer is false when no instance runs, so a screen may read the manifest by
     * itself instead of pretending that a round happened.
     */
    fun requestSync(partitionKey: String): Boolean =
        current()?.takeIf { it.partitionKey == partitionKey }?.requestSync() ?: false
}
