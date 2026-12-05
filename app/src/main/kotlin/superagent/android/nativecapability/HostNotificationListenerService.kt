package superagent.android.nativecapability

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * The state of the notification listener of this process.
 *
 * The state holds the bounded digests of the applications the user selected and the state of
 * the connection to the platform. It never leaves the process. Snapshot selection is independent from the opt-in metadata-only live source.
 */
internal object HostNotificationListenerState {

    /** The bounded digests of the selected applications. */
    val buffer = NotificationDigestBuffer()

    @Volatile
    var status: String = NotificationListenerStatus.DISCONNECTED
        private set

    @Volatile internal var service: HostNotificationListenerService? = null
    private val lock = Any()
    private val listeners = mutableListOf<() -> Unit>()

    internal fun onConnected() = change(NotificationListenerStatus.CONNECTED)

    internal fun onDisconnected() = change(NotificationListenerStatus.DISCONNECTED)

    internal fun onUnbound() = change(NotificationListenerStatus.UNBOUND)

    /** One digest was recorded, so the screen of the native tools may redraw. */
    internal fun onDigest() = notifyChanged()

    /** Forgets every digest, for example when the user takes the grant back. */
    fun clear() {
        buffer.clear()
        notifyChanged()
    }

    fun addListener(listener: () -> Unit): AutoCloseable {
        synchronized(lock) { listeners += listener }
        return AutoCloseable { synchronized(lock) { listeners -= listener } }
    }

    private fun change(next: String) {
        status = next
        notifyChanged()
    }

    private fun notifyChanged() {
        val current = synchronized(lock) { listeners.toList() }
        current.forEach { listener -> runCatching { listener() } }
    }
}

/**
 * The notification listener of this device.
 *
 * The platform binds the service only after the user granted the notification access by hand in
 * the system settings, and it binds it with its own permission. The service reads the
 * notifications of the applications the user selected on the screen of the native tools, and
 * it keeps a bounded digest of them in the memory of this process.
 *
 * The service offers no interaction at all: it never snoozes a notification, never replies to
 * one or cancels one. A person may separately preview one selected, public title; never a body.
 */
class HostNotificationListenerService : NotificationListenerService() {

    private var source: ExternalNoticeSource? = null

    internal fun cancelExternal(pkg: String?) { source?.cancelPackage(pkg) }

    override fun onListenerConnected() {
        super.onListenerConnected()
        HostNotificationListenerState.service = this
        HostNotificationListenerState.onConnected()
        source?.close()
        source = ExternalNoticeSource(applicationContext)
        runCatching { activeNotifications }.getOrNull()?.forEach(::rememberSnapshot)
    }

    override fun onListenerDisconnected() {
        source?.close(); source = null
        super.onListenerDisconnected()
        // The platform dropped the binding, for example because the user took the grant back.
        HostNotificationListenerState.service = null
        HostNotificationListenerState.onDisconnected()
        HostNotificationListenerState.clear()
    }

    override fun onDestroy() {
        source?.close(); source = null
        HostNotificationListenerState.service = null
        HostNotificationListenerState.onUnbound()
        HostNotificationListenerState.clear()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn ?: return
        // A grant made in this profile does not name the same package in another Android user/work profile.
        if (notification.user == android.os.Process.myUserHandle()) {
            source?.posted(notification.packageName, notification.key, notification.postTime,
                (notification.notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0)
        }
        rememberSnapshot(notification)
    }

    private fun rememberSnapshot(notification: StatusBarNotification) {
        val store = NativeCapabilityStore(applicationContext)
        val selected = store.notificationPackages()
        if (!HostNotificationListenerState.buffer.accepts(notification.packageName, selected)) return
        val digest = NotificationDigest(
            packageName = notification.packageName,
            localKey = notification.key,
            postedAtMillis = notification.postTime,
            category = notification.notification?.category,
            // Only the fact that a text exists is read. The text itself is never read.
            hasText = notification.notification?.extras?.containsKey(Notification.EXTRA_TEXT) == true,
        )
        if (HostNotificationListenerState.buffer.offer(digest, selected)) {
            HostNotificationListenerState.onDigest()
        }
    }

    internal fun activeExternalNotice(notice: ExternalNotice): StatusBarNotification? = runCatching {
        activeNotifications?.firstOrNull {
            it.user == android.os.Process.myUserHandle() && it.packageName == notice.packageName &&
                it.postTime.toString() == notice.postedAt && externalId(it) == notice.eventId
        }
    }.getOrNull()

    private fun externalId(item: StatusBarNotification): String? =
        ExternalNotice.create(item.packageName,packageName,item.key,item.postTime,
            (item.notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0)?.eventId

    /** Read text only for an exact still-active notice and only from its public/redacted projection. */
    internal fun externalPublicContent(notice: ExternalNotice, mode: NoticeMode): NoticeContent? {
        if (mode < NoticeMode.Title) return null
        return runCatching {
            val live = activeExternalNotice(notice) ?: return null
            val ranking = Ranking()
            if (!currentRanking.getRanking(live.key, ranking)) return null
            val raw = live.notification
            if (raw.visibility == Notification.VISIBILITY_SECRET ||
                ranking.lockscreenVisibilityOverride == Notification.VISIBILITY_SECRET ||
                raw.category in setOf(Notification.CATEGORY_SYSTEM, Notification.CATEGORY_SERVICE,
                    Notification.CATEGORY_STATUS, Notification.CATEGORY_ERROR)) return null
            val app = packageManager.getApplicationInfo(notice.packageName, 0)
            if ((app.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or
                android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0) return null
            val publicView = raw.publicVersion?.takeUnless { it.visibility == Notification.VISIBILITY_SECRET }
                ?: raw.takeIf {
                    raw.publicVersion == null && raw.visibility == Notification.VISIBILITY_PUBLIC &&
                        ranking.lockscreenVisibilityOverride != Notification.VISIBILITY_PRIVATE
                } ?: return null
            val extras = publicView.extras ?: return null
            val title = extras.getCharSequence(Notification.EXTRA_TITLE)
            val body = if (mode == NoticeMode.Full)
                extras.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: extras.getCharSequence(Notification.EXTRA_TEXT)
            else null
            NoticeContent.clean(mode,title,body)
        }.getOrNull()
    }

    /** On a foreground, per-record button press only. Never read the body or inactive history. */
    internal fun selectedPublicTitle(record: NotificationDigest): String? {
        val key = record.localKey ?: return null
        if (record.packageName !in NativeCapabilityStore(this).notificationPackages()) return null
        return runCatching {
            val live = getActiveNotifications(arrayOf(key)).singleOrNull() ?: return null
            if (live.key != key || live.packageName != record.packageName || live.postTime != record.postedAtMillis) return null
            val notification = live.notification ?: return null
            if (notification.visibility != Notification.VISIBILITY_PUBLIC || notification.category !in
                setOf(Notification.CATEGORY_EVENT, Notification.CATEGORY_REMINDER, Notification.CATEGORY_TRANSPORT)) return null
            PhoneSourceRules.publicTitle(notification.extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString())
        }.getOrNull()
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // Keep a previously shown manual digest, but never transmit a removed notification's text.
        if (sbn != null && sbn.user == android.os.Process.myUserHandle()) {
            externalId(sbn)?.let { source?.cancelEvent(it) }
        }
    }
}
