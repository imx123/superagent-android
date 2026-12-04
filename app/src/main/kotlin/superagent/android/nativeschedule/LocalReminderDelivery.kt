package superagent.android.nativeschedule

import android.content.Context
import superagent.android.node.NodeProcess

/** What one delivery of a reminder did. */
internal sealed interface LocalReminderDeliveryResult {
    /** The platform took the notification of the reminder. */
    data object Delivered : LocalReminderDeliveryResult

    /** The notification could not be posted. The reminder is ended and it is not a delivery. */
    data class Undelivered(val reason: String) : LocalReminderDeliveryResult

    /**
     * The reminder was not delivered by this caller, because it is unknown, because it was
     * claimed before or because it already ended. The call has no effect on the reminder.
     */
    data object Skipped : LocalReminderDeliveryResult

    /** The store of the reminders could not be read or written. */
    data class Failed(val reason: String) : LocalReminderDeliveryResult
}

/**
 * The delivery of a reminder.
 *
 * The alarm of the platform and the work of the platform both hand a reminder to this
 * delivery, and they may hand it at the same moment. The durable claim of the store is what
 * makes the delivery happen exactly once: the first caller claims the reminder, posts its
 * notification and ends it, and every other caller finds the claim and does nothing.
 *
 * A reminder is recorded as delivered only when the platform really took its notification. A
 * notification that the person did not allow, or that the platform refused, ends the reminder
 * as undelivered with the reason, so the screen never says that a reminder was shown while
 * nothing was shown.
 */
internal object LocalReminderDelivery {

    /** The summary of a reminder whose notification the platform took. */
    const val SUMMARY_POSTED = "the notification was posted"

    /**
     * Delivers one reminder.
     *
     * @param fromWork true when the caller is the work of the platform, which does not cancel
     *   its own registration.
     */
    fun deliver(context: Context, reminderId: String, fromWork: Boolean): LocalReminderDeliveryResult {
        val store = try {
            LocalReminderScheduler.store(context)
        } catch (failure: RuntimeException) {
            return LocalReminderDeliveryResult.Failed(LocalReminderScheduler.REFUSED_STORE)
        }
        val now = System.currentTimeMillis()
        // A claim of a process that is gone is an ambiguous death: the reminder is ended and
        // it is never shown a second time.
        runCatching { store.abandonForeignClaims(NodeProcess.bootId, now) }
        val claim = try {
            store.claim(reminderId, NodeProcess.bootId, now)
        } catch (failure: RuntimeException) {
            return LocalReminderDeliveryResult.Failed(LocalReminderScheduler.REFUSED_STORE)
        }
        if (claim !is LocalReminderClaim.Claimed) {
            // The reminder is not waiting anymore, so nothing of it may still wait in the
            // platform. The call is idempotent.
            LocalReminderScheduler.disarm(context, reminderId, cancelWork = !fromWork)
            return LocalReminderDeliveryResult.Skipped
        }
        val record = claim.record
        val post = LocalReminderNotifier.post(context, record)
        val (state, summary) = when (post) {
            LocalReminderPost.Posted -> LocalReminderState.DELIVERED to SUMMARY_POSTED
            is LocalReminderPost.Denied -> LocalReminderState.UNDELIVERED to "notification-denied:" + post.reason
            is LocalReminderPost.Failed -> LocalReminderState.UNDELIVERED to "notification-failed:" + post.reason
        }
        val ended = try {
            store.finish(reminderId, NodeProcess.bootId, state, summary, System.currentTimeMillis())
        } catch (failure: RuntimeException) {
            false
        }
        LocalReminderScheduler.disarm(context, reminderId, cancelWork = !fromWork)
        if (!ended) return LocalReminderDeliveryResult.Failed(LocalReminderScheduler.REFUSED_STORE)
        return if (post is LocalReminderPost.Posted) {
            LocalReminderDeliveryResult.Delivered
        } else {
            LocalReminderDeliveryResult.Undelivered(summary)
        }
    }
}
