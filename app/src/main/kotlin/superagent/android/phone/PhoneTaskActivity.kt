package superagent.android.phone

import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import kotlinx.serialization.json.*
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors
import superagent.android.memory.candidate.MemoryInstallationStore
import superagent.android.nativecapability.NativeToolsActivity
import superagent.android.nativecapability.TrialSourcesActivity
import superagent.android.nativeschedule.LocalReminderActivity
import superagent.android.node.*
import superagent.android.phoneuse.PhoneUseControlActivity
import superagent.android.policy.PolicyManagementActivity

/** Private foreground task UI. Launcher parameters never supply data, approve a prompt, or start a transfer. */
class PhoneTaskActivity : TrialActivity() {
    private lateinit var sources:PhoneSources
    private val prefs by lazy{ getSharedPreferences("phone-task-ui-1",MODE_PRIVATE) }
    private val wireInUse=java.util.concurrent.atomic.AtomicReference<PhoneTrialWire?>(null)
    private val io=Executors.newSingleThreadExecutor()
    private val ui=Handler(Looper.getMainLooper())
    @Volatile private var visible=false
    private var epoch=0
    private val recovery = TrialReadRecovery()
    private var pendingRead: Runnable? = null
    private var nodeObserver: AutoCloseable? = null
    private var nodeState = NodeConnectionService.snapshot()
    private var busy by mutableStateOf(false)
    private val pageState = mutableStateOf(TrialPage.Tasks)
    private var page: TrialPage
        get() = pageState.value
        set(value) { pageState.value = value }
    @Volatile private var current = ""
    private var screenId by mutableStateOf<String?>(null)
    private var status by mutableStateOf("")
    private var draft by mutableStateOf("")
    private var useNotifications by mutableStateOf(false)
    private var useCalendar by mutableStateOf(false)
    private var hours by mutableIntStateOf(1)
    private var notificationStatus by mutableStateOf("")
    private var calendarStatus by mutableStateOf("")
    private var pairingStatus by mutableStateOf("未配对")
    private var pairingState by mutableStateOf(WorkState.Unconfirmed)
    private var recent by mutableStateOf(emptyList<TrialRecent>())
    private var selectedTitles by mutableStateOf(emptySet<String>())
    private var live by mutableStateOf<JsonObject?>(null)
    private var modal by mutableStateOf<TrialModal?>(null)
    private var followup by mutableStateOf("")
    private var shareCounts by mutableStateOf(false)
    private val replies = mutableStateMapOf<String, String>()
    private fun say(s: String) { status = s }
    private fun time(t:Long)=DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT).format(Date(t))
    private fun clock(t:Long)=DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(t))
    private fun envelope()=NodeCredentialStore(this).read()?:error("先在「配对 Windows」连接电脑。")
    private fun installation()=MemoryInstallationStore.open(this).read()?:error("先在「安装公钥登记」生成并登记安装公钥。")
    private fun identity(n:NodeEnrollment)=listOf(n.nodeId,n.endpoint.trimEnd('/'),n.tlsFingerprint.orEmpty(),installation().installationId,installation().keyId).joinToString("\n")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        sources = PhoneSources(applicationContext)
        draft = prefs.getString("draft", "").orEmpty()
        val restore = savedInstanceState?.getString("task")
        if (restore != null && restore in ids()) detail(restore, false) else home()
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    modal != null -> modal = null
                    page != TrialPage.Tasks -> home()
                    else -> finish()
                }
            }
        })
        setContent {
            TrialTheme {
                val id = screenId
                val phaseKey = live?.string("phase")?.takeIf { it.isNotBlank() }
                    ?: id?.let { prefs.getString("phaseKey:$it", "") }.orEmpty()
                val (phaseState, phaseWord) = trialPhaseState(phaseKey)
                PhoneTrialScreen(
                    page = page,
                    id = id,
                    title = id?.let { taskLabel(it) },
                    scope = id?.let { prefs.getString("source:$it", "未记录来源范围") },
                    recent = recent,
                    route = pairingStatus,
                    routeState = pairingState,
                    noticeStatus = notificationStatus,
                    calendarStatus = calendarStatus,
                    status = status,
                    busy = busy,
                    draft = draft,
                    notice = useNotifications,
                    calendar = useCalendar,
                    hours = hours,
                    selectedTitles = selectedTitles.size,
                    modal = modal,
                    live = live,
                    fields = id?.let(::fieldsOf).orEmpty(),
                    scans = id?.let(::scansOf).orEmpty(),
                    phase = phaseState,
                    phaseWord = phaseWord,
                    followup = followup,
                    shareCounts = shareCounts,
                    replies = replies,
                    events = TrialActions(
                        draft = { draft = it },
                        notification = {
                            useNotifications = it
                            if (!it) selectedTitles = emptySet()
                        },
                        calendar = { useCalendar = it },
                        hours = { hours = it },
                        pickTitles = ::pickTitles,
                        saveDraft = {
                            prefs.edit().putString("draft", draft.take(2000)).apply()
                            say("草稿已保存在手机，不会自行同步。")
                        },
                        preview = { if (useNotifications || useCalendar) prepare() else prepareRouter() },
                        sources = { go(TrialSourcesActivity::class.java) },
                        installation = { go(superagent.android.local.intent.WorkIntentActivity::class.java) },
                        policy = { go(PolicyManagementActivity::class.java) },
                        reminder = { go(LocalReminderActivity::class.java) },
                        phoneUse = { go(PhoneUseControlActivity::class.java) },
                        setup = { go(PhonePairActivity::class.java) },
                        tools = { go(NativeToolsActivity::class.java) },
                        memory = { startPage(TrialPage.Memory) },
                        open = { detail(it) }, home = ::home,
                        newTask = { startPage(TrialPage.NewTask); say("") },
                        settings = { startPage(TrialPage.Settings); say("") },
                        refresh = { read(requestGrant = true) },
                        dismiss = { modal = null },
                        followup = { followup = it }, shareCounts = { shareCounts = it }, forward = ::forward,
                        reply = { key, text -> replies[key] = text },
                        sendReply = ::sendReply,
                        stopWork = { sendWork(it, "stop-work", "主控将核对当前代际；接收停止请求不等于执行已结束。") },
                        proposal = ::proposal, stop = ::stop,
                    ),
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (page == TrialPage.Detail && current.isNotBlank()) outState.putString("task", current)
    }

    override fun onResume() {
        super.onResume()
        visible = true
        NodeConnectionService.resumeFromForeground(this)
        nodeObserver = NodeConnectionService.observe { observed ->
            if (visible) {
                nodeState = observed
                updatePairingStatus()
            }
        }
        if (page == TrialPage.Detail) read() else updateChrome()
    }

    override fun onPause() {
        visible = false
        nodeObserver?.close(); nodeObserver = null
        cancelPendingRead()
        wireInUse.get()?.cancel()
        epoch++
        busy = false
        modal = null
        ui.removeCallbacksAndMessages(null)
        selectedTitles = emptySet()
        super.onPause()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    private fun go(target: Class<*>) {
        if (!busy) startActivity(Intent(this, target))
    }

    private fun startPage(key: TrialPage) {
        wireInUse.get()?.cancel()
        page = key
        cancelPendingRead()
        epoch++
        busy = false
        modal = null
        ui.removeCallbacksAndMessages(null)
    }

    private fun taskLabel(id: String) = prefs.getString("label:$id", "任务").orEmpty()

    private fun updateChrome() {
        notificationStatus = sources.notificationStatus()
        calendarStatus = sources.calendarStatus()
        updatePairingStatus()
        recent = ids().map { id ->
            val key = prefs.getString("phaseKey:$id", "").orEmpty()
            val (state, word) = trialPhaseState(key)
            val checked = prefs.getLong("checked:$id", 0)
            TrialRecent(id, taskLabel(id), trialPhaseLabel(key), state, word, if (checked == 0L) "" else time(checked))
        }
    }

    /** The slip's fields: what the phone itself recorded about this task. */
    private fun fieldsOf(id: String): List<SlipField> {
        val created = prefs.getLong("created:$id", 0)
        val checked = prefs.getLong("checked:$id", 0)
        return listOf(
            SlipField("单号", id.take(8)),
            SlipField("记录时间", if (created == 0L) "未记录" else time(created)),
            SlipField("上次核对", if (checked == 0L) "尚未核对" else time(checked)),
        )
    }

    /** The slip's scans: what happened, in the order the phone learned it. Nothing here is invented. */
    private fun scansOf(id: String): List<SlipScan> {
        val scans = mutableListOf<SlipScan>()
        val created = prefs.getLong("created:$id", 0)
        val checked = prefs.getLong("checked:$id", 0)
        val key = prefs.getString("phaseKey:$id", "").orEmpty()
        val (state, _) = trialPhaseState(key)
        if (created > 0) scans += SlipScan(clock(created), "本机已记录任务编号")
        if (checked > 0) scans += SlipScan(
            clock(checked),
            trialPhaseLabel(key),
            when (state) {
                WorkState.Flag -> ScanTone.Flag
                WorkState.Live -> ScanTone.Current
                else -> ScanTone.Plain
            },
        )
        val view = live
        if (view != null) {
            val windows = listOf("routerState", "project", "ticket").map(view::string).filter(String::isNotBlank).joinToString(" / ")
            if (windows.isNotBlank()) scans += SlipScan("当前", "Windows · $windows")
            if (view["workFinished"]?.jsonPrimitive?.booleanOrNull == true) {
                scans += SlipScan("当前", "主控已记录工单结束；以报告和实际状态为准。")
            }
        }
        return scans
    }

    private fun updatePairingStatus() {
        val paired = runCatching { NodeCredentialStore(this).readMeta() != null }
        pairingStatus = paired.fold(
            onSuccess = { if (it) "Windows 配对已保存 · " + nodeState.status else "Windows 未配对" },
            onFailure = { "Windows 配对配置无效" },
        )
        pairingState = paired.fold(
            onSuccess = { if (it) WorkState.Live else WorkState.Flag },
            onFailure = { WorkState.Unconfirmed },
        )
    }

    private fun home() {
        startPage(TrialPage.Tasks)
        current = ""
        screenId = null
        live = null
        say("")
        updateChrome()
    }
    private fun ids()=prefs.getString("ids","").orEmpty().split(',').filter{it.isNotEmpty()}.distinct()
    private fun pickTitles() {
        if (!useNotifications || !sources.listenerAllowed()) {
            say("先选择通知来源并授予系统通知访问。")
            return
        }
        val records = sources.activeRecords().take(12)
        if (records.isEmpty()) {
            say("当前有界缓存里没有可选记录。")
            return
        }
        modal = TrialModal.Choices("选择一条公开通知标题", records.map {
            it.packageName + " · " + time(it.postedAtMillis)
        }) { i ->
            if (!visible || busy || !useNotifications) return@Choices
            val d = records[i]
            val t = sources.title(d)
            if (t == null || d.localKey == null) {
                say("仅支持系统标为公开的提醒、日历或交通标题；私密、疑似验证码和已移除的记录不会读取或外发。")
                return@Choices
            }
            confirm("仅选这一条标题", d.packageName + "\n" + t + "\n尚未外发；最终预览可取消。", "加入本次预览") {
                selectedTitles = selectedTitles + d.localKey
                say("已选 " + selectedTitles.size + " 条公开标题。")
            }
        }
    }

    private fun confirm(title: String, message: String, yes: String, act: () -> Unit) {
        val whenShown = epoch
        modal = TrialModal.Confirm(title, message, yes) {
            if (visible && epoch == whenShown && !busy) act()
        }
    }
    private fun checkLan(n:NodeEnrollment, requestGrant: Boolean = true):Boolean {
        if(!PhoneLanAccess.missing(this,n.endpoint))return true
        say("直连局域网需要系统本地网络权限；授权后请重新预览或刷新。")
        if (requestGrant) PhoneLanAccess.request(this)
        return false
    }
    private fun <T> work(block:()->T,ok:(T)->Unit){
        if(busy||!visible)return
        val expected=epoch;busy=true
        io.execute {
            val value=runCatching(block)
            runOnUiThread{if(!visible||epoch!=expected)return@runOnUiThread;busy=false
                value.fold(ok){e->
                    val msg=when(e){
                        is PhoneRefused->when(e.code){"trial_disabled"->"主控未开启试用数据入口";"not_found"->"主控未找到属于本安装的此单；不要自动重发";"signature_or_key_refused"->"安装签名或登记被拒绝";"recipient_changed","view_changed","proposal_changed"->"目标或任务已改变，请刷新后重新确认";else->"主控拒绝：${e.code.ifEmpty{e.status.toString()}}"}
                        is IllegalArgumentException,is IllegalStateException->e.message?.take(120)?:"配置或范围变化"
                        else->if (NodeTls.trustFailure(e)) "证书验证失败，已停止自动查询；请与 Windows 核对证书。" else "连接未证实；不会自动重发任务或操作。"
                    }
                    // The write may have reached Windows. Reconcile by signed read of the SAME
                    // task only. Never replay a preview, submit, forward, reply, approval or stop.
                    if (page == TrialPage.Detail) {
                        live = null
                        modal = null
                        pendingRead?.let(ui::removeCallbacks); pendingRead = null
                        val delay = recovery.afterFailure(e)
                        if (delay != null) {
                            say("连接未证实；稍后自动按原编号查回，不重发任务。")
                            scheduleRefresh(epoch, delay)
                        } else say(msg)
                    } else say(msg)
                }
            }
        }
    }
    private fun <T> using(n:NodeEnrollment,block:(PhoneTrialWire)->T):T = PhoneTrialWire(n).use { wire ->
        wireInUse.set(wire)
        try {require(visible){"页面已离开，未发起传输"};block(wire)} finally{wireInUse.compareAndSet(wire,null)}
    }
    private fun prepareRouter(){
        val q=draft.trim()
        if(q.isEmpty()||q.length>2000){say("请输入 1–2000 字的任务，或者先勾选手机来源。");return}
        val n=runCatching{envelope()}.getOrElse{say("尚未配对或本机凭据不可读取");return}
        if(!checkLan(n))return
        work({identity(n) to using(n){it.policy()}}){(binding,target)->
            confirm("直接交给 Windows Router","未选择手机来源；不会读取通知或日历。以下指令会写入该 Windows 部署的共享历史，可由 Router、PM、Worker 处理。\n"+dest(target)+"\n\n"+q,"确认交办"){
                val id=UUID.randomUUID().toString()
                if(!remember(id,q,binding,target,"本单未附任何手机数据")){say("未能记录任务编号，未发送。");return@confirm}
                detail(id,false)
                work({
                    val paired=envelope();require(identity(paired)==binding){"配对已变化，未发送"}
                    using(paired){wire->
                        require(wire.policy()==target && visible && current==id){"目标或页面变化，未发送"}
                        wire.call(installation(),id,"start",System.currentTimeMillis(),buildJsonObject{put("target",target);put("instruction",q)})
                    }
                }){show(it)}
            }
        }
    }
    private fun remember(id:String,q:String,binding:String,target:String,scope:String):Boolean {
        val all=(listOf(id)+ids()).distinct()
        val edit=prefs.edit().putString("ids",all.take(32).joinToString(",")).putString("label:$id",q.take(24))
            .putString("owner:$id",binding).putString("target:$id",target).putString("source:$id",scope).remove("draft")
            .putLong("created:$id",System.currentTimeMillis())
        for(old in all.drop(32))for(field in listOf("label","owner","target","source","checked","phase","phaseKey","created"))edit.remove("$field:$old")
        if (!edit.commit()) return false
        draft = ""
        useNotifications = false
        useCalendar = false
        selectedTitles = emptySet()
        updateChrome()
        return true
    }
    private fun prepare(){
        val q=draft.trim()
        if(q.isEmpty()||q.length>2000){say("请输入 1–2000 字的任务。");return}
        val n=runCatching{envelope()}.getOrElse{say("尚未配对或本机凭据不可读");return}
        if(!checkLan(n))return
        val takeN=useNotifications;val takeC=useCalendar;val h=hours
        val titles=selectedTitles.toSet()
        say("正在前台核对处理目标并生成本次预览…")
        work({
            val binding=identity(n)
            val target=using(n){it.policy()}
            val at=System.currentTimeMillis()
            val facts=sources.capture(takeN,takeC,at,h,titles)
            Preview(binding,target,at,facts)
        }){v->
            // Exact range and normalized facts, not a hidden raw copy.
            val message="任务：$q\n\n"+dest(v.target)+"\n\n"+describe(v.facts)+"\n授权有效 3 分钟。快照只发给以上处理方；原始数据不会放进 DSH 的共享历史。Windows 会保留可能引用原文的答案最多 14 天（下次访问或启动时清理）；已发不能撤回。"
            confirm("确认本次输入",message,"发送这份预览"){
                val id=UUID.randomUUID().toString()
                if(!remember(id,q,v.owner,v.target,summary(v.facts))){say("未能记录任务编号，未发送。");return@confirm}
                detail(id,false)
                work({
                    val now=System.currentTimeMillis();require(now in v.at..v.at+180000){"预览过期，未发送。"}
                    val nowNode=envelope();require(identity(nowNode)==v.owner){"配对或安装变化，未发送。"}
                    using(nowNode){wire->
                        require(wire.policy()==v.target){"目标变化，未发送。"}
                        require(sources.capture(takeN,takeC,v.at,h,titles)==v.facts){"授权或记录变化，未发送；请重新预览。"}
                        require(visible && page==TrialPage.Detail && current==id){"页面已经离开，不外发。"}
                        wire.call(installation(),id,"submit",v.at,buildJsonObject{
                          put("target",v.target);put("question",q);put("facts",v.facts);put("until",v.at+180000)
                        })
                    }
                }){show(it)}
            }
        }
    }
    private data class Preview(val owner:String,val target:String,val at:Long,val facts:JsonObject)
    private fun dest(target:String):String{
        val a=Json.parseToJsonElement(target).jsonArray.map{it.jsonPrimitive.content}
        return "Windows 主控：${a[0]}（${a[3]}）\n独立无工具读取：${a[2]} · ${a[1]}\nDSH 主节点：${a[3]} · ${a[4]}/${a[2]}（共享历史）"
    }
    private fun summary(f:JsonObject)="范围 "+time(f.string("from").toLong())+" 至 "+time(f.string("to").toLong())+" · "+f.string("zone")+"\n通知 "+f["notices"]!!.jsonArray.size+" 条 / App "+f["apps"]!!.jsonArray.joinToString{it.jsonPrimitive.content}+"；日历 #"+f.string("calendar")+" · "+f["events"]!!.jsonArray.size+" 个事件"
    private fun describe(f:JsonObject):String=buildString {
        append(summary(f))
        for(row in f["notices"]!!.jsonArray){val a=row.jsonArray;append("\n• ").append(a[0].jsonPrimitive.content).append(" ").append(time(a[1].jsonPrimitive.long));a.getOrNull(2)?.let{append(" · ").append(it.jsonPrimitive.content)}}
        for(row in f["events"]!!.jsonArray){val a=row.jsonArray;append("\n• ").append(a[2].jsonPrimitive.content).append(" · ").append(if(a[3].jsonPrimitive.boolean) superagent.android.nativecapability.PhoneSourceRules.allDayUtcRange(a[0].jsonPrimitive.long,a[1].jsonPrimitive.long) else time(a[0].jsonPrimitive.long)+" – "+time(a[1].jsonPrimitive.long))}
        if(f.string("truncatedN")=="true"||f.string("truncatedC")=="true")append("\n已达记录上限，不是完整列表。")
    }
    private fun detail(id: String, refresh: Boolean = true) {
        if (id !in ids()) return
        startPage(TrialPage.Detail)
        current = id
        screenId = id
        live = null
        followup = ""
        shareCounts = false
        replies.clear()
        val checked = prefs.getLong("checked:$id", 0)
        say(if (checked == 0L) "本机已保存编号，主控状态待核对。"
            else "上次核对：" + time(checked) + "（缓存，仅供参考）：" + prefs.getString("phase:$id", "未知") + "；正在等待新回执。")
        if (refresh && visible) read()
    }
    private fun read(requestGrant: Boolean = false){
        val n=runCatching{envelope()}.getOrElse{say("未配对或无法读取凭据");return}
        if(!checkLan(n, requestGrant))return
        act("read",buildJsonObject{},false)
    }
    private fun act(action:String,values:JsonObject,mutating:Boolean, acknowledged: () -> Unit = {}){
        val id=current
        val target=prefs.getString("target:$id","").orEmpty()
        val owner=prefs.getString("owner:$id","")
        val rev=live?.get("revision")
        if(mutating && rev==null)return
        work({
            val n=envelope();require(identity(n)==owner){"安装或配对已变化，拒绝读取／操作旧任务。"}
            using(n){wire->
                require(wire.policy()==target){"处理端点已改变，请勿沿用此授权。"}
                wire.call(installation(),id,action,System.currentTimeMillis(),buildJsonObject{
                    put("target",target);if(mutating)put("revision",rev!!);values.forEach{(k,v)->put(k,v)}
                })
            }
        }){ acknowledged(); show(it) }
    }
    private fun sendWork(w:JsonObject,op:String,text:String){
                val title=if(op=="reply")"发送本条回复" else "停止这个 Worker（不停止其他工单）"
                confirm(title,w.string("title")+"\n"+w.string("assignment")+"\n"+text,"确认"){
                    act(op,buildJsonObject{
                        for(k in listOf("ticket","assignment","generation"))put(k,w.getValue(k))
                        if(op=="reply")put("text",text)
                    },true) {
                        if (op == "reply" && replies[trialWorkKey(w)]?.trim() == text) replies.remove(trialWorkKey(w))
                    }
                }
            }
    private fun forward() {
        val view = live ?: return
        if (view.string("phase") != "ready") return
        val instruction = followup.trim()
        if (instruction.length !in 1..2000) { say("请输入 1–2000 字的指令"); return }
        val counts = view.string("counts")
        val share = shareCounts
        confirm("交给 Windows 的共享 Router",
            "以下是你另行写的指令；可由该部署配置的 Router、PM 和 Worker 处理。手机原始记录不会随行。" +
                (if (share) "\n仅附带这些计数（将进入共享历史）：$counts" else "") + "\n\n" + instruction,
            "确认交办") {
            act("forward", buildJsonObject {
                put("instruction", instruction)
                if (share) put("counts", counts)
            }, true)
        }
    }

    private fun sendReply(work: JsonObject) {
        val response = replies[trialWorkKey(work)].orEmpty().trim()
        if (response.length in 1..2000) sendWork(work, "reply", response) else say("请输入 1–2000 字。")
    }

    private fun proposal(proposal: JsonObject, approve: Boolean) {
        val title = if (approve) "确认转交" else "拒绝提议"
        confirm(title, proposal.string("text"), title) {
            act(if (approve) "approve" else "decline", buildJsonObject { put("proposal", proposal.string("id")) }, true)
        }
    }

    private fun stop() {
        val turn = live?.get("turn")
        confirm("只停止本次操作", "已送达服务端的数据无法收回；不停止其他任务。", "确认停止") {
            act("stop", buildJsonObject { turn?.let { put("turn", it) } }, true)
        }
    }

    private fun show(j: JsonObject) {
        val previous = live
        live = j
        if (j.string("phase") != "ready") { followup = ""; shareCounts = false }
        val keys = (j["work"] as? JsonArray).orEmpty().mapNotNull { (it as? JsonObject)?.let(::trialWorkKey) }.toSet()
        (replies.keys - keys).forEach { replies.remove(it) }
        // A new revision invalidates even a still-open proposal. A fresh tap/confirmation is required.
        if (previous != null && previous["revision"] != j["revision"]) modal = null
        val phase = j.string("phase")
        val word = trialPhaseLabel(phase)
        val now = System.currentTimeMillis()
        prefs.edit().putLong("checked:$current", now).putString("phase:$current", word).putString("phaseKey:$current", phase).apply()
        say("最近核对：" + time(now) + "\n" + word + j.string("note").let { if (it.isBlank()) "" else "\n$it" })
        ui.removeCallbacksAndMessages(null)
        recovery.reset()
        if (phase in setOf("reading", "router", "forwarding") && visible) scheduleRefresh(epoch)
    }

    private fun cancelPendingRead() {
        pendingRead?.let(ui::removeCallbacks)
        pendingRead = null
        recovery.reset()
    }

    private fun scheduleRefresh(token: Int, delay: Long = 8_000L) {
        pendingRead?.let(ui::removeCallbacks)
        val ticket = TrialReadTicket(current, token)
        val next = Runnable {
            pendingRead = null
            if (ticket.isCurrent(current, epoch, visible && page == TrialPage.Detail)) {
                if (!busy && modal == null && (live == null || followup.isBlank() && replies.values.none { it.isNotBlank() })) read()
                else scheduleRefresh(token)
            }
        }
        pendingRead = next
        ui.postDelayed(next, delay)
    }
}
