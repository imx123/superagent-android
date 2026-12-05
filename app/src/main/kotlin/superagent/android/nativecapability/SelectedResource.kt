package superagent.android.nativecapability

/**
 * The rules of the documents and the media the user selected.
 *
 * A resource of this app is always a content address the platform picker returned. There is no
 * file path, no all files access and no broad storage permission: the only thing this app keeps
 * is the address of a resource the user picked and the read grant the platform gave for it.
 */
internal data class SelectedResource(
    /** The content address the system picker returned. */
    val uri: String,
    val displayName: String?,
    val sizeBytes: Long?,
    val mimeType: String?,
    val lastModifiedMillis: Long?,
    val writable: Boolean = false,
)

internal object SelectedResourceRules {

    /** The largest number of resources this app keeps a read grant for. */
    const val MAX_RESOURCES = 8

    const val NOT_CONTENT = "not-content"
    const val TOO_MANY = "too-many"

    /** The refusal of an address, or null when the address may be kept. */
    fun uriRefusal(uri: String, kept: Int): String? = when {
        !isContentUri(uri) -> NOT_CONTENT
        kept >= MAX_RESOURCES -> TOO_MANY
        else -> null
    }

    /**
     * True when the address is a content address.
     *
     * A file path, a file address and an address that carries an authority of another scheme
     * are never a resource of this app.
     */
    fun isContentUri(uri: String): Boolean {
        if (uri.isBlank()) return false
        if (uri.startsWith("/")) return false
        val schemeEnd = uri.indexOf("://")
        if (schemeEnd <= 0) return false
        if (!uri.substring(0, schemeEnd).equals("content", ignoreCase = true)) return false
        val rest = uri.substring(schemeEnd + 3)
        val authority = rest.substringBefore('/')
        return authority.isNotEmpty() && !authority.contains('@')
    }
}
