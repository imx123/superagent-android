package superagent.android.phone

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.provider.Settings
import kotlinx.serialization.json.*
import superagent.android.nativecapability.*
import java.util.TimeZone

internal class PhoneSources(val context:Context) {
    val choices=NativeCapabilityStore(context)
    private val calendar=DeviceCalendarStore(context)
    fun listenerAllowed():Boolean=runCatching {
        val name=ComponentName(context,HostNotificationListenerService::class.java)
        if(Build.VERSION.SDK_INT>=27)context.getSystemService(NotificationManager::class.java).isNotificationListenerAccessGranted(name)
        else Settings.Secure.getString(context.contentResolver,"enabled_notification_listeners").orEmpty().split(':').any { ComponentName.unflattenFromString(it)==name }
    }.getOrDefault(false)
    fun notificationStatus()=when {
        !listenerAllowed()->"未授权／已撤回"
        HostNotificationListenerState.status!=NotificationListenerStatus.CONNECTED->"有权限，监听器未连接"
        choices.notificationPackages().isEmpty()->"尚未选 App"
        else->"已连接："+choices.notificationPackages().sorted().joinToString()
    }
    fun calendarStatus()=when {
        !calendar.hasReadPermission()->"未授权／已撤回"
        choices.selectedCalendarId<=0->"尚未选日历"
        else->"已授权；日历 #"+choices.selectedCalendarId
    }
    fun activeRecords()=HostNotificationListenerState.buffer.snapshot().asReversed().filter { it.packageName in choices.notificationPackages() }
    fun title(d:NotificationDigest)=if(listenerAllowed()&&d.packageName in choices.notificationPackages())
        HostNotificationListenerState.service?.selectedPublicTitle(d) else null
    fun capture(notifications:Boolean,cal:Boolean,at:Long,hours:Int,titles:Set<String>):JsonObject {
        require(notifications||cal) { "选择至少一种数据源" }
        val span=hours.coerceIn(1,24)*3_600_000L
        val from=at-span;val to=at+span
        val apps=if(notifications)choices.notificationPackages().sorted() else emptyList()
        val cid=if(cal)choices.selectedCalendarId else 0
        if(notifications) require(listenerAllowed()&&HostNotificationListenerState.status==NotificationListenerStatus.CONNECTED&&apps.isNotEmpty()&&apps.size<=8) { "通知授权或监听器不可用；请连接并选 1–8 个 App" }
        if(cal)require(calendar.readableCalendar(cid)) { "日历未选择或读取权限已撤回" }
        val n=if(notifications)activeRecords().filter { it.postedAtMillis in from..at }.distinctBy { it.localKey to it.postedAtMillis } else emptyList()
        val events=if(cal)calendar.events(cid,from,to,13)?:error("日历读取失败，不等于没有事件") else emptyList()
        return buildJsonObject {
            put("from",from);put("to",to);put("zone",TimeZone.getDefault().id);put("apps",buildJsonArray{ apps.forEach { add(it) } })
            put("calendar",cid);put("truncatedN",n.size>12 || (notifications && HostNotificationListenerState.buffer.snapshot().size>=HostNotificationListenerState.buffer.capacity));put("truncatedC",events.size>12)
            put("notices",buildJsonArray{n.take(12).forEach { d->add(buildJsonArray {
                add(d.packageName);add(d.postedAtMillis)
                if(d.localKey in titles) add(title(d)?:error("所选通知标题不可读或已变化，请重新预览"))
            }) }})
            put("events",buildJsonArray{events.take(12).forEach{ e->add(buildJsonArray {
                add(e.startMillis);add(e.endMillis);add(PhoneSourceRules.calendarTitle(e.title));add(e.allDay)
            }) }})
        }
    }
}
