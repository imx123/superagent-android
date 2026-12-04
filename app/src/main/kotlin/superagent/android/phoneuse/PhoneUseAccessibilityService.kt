package superagent.android.phoneuse

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo

/**
 * The accessibility service of the controlled phone use of this device.
 *
 * The platform binds this service only after the user of this device turned it on by hand in
 * the system settings, and it binds it with its own permission, so no other app can bind it and
 * no other app can hand it a command. The service takes no command from anybody: it has no
 * binder of its own, it answers no intent and it reads nothing from the intent that binds it.
 *
 * The service holds no policy, no session and no target. It is the eyes and the one narrow hand
 * of the engine of the phone use: it hands the windows of the default display as the platform
 * orders them, and it performs the two actions the engine asks for. Every decision is made by
 * [PhoneUseEngine] through the gateway of the policy before and after an action.
 *
 * The service never reads an event. An event of the platform is not used as a trigger of
 * anything: an observation is taken when a session asks for one, and never because the screen
 * changed.
 */
class PhoneUseAccessibilityService : AccessibilityService() {

    /** True while the platform really bound this service. */
    @Volatile
    private var connected = false

    override fun onServiceConnected() {
        super.onServiceConnected()
        connected = true
        PhoneUseServiceHolder.attach(this)
    }

    override fun onUnbind(intent: Intent?): Boolean {
        connected = false
        PhoneUseServiceHolder.detach(this)
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        PhoneUseServiceHolder.detach(this)
        super.onDestroy()
    }

    /**
     * The windows of the default display, topmost first, as the platform hands them.
     *
     * The result is null when the service is not bound or when the platform refuses the read,
     * so a caller can never tell an empty screen from a screen it may not look at.
     */
    internal fun defaultDisplayWindows(): List<AccessibilityWindowInfo>? {
        if (!connected) return null
        return runCatching { windows }.getOrNull()
    }

    /** An event of the platform is never read: nothing is triggered by a change of the screen. */
    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    /** The service has no feedback of its own, so there is nothing to interrupt. */
    override fun onInterrupt() = Unit
}

/**
 * The service of the phone use that is bound right now.
 *
 * The holder lives in the memory of this process. It is the only way the engine reaches the
 * service, so the service is reachable from the code of this app alone. The holder holds no
 * session, no target and no allow: when the platform unbinds the service, the holder forgets
 * it, and every observation and every allow of the user of this device is dropped with it, so a
 * service that is turned off and on again starts from nothing.
 */
internal object PhoneUseServiceHolder {

    /** The service that is bound right now, or null when none is. */
    @Volatile
    private var service: PhoneUseAccessibilityService? = null

    /** The generation of the binding, so a stale detach never forgets a newer binding. */
    private val lock = Any()

    /** True while the platform really bound the service of the phone use. */
    val isBound: Boolean get() = service != null

    /** The bound service, or null when the platform bound none. */
    fun bound(): PhoneUseAccessibilityService? = service

    /** Remembers the service the platform bound. */
    fun attach(bound: PhoneUseAccessibilityService) {
        synchronized(lock) { service = bound }
        PhoneUseHost.onServiceChanged()
    }

    /** Forgets the service the platform unbound. */
    fun detach(bound: PhoneUseAccessibilityService) {
        synchronized(lock) {
            if (service === bound) service = null
        }
        PhoneUseHost.onServiceChanged()
    }
}
