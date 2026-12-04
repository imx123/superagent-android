package superagent.android.nativecapability

import android.app.Notification
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * The state of the notification listener of this process.
 *
 * The state holds the bounded digests of the applications the user selected and the state of
 * the connection to the platform. It never leaves the process: nothing here is uploaded, and
 * nothing here is read by a turn of a local task or by the control plane.
 */
internal object HostNotificationListenerState {

    /** The bounded digests of the selected applications. */
    val buffer = NotificationDigestBuffer()

    @Volatile
    var status: String = NotificationListenerStatus.DISCONNECTED
        private set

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
 * one, never cancels one and never reads the text of one.
 */
class HostNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        HostNotificationListenerState.onConnected()
        runCatching { activeNotifications }.getOrNull()?.forEach(::onNotificationPosted)
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        // The platform dropped the binding, for example because the user took the grant back.
        HostNotificationListenerState.onDisconnected()
        HostNotificationListenerState.clear()
    }

    override fun onDestroy() {
        HostNotificationListenerState.onUnbound()
        HostNotificationListenerState.clear()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn ?: return
        val store = NativeCapabilityStore(applicationContext)
        val selected = store.notificationPackages()
        if (!HostNotificationListenerState.buffer.accepts(notification.packageName, selected)) return
        val digest = NotificationDigest(
            packageName = notification.packageName,
            postedAtMillis = notification.postTime,
            category = notification.notification?.category,
            // Only the fact that a text exists is read. The text itself is never read.
            hasText = notification.notification?.extras?.containsKey(Notification.EXTRA_TEXT) == true,
        )
        if (HostNotificationListenerState.buffer.offer(digest, selected)) {
            HostNotificationListenerState.onDigest()
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        // A removal changes nothing here: the service never cancels, snoozes or replies, and
        // a digest that was already shown stays until the user clears it.
    }
}
