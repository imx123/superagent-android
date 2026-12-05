package superagent.android.nativecapability

import android.content.Context
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import superagent.android.local.LocalSessionId
import superagent.android.local.LocalTaskController
import superagent.android.memory.downlink.LocalApprovedMemoryTool
import superagent.android.worker.AndroidWorkerModelRouteMeta

/** A trusted, one-turn authorization. The model cannot set or broaden it. */
internal object LocalDeviceToolSwitch {
    private val lock = Any()

    enum class Access(val label: String) {
        CALENDAR_READ("读取已授权日历"),
        CALENDAR_WRITE("提出创建或修改日程（每次另行确认）"),
        FILE_READ("读取已授权文本文件"),
        FILE_WRITE("提出覆盖明确授权的文本文件（每次另行确认）"),
        APPROVED_MEMORY("检索本账号的已审核记忆"),
    }

    data class Binding(
        val route: AndroidWorkerModelRouteMeta,
        val calendar: Long,
        val writableCalendar: Long,
        val files: List<String>,
        val writableFiles: List<String>,
        val memoryScope: String?,
    ) {
        fun available(): Set<Access> = buildSet {
            if (calendar > 0) add(Access.CALENDAR_READ)
            if (writableCalendar > 0) add(Access.CALENDAR_WRITE)
            if (files.isNotEmpty()) add(Access.FILE_READ)
            if (writableFiles.isNotEmpty()) add(Access.FILE_WRITE)
            if (memoryScope != null) add(Access.APPROVED_MEMORY)
        }

        companion object {
            fun capture(context: Context, route: AndroidWorkerModelRouteMeta): Binding = Binding(
                route = route,
                calendar = if (DeviceCalendarStore(context).hasReadPermission())
                    NativeCapabilityStore(context).selectedCalendarId else 0L,
                writableCalendar = AgentResourceTools.calendarWriteConsentScope(context),
                files = AgentResourceTools.fileReadConsentScope(context),
                writableFiles = AgentResourceTools.fileWriteConsentScope(context),
                memoryScope = LocalApprovedMemoryTool.consentScope(context),
            )
        }
    }

    class Permit(val access: Set<Access>) {
        private val live = AtomicBoolean(true)
        fun get(): Boolean = live.get()
        fun close() { live.set(false) }
    }

    private var consent: Binding? = null
    private var selected: Set<Access> = emptySet()
    private var expires: Long = 0
    private var next = false
    private var active: Permit? = null
    private var controller: LocalTaskController? = null
    private var sessionId: LocalSessionId? = null
    val enabled: Boolean get() = synchronized(lock) { next }
    val attached: Boolean get() = synchronized(lock) { active?.get() == true }

    // The no-binding form is used by the isolated controller tests; the foreground path uses allow below.
    fun setEnabled(value: Boolean) {
        synchronized(lock) { next = value; consent = null; selected = emptySet() }
    }

    fun allow(bound: Binding, access: Set<Access>) {
        synchronized(lock) {
            selected = access.intersect(bound.available())
            consent = if (selected.isEmpty()) null else bound
            expires = SystemClock.elapsedRealtime() + 180_000
            next = selected.isNotEmpty()
        }
    }

    fun takeNext(bound: Binding? = null): Permit? = synchronized(lock) {
        val matches = consent == bound && (bound == null || SystemClock.elapsedRealtime() <= expires)
        val previouslySelected = selected
        consent = null
        selected = emptySet()
        if (!matches || !next) { next = false; return@synchronized null }
        next = false
        Permit(previouslySelected).also { active = it }
    }

    fun attach(owner: LocalTaskController, session: LocalSessionId, permit: Permit): Boolean = synchronized(lock) {
        if (active !== permit || !permit.get()) return@synchronized false
        controller = owner
        sessionId = session
        owner.grant(session)
        true
    }

    fun end(permit: Permit) {
        synchronized(lock) {
            if (active !== permit) return
            permit.close()
            revokeBound()
            active = null
        }
    }

    fun revoke() {
        synchronized(lock) {
            next = false
            consent = null
            selected = emptySet()
            active?.close()
            revokeBound()
        }
    }

    private fun revokeBound() {
        val owner = controller
        val session = sessionId
        controller = null
        sessionId = null
        if (owner != null && session != null) runCatching { owner.revoke(session) }
    }
}