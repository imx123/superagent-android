package superagent.android.nativecapability

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns

/**
 * The documents and the media the user selected with the picker of the platform.
 *
 * The store keeps the content address of a resource and the read grant the platform gave for
 * it. It never keeps a file path, it never asks for a broad storage permission and it never
 * opens a picker by itself: a resource arrives here only from the result of a picker the user
 * opened with a tap.
 */
internal class SelectedResourceStore(context: Context) {

    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val store = NativeCapabilityStore(appContext)

    /**
     * Keeps the resource the picker returned.
     *
     * The read grant is taken only when the picker really gave a read grant, and it is taken
     * as a persistable grant only when the picker said the grant may be persisted. The result
     * is the refusal, or null when the resource was kept.
     */
    fun rememberFromPicker(uri: Uri, flags: Int): String? {
        val address = uri.toString()
        if (!SelectedResourceRules.isContentUri(address)) return SelectedResourceRules.NOT_CONTENT
        if ((flags and Intent.FLAG_GRANT_READ_URI_PERMISSION) == 0) return SelectedResourceRules.NOT_CONTENT
        if ((flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) {
            val taken = runCatching {
                resolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }.isSuccess
            // The grant is kept only when the platform really persisted it. A transient grant
            // of the picker is never written down as if it survived the process.
            if (taken && !hasPersistedReadGrant(uri)) return SelectedResourceRules.NOT_CONTENT
        }
        return store.addResourceUri(address)
    }

    /** True when the platform still holds a persisted read grant for the address. */
    fun hasPersistedReadGrant(uri: Uri): Boolean = runCatching {
        resolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }
    }.getOrDefault(false)

    /** The kept resources with the metadata the provider reports right now. */
    fun keptResources(): List<SelectedResource> = store.selectedResourceUris().map { address ->
        val uri = runCatching { Uri.parse(address) }.getOrNull()
        val granted = uri != null && hasPersistedReadGrant(uri)
        val metadata = if (uri != null && granted) readMetadata(uri) else null
        SelectedResource(
            uri = address,
            displayName = metadata?.displayName,
            sizeBytes = metadata?.sizeBytes,
            mimeType = metadata?.mimeType,
            lastModifiedMillis = metadata?.lastModifiedMillis,
        )
    }

    /** The addresses whose grant the platform no longer holds. */
    fun addressesWithoutGrant(): List<String> = store.selectedResourceUris().filter { address ->
        val uri = runCatching { Uri.parse(address) }.getOrNull()
        uri == null || !hasPersistedReadGrant(uri)
    }

    /** Reads the metadata of one resource. Null when the grant is gone or the read failed. */
    fun readMetadata(uri: Uri): SelectedResource? {
        if (!hasPersistedReadGrant(uri)) return null
        var name: String? = null
        var size: Long? = null
        runCatching {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) name = cursor.getString(nameIndex)
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) size = cursor.getLong(sizeIndex)
                }
            }
        }
        return SelectedResource(
            uri = uri.toString(),
            displayName = name,
            sizeBytes = size,
            mimeType = runCatching { resolver.getType(uri) }.getOrNull(),
            lastModifiedMillis = null,
        )
    }

    /** Forgets one resource and gives the grant back to the platform. */
    fun forget(address: String) {
        val uri = runCatching { Uri.parse(address) }.getOrNull()
        if (uri != null && hasPersistedReadGrant(uri)) {
            runCatching { resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        store.removeResourceUri(address)
    }
}
