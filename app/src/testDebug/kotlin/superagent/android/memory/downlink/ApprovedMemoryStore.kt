package superagent.android.memory.downlink

import android.annotation.SuppressLint
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.UUID
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import superagent.android.node.NodeDigest

/**
 * The durable cache of the approved memories of one account of one control plane.
 *
 * **The cache lives in the private directory of the app and outside of the backup.** The
 * approved memories of an account are the memory of the user, so they never travel to another
 * device with a backup of the system. The directory is named by the origin of the control
 * plane and by the node, so two accounts and two nodes never share a cache: the memory of one
 * account is never read for another one.
 *
 * **The cache holds only what the control plane confirmed.** The candidates and the content of
 * a session that waits for its review never reach this directory: they belong to another part
 * of the app, and the approved memories and the candidates never share a place.
 *
 * **The whole view is written in one step.** The records of a round are written to a staging
 * file, flushed to the disk and only then renamed to the name they belong to, so an
 * interrupted round never leaves a half written view behind and a reader never reads a half
 * written view. A record that the control plane took away is gone from the file as well: the
 * view is replaced as a whole and it never keeps a tombstone, a deleted fingerprint or an
 * archived copy of a record that is gone.
 *
 * **One partition has one writer.** The store hands out a token when a client takes the
 * partition, and a commit of a client whose token is not the one of the partition is refused.
 * A process that was replaced by a newer one therefore cannot write its older view over the
 * newer one.
 */
internal class ApprovedMemoryStore(internal val directory: File) : ApprovedMemoryCache {

    companion object {
        /** The name of the directory of the cache in the private directory of the app. */
        const val DIRECTORY_NAME = "approved-memory"

        /** The name of the file that holds the committed view. */
        const val VIEW_FILE_NAME = "view.json"

        /** The name of the file that holds the owner of the partition. */
        const val OWNER_FILE_NAME = "owner.json"

        /** The suffix of the staging file of a write. */
        private const val STAGING_SUFFIX = ".staging"

        /** The salt of the digest of a partition. It is a constant, so the partition is stable. */
        private const val PARTITION_SALT = "superagent.approved.memory.partition.v1"

        /**
         * The name of the partition of one account of one control plane.
         *
         * The digest hides the origin, which may be a private address, and it is stable, so
         * the same account of the same control plane always names the same partition.
         */
        fun partition(origin: String, nodeId: String): String = NodeDigest.sha256Hex(
            listOf(
                PARTITION_SALT,
                origin.trim().trimEnd('/').lowercase(Locale.ROOT),
                nodeId.trim(),
            ).joinToString(separator = "|"),
        )

    }

    /** The lock of the cache. */
    private val lock = Any()

    /**
     * The name of the partition of this cache.
     *
     * The name is the digest of the account and of the node, so it names one account of one
     * control plane and nothing else. It never carries the origin itself, which may be a
     * private address, and it is stable, so the same account always names the same cache.
     */
    override val partitionKey: String get() = directory.name

    /** The committed view of the cache. A file that cannot be read is an empty view. */
    override fun view(): ApprovedMemoryView = synchronized(lock) { readViewLocked() }

    /** The records of the committed view, in the order of their ids. */
    override fun records(): List<ApprovedMemoryRecord> = view().records

    /** The index of the committed view. */
    fun index(): ApprovedMemoryIndex = ApprovedMemoryIndex.build(view().records)

    override fun search(query: String, access: ApprovedMemoryAccess, limit: Int): List<ApprovedMemoryHit> =
        index().search(query, access, limit)

    /**
     * Takes the partition and returns the token of the writer.
     *
     * The token replaces the token of the writer before it, so the writer before it cannot
     * write its view any more. A client of a newer process therefore takes the partition away
     * from the client of an older one, and the older one never writes over the newer one.
     */
    override fun claim(): String = synchronized(lock) {
        val token = UUID.randomUUID().toString()
        writeAtomically(File(directory, OWNER_FILE_NAME), token)
        token
    }

    /** True when the token is still the token of the partition. */
    fun holds(token: String): Boolean = synchronized(lock) { readOwnerLocked() == token }

    /** Releases the partition, so another writer may take it. */
    override fun release(token: String) {
        synchronized(lock) {
            if (readOwnerLocked() != token) return
            File(directory, OWNER_FILE_NAME).delete()
        }
    }

    /**
     * Writes a complete view and replaces the view of the cache with it.
     *
     * The commit succeeds when the token is still the token of the partition. A commit of a
     * writer whose partition was taken over is refused, so the newer view of the newer writer
     * is never overwritten by the older view of the older one.
     *
     * An empty view purges the file of the cache, so the content of the records that are gone
     * is physically gone from the device and not only gone from the index.
     */
    override fun commit(snapshot: String, records: List<ApprovedMemoryRecord>, token: String): Boolean =
        synchronized(lock) {
            if (readOwnerLocked() != token) return@synchronized false
            val target = File(directory, VIEW_FILE_NAME)
            if (records.isEmpty()) {
                // A complete list without a record purges the local copy of the account.
                target.delete()
                File(directory, VIEW_FILE_NAME + STAGING_SUFFIX).delete()
                return@synchronized true
            }
            writeAtomically(target, encodeView(snapshot, records))
            true
        }

    // ------------------------------------------------------------------ read

    /** Reads the committed view. A file that cannot be read is an empty view. */
    private fun readViewLocked(): ApprovedMemoryView {
        val file = File(directory, VIEW_FILE_NAME)
        if (!file.isFile) return ApprovedMemoryView("", emptyList())
        val body = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull()
            ?: return ApprovedMemoryView("", emptyList())
        val root = runCatching { Json.parseToJsonElement(body) as? JsonObject }.getOrNull()
            ?: return ApprovedMemoryView("", emptyList())
        val snapshot = (root["snapshot"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
        val array = root["records"] as? JsonArray ?: return ApprovedMemoryView(snapshot, emptyList())
        val records = ArrayList<ApprovedMemoryRecord>(array.size)
        for (element in array) {
            val entry = element as? JsonObject ?: continue
            val memoryId = entry.text("memoryId") ?: continue
            val fingerprint = entry.text("fingerprint") ?: continue
            val scopeType = entry.text("scopeType")?.let { ApprovedMemoryScopeType.of(it) } ?: continue
            val scopeId = entry.text("scopeId") ?: continue
            val content = entry.text("content") ?: continue
            records += ApprovedMemoryRecord(memoryId, fingerprint, scopeType, scopeId, content)
        }
        records.sortBy { it.memoryId }
        return ApprovedMemoryView(snapshot, records)
    }

    /** The owner of the partition, or null when the partition is free. */
    private fun readOwnerLocked(): String? {
        val file = File(directory, OWNER_FILE_NAME)
        if (!file.isFile) return null
        val body = runCatching { file.readText(StandardCharsets.UTF_8) }.getOrNull() ?: return null
        return body.trim().takeIf { it.isNotEmpty() }
    }

    // ----------------------------------------------------------------- write

    /** The body of a view, as it is written to the disk. */
    private fun encodeView(snapshot: String, records: List<ApprovedMemoryRecord>): String {
        val parts = ArrayList<String>(records.size)
        for (record in records) {
            parts += "{\"memoryId\":" + ApprovedMemoryWire.quote(record.memoryId) +
                ",\"fingerprint\":" + ApprovedMemoryWire.quote(record.fingerprint) +
                ",\"scopeType\":" + ApprovedMemoryWire.quote(record.scopeType.wire) +
                ",\"scopeId\":" + ApprovedMemoryWire.quote(record.scopeId) +
                ",\"content\":" + ApprovedMemoryWire.quote(record.content) + "}"
        }
        return "{\"snapshot\":" + ApprovedMemoryWire.quote(snapshot) +
            ",\"records\":[" + parts.joinToString(separator = ",") + "]}"
    }

    /**
     * Writes a file in one piece.
     *
     * The bytes are written to a staging file, flushed to the disk and only then renamed to
     * the name they belong to, so an interrupted write never leaves a half written file
     * behind and a reader never reads a half written file. The staging file is gone when the
     * write failed, so a round that was refused leaves nothing of itself behind.
     */
    private fun writeAtomically(target: File, body: String) {
        val parent = target.parentFile
        if (parent != null && !parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) {
            throw ApprovedMemoryStoreException("The directory of the approved memories could not be created")
        }
        val staging = File(target.path + STAGING_SUFFIX)
        try {
            FileOutputStream(staging).use { output ->
                output.write(body.toByteArray(StandardCharsets.UTF_8))
                output.flush()
                output.fd.sync()
            }
        } catch (failure: IOException) {
            staging.delete()
            throw ApprovedMemoryStoreException("The approved memories could not be written", failure)
        }
        try {
            replaceFile(staging, target)
        } catch (failure: IOException) {
            staging.delete()
            throw ApprovedMemoryStoreException("The approved memories could not be published", failure)
        }
    }

    @SuppressLint("NewApi") // java.nio is used only on the Windows JVM test host.
    private fun replaceFile(staging: File, target: File) {
        if (staging.renameTo(target)) return
        if (System.getProperty("os.name").orEmpty().startsWith("Windows", ignoreCase = true)) {
            Files.move(staging.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return
        }
        throw IOException("Could not replace the file of the approved memories")
    }
}

/** The text of a field, or null when the field is not a text. */
private fun JsonObject.text(name: String): String? {
    val element = this[name] as? JsonPrimitive ?: return null
    if (!element.isString) return null
    return element.content
}
