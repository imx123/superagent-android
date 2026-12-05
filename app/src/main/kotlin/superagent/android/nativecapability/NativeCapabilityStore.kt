package superagent.android.nativecapability

import android.content.Context
import android.content.SharedPreferences

/**
 * The choices of the user about the native capabilities of this device.
 *
 * Everything here is a choice the user made on the screen of this device: the entries of the
 * allow list, the calendar that may be read, the applications whose notifications may be
 * digested and the content addresses a read grant was taken for. Nothing here is written by a
 * model, by a turn of a local task or by the control plane.
 */
internal class NativeCapabilityStore(context: Context) {

    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE_NAME, Context.MODE_PRIVATE)

    // ------------------------------------------------------------ host entries

    /** True when the user turned the host capability entries on. It is off until they do. */
    var hostEntriesEnabled: Boolean
        get() = prefs.getBoolean(KEY_HOST_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_HOST_ENABLED, value).apply()

    fun hostEntries(): List<HostEntry> = HostEntryCodec.decode(prefs.getString(KEY_HOST_ENTRIES, null))

    /**
     * Adds one entry the user selected.
     *
     * The result is the refusal, or null when the entry was added. An entry that is already on
     * the allow list is not added twice.
     */
    fun addHostEntry(entry: HostEntry, selfPackage: String): String? {
        val current = hostEntries()
        if (current.any { it.id == entry.id }) return null
        val refusal = HostIntentPolicy.entryRefusal(entry, selfPackage, current.size)
        if (refusal != null) return refusal
        prefs.edit().putString(KEY_HOST_ENTRIES, HostEntryCodec.encode(current + entry)).apply()
        return null
    }

    fun removeHostEntry(id: String) {
        val current = hostEntries().filterNot { it.id == id }
        prefs.edit().putString(KEY_HOST_ENTRIES, HostEntryCodec.encode(current)).apply()
    }

    // --------------------------------------------------------------- calendar

    /** The id of the calendar the user selected, or 0 when the user selected none. */
    var selectedCalendarId: Long
        get() = prefs.getLong(KEY_CALENDAR_ID, 0L)
        set(value) {
            if (selectedCalendarId != value) prefs.edit().putLong(KEY_CALENDAR_ID, value)
                .remove("write-calendar-id").apply()
        }

    val writableCalendar: Long get() = prefs.getLong("write-calendar-id", 0L)
    fun grantCalendarWrite(id: Long) {
        prefs.edit().putLong("write-calendar-id", if (id > 0L && selectedCalendarId == id) id else 0L).apply()
    }

    // ----------------------------------------------------------- notifications

    /** The packages whose notifications the user selected. */
    fun notificationPackages(): Set<String> =
        prefs.getStringSet(KEY_NOTIFICATION_PACKAGES, emptySet()).orEmpty().toSet()

    fun setNotificationPackages(packages: Set<String>) {
        prefs.edit().putStringSet(KEY_NOTIFICATION_PACKAGES, packages).apply()
    }

    // -------------------------------------------------------------- resources

    /** The content addresses a read grant was taken for. */
    fun selectedResourceUris(): List<String> =
        prefs.getString(KEY_RESOURCES, null)
            ?.split('\n')
            ?.filter { it.isNotBlank() }
            .orEmpty()

    /** Keeps one content address. The result is the refusal, or null when it was kept. */
    fun addResourceUri(uri: String): String? {
        val current = selectedResourceUris()
        if (current.contains(uri)) return null
        val refusal = SelectedResourceRules.uriRefusal(uri, current.size)
        if (refusal != null) return refusal
        prefs.edit().putString(KEY_RESOURCES, (current + uri).joinToString("\n")).apply()
        return null
    }

    fun removeResourceUri(uri: String) {
        val current = selectedResourceUris().filterNot { it == uri }
        prefs.edit().putString(KEY_RESOURCES, current.joinToString("\n")).apply()
    }

    private companion object {
        const val FILE_NAME = "native-capability"
        const val KEY_HOST_ENABLED = "host-entries-enabled"
        const val KEY_HOST_ENTRIES = "host-entries"
        const val KEY_CALENDAR_ID = "selected-calendar-id"
        const val KEY_NOTIFICATION_PACKAGES = "notification-packages"
        const val KEY_RESOURCES = "selected-resources"
    }
}
