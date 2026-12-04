
package superagent.android.debug

import android.content.Context
import android.os.Bundle
import superagent.android.local.intent.WorkIntentQueue
import superagent.android.local.intent.WorkIntentPump
import superagent.android.nativecapability.DeviceCalendarStore
import superagent.android.nativecapability.HostNotificationListenerState
import superagent.android.nativecapability.LocalDeviceToolLedgers
import superagent.android.nativecapability.NativeCapabilityStore
import superagent.android.nativeschedule.LocalReminderScheduler
import superagent.android.nativeschedule.LocalReminderState
import superagent.android.permission.PermissionSyncStore
import superagent.android.phoneuse.PhoneUseHost
import superagent.android.policy.PolicyManagement

/** Read-only test status for platform actions that require Android or a real person. */
internal object Phase6AdbStatus {
    fun read(context: Context): Bundle = Bundle().apply {
        val settings = NativeCapabilityStore(context)
        val calendar = DeviceCalendarStore(context)
        putBoolean("calendar_read_granted", calendar.hasReadPermission())
        putBoolean("calendar_write_granted", calendar.hasWritePermission())
        putBoolean("calendar_selected", settings.selectedCalendarId > 0L)
        putInt("trusted_intent_targets", settings.hostEntries().size)
        putString("notification_listener", HostNotificationListenerState.status)
        putInt("notification_apps", settings.notificationPackages().size)
        putInt("selected_resources", settings.selectedResourceUris().size)
        val phone = PhoneUseHost.status()
        putBoolean("phone_use_service_bound", phone.serviceBound)
        putInt("phone_use_clicks_waiting", phone.pendingRequests)
        putString("phone_use_last_result", phone.lastOutcome)
        LocalDeviceToolLedgers.device.newest()?.let { putString("last_local_tool_status", it.status) }
        putBoolean("exact_alarms_available", LocalReminderScheduler.capability(context).exactAlarms)
        val reminders = runCatching { LocalReminderScheduler.store(context).all() }.getOrNull()
        putBoolean("reminder_state_readable", reminders != null)
        if (reminders != null) {
            putInt("reminders_waiting", reminders.count { it.state == LocalReminderState.SCHEDULED })
            putInt("reminders_delivered", reminders.count { it.state == LocalReminderState.DELIVERED })
            putInt("reminders_undelivered", reminders.count { it.state == LocalReminderState.UNDELIVERED })
        }

        val scope = runCatching { PolicyManagement.accountScope(context) }.getOrNull()
        putBoolean("node_is_paired", scope != null)
        putBoolean("work_intent_uploader", WorkIntentPump.hasUploader())
        if (scope != null) {
            runCatching { WorkIntentQueue.open(context, scope.endpointOrigin, scope.nodeId).summary() }.getOrNull()?.let {
                putInt("work_intents_waiting", it.pending)
                putInt("work_intents_accepted", it.accepted)
                putString("last_intent_dispatch", it.lastDispatch)
            }
            runCatching {
                PermissionSyncStore.open(context, scope.endpointOrigin, scope.nodeId).readOnlySnapshot()
            }.getOrNull()?.takeIf { it.readable }?.let {
                putLong("permission_pull_revision", it.pullCursor)
                putInt("permission_conflicts", it.conflicts.size)
            }
        }
    }
}
