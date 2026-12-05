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
    private val grants = appContext.getSharedPreferences("agent-selected-document-scopes", Context.MODE_PRIVATE)
    fun rememberFromPicker(uri: Uri, flags: Int, requestWrite: Boolean = false): String? {
        val address = uri.toString()
        val read = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val write = Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        val mode = if (requestWrite) read or write else read
        if (!SelectedResourceRules.isContentUri(address) || address.any { it.isISOControl() } ||
            (flags and mode) != mode || flags and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION == 0 ||
            requestWrite && !android.provider.DocumentsContract.isDocumentUri(appContext, uri) ||
            (address !in store.selectedResourceUris() && SelectedResourceRules.uriRefusal(address, store.selectedResourceUris().size) != null))
            return SelectedResourceRules.NOT_CONTENT
        if (runCatching { resolver.takePersistableUriPermission(uri, mode) }.isFailure ||
            !hasPersistedReadGrant(uri) || requestWrite && !hasOsWrite(uri)) return SelectedResourceRules.NOT_CONTENT
        val refusal = store.addResourceUri(address)
        if (refusal != null) return refusal
        if (requestWrite) grants.edit().putBoolean(address,true).apply() else revokeWrite(uri)
        return null
    }

    private fun hasOsWrite(uri: Uri): Boolean = runCatching {
        resolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }
    }.getOrDefault(false)

    fun allowed(uri: Uri, write: Boolean): Boolean =
        uri.toString() in store.selectedResourceUris() && hasPersistedReadGrant(uri) &&
        (!write || grants.getBoolean(uri.toString(), false) && hasOsWrite(uri))

    fun revokeWrite(uri: Uri) {
        grants.edit().remove(uri.toString()).apply()
        if (hasOsWrite(uri)) runCatching { resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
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
            writable = uri != null && allowed(uri, true),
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
        if (uri != null) revokeWrite(uri)
        if (uri != null && hasPersistedReadGrant(uri)) {
            runCatching { resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
        store.removeResourceUri(address)
    }
}
