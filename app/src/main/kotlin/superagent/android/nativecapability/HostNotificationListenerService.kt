package superagent.android.nativecapability

import android.app.Notification
import android.os.Build
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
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
    private val snapshotLock = Any()
    private var revision = 0L

    internal fun onConnected() = change(NotificationListenerStatus.CONNECTED)

    internal fun onDisconnected() = change(NotificationListenerStatus.DISCONNECTED)

    internal fun onUnbound() = change(NotificationListenerStatus.UNBOUND)

    fun snapshotRevision(): Long = synchronized(snapshotLock) { revision }

    /** An async read may finish after a package was removed or the listener disconnected. */
    fun recordDigest(asOf: Long, digest: NotificationDigest, selected: Set<String>) {
        val changed = synchronized(snapshotLock) {
            asOf == revision && status == NotificationListenerStatus.CONNECTED && buffer.offer(digest, selected)
        }
        if (changed) notifyChanged()
    }

    /** Forgets every digest and invalidates already queued snapshot reads. */
    fun clear() {
        synchronized(snapshotLock) {
            revision++
            buffer.clear()
        }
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

    @Volatile private var source: ExternalNoticeSource? = null
    @Volatile private var snapshotLane: ThreadPoolExecutor? = null

    internal fun refreshExternalGrants() { source?.refreshGrants() }

    override fun onListenerConnected() {
        super.onListenerConnected()
        HostNotificationListenerState.service = this
        HostNotificationListenerState.onConnected()
        source?.close()
        source = ExternalNoticeSource(applicationContext)
        snapshotLane?.shutdownNow()
        val lane = ThreadPoolExecutor(1, 1, 5L, TimeUnit.SECONDS, ArrayBlockingQueue<Runnable>(16),
            ThreadPoolExecutor.DiscardPolicy())
        snapshotLane = lane
        val revision = HostNotificationListenerState.snapshotRevision()
        lane.execute {
            // Only the manual snapshot sees active notices on attach; no backfill of outbound events.
            runCatching {
                val selected = NativeCapabilityStore(applicationContext).notificationPackages()
                activeNotifications.orEmpty().asSequence().filter { it.packageName in selected &&
                    it.user == android.os.Process.myUserHandle() }
                    .sortedBy { it.postTime }.toList().takeLast(HostNotificationListenerState.buffer.capacity)
                    .forEach { if (snapshotLane === lane) rememberSnapshot(it, selected, revision) }
            }
        }
    }

    override fun onListenerDisconnected() {
        source?.close(); source = null
        snapshotLane?.shutdownNow(); snapshotLane = null
        super.onListenerDisconnected()
        // The platform dropped the binding, for example because the user took the grant back.
        HostNotificationListenerState.service = null
        HostNotificationListenerState.onDisconnected()
        HostNotificationListenerState.clear()
    }

    override fun onDestroy() {
        source?.close(); source = null
        snapshotLane?.shutdownNow(); snapshotLane = null
        HostNotificationListenerState.service = null
        HostNotificationListenerState.onUnbound()
        HostNotificationListenerState.clear()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn ?: return
        // A grant made in this profile does not name the same package in another Android user/work profile.
        if (notification.user != android.os.Process.myUserHandle()) return
        val facts = PostedNoticeFacts.capture(notification.packageName, notification.key, notification.postTime) ?: return
        source?.posted(facts, (notification.notification.flags and Notification.FLAG_GROUP_SUMMARY) != 0)
        val lane = snapshotLane ?: return
        val revision = HostNotificationListenerState.snapshotRevision()
        lane.execute {
            runCatching {
                val selected = NativeCapabilityStore(applicationContext).notificationPackages()
                if (facts.packageName !in selected || snapshotLane !== lane) return@runCatching
                val active = getActiveNotifications(arrayOf(facts.key)).singleOrNull()?.takeIf {
                    it.packageName == facts.packageName && it.postTime == facts.at &&
                        it.user == android.os.Process.myUserHandle()
                } ?: return@runCatching
                if (snapshotLane === lane) rememberSnapshot(active, selected, revision)
            }
        }
    }

    private fun rememberSnapshot(notification: StatusBarNotification, selected: Set<String>, revision: Long) {
        if (!HostNotificationListenerState.buffer.accepts(notification.packageName, selected)) return
        val digest = NotificationDigest(
            packageName = notification.packageName,
            localKey = notification.key,
            postedAtMillis = notification.postTime,
            category = notification.notification?.category,
            // Only the fact that a text exists is read. The text itself is never read.
            hasText = notification.notification?.extras?.containsKey(Notification.EXTRA_TEXT) == true,
        )
        HostNotificationListenerState.recordDigest(revision, digest, selected)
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
        // The channel/ranking lock-screen override used below is unavailable on API 24–30.
        // Never treat an older device's raw/private notification as publicly ranked.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        if (mode < NoticeMode.Title) return null
        return runCatching {
            val live = activeExternalNotice(notice) ?: return null
            val ranking = Ranking()
            if (!currentRanking.getRanking(live.key, ranking)) return null
            val raw = live.notification
            val lockscreenVisibility = ranking.lockscreenVisibilityOverride
            if (raw.visibility == Notification.VISIBILITY_SECRET ||
                lockscreenVisibility == Notification.VISIBILITY_SECRET ||
                raw.category in setOf(Notification.CATEGORY_SYSTEM, Notification.CATEGORY_SERVICE,
                    Notification.CATEGORY_STATUS, Notification.CATEGORY_ERROR)) return null
            val app = packageManager.getApplicationInfo(notice.packageName, 0)
            if ((app.flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or
                android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0) return null
            val publicView = raw.publicVersion?.takeUnless { it.visibility == Notification.VISIBILITY_SECRET }
                ?: raw.takeIf {
                    raw.publicVersion == null && raw.visibility == Notification.VISIBILITY_PUBLIC &&
                        lockscreenVisibility != Notification.VISIBILITY_PRIVATE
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
            PostedNoticeFacts.capture(sbn.packageName,sbn.key,sbn.postTime)?.let { source?.cancelEvent(it) }
        }
    }
}
