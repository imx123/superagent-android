package superagent.android.phone

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowManager
import superagent.android.BuildConfig
import android.widget.*
import kotlinx.serialization.json.*
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors
import superagent.android.memory.candidate.MemoryInstallationStore
import superagent.android.nativecapability.NativeToolsActivity
import superagent.android.node.*

/** Private foreground task UI. Launcher parameters never supply data, approve a prompt, or start a transfer. */
class PhoneTaskActivity:StepBackActivity() {
    private lateinit var column:LinearLayout
    private lateinit var sources:PhoneSources
    private val prefs by lazy{ getSharedPreferences("phone-task-ui-1",MODE_PRIVATE) }
    private val wireInUse=java.util.concurrent.atomic.AtomicReference<PhoneTrialWire?>(null)
    private val io=Executors.newSingleThreadExecutor()
    private val ui=Handler(Looper.getMainLooper())
    @Volatile private var visible=false
    private var epoch=0
    private var confirming=false
    private var busy=false
    @Volatile private var page="home"
    @Volatile private var current=""
    private var selectedTitles=mutableSetOf<String>()
    private var live:JsonObject?=null
    private lateinit var status:TextView
    private lateinit var question:EditText
    private lateinit var notice:CheckBox
    private lateinit var cal:CheckBox
    private lateinit var range:Spinner
    private fun dp(n:Int)=(resources.displayMetrics.density*n).toInt()
    private fun label(text:String)=TextView(this).apply{this.text=text;setPadding(0,dp(6),0,dp(6));column.addView(this)}
    private fun button(text:String,action:()->Unit)=Button(this).apply{this.text=text;filterTouchesWhenObscured=true;setOnClickListener { if(!busy) action() };column.addView(this)}
    private fun say(s:String){status.text=s}
    private fun time(t:Long)=DateFormat.getDateTimeInstance(DateFormat.SHORT,DateFormat.SHORT).format(Date(t))
    private fun envelope()=NodeCredentialStore(this).read()?:error("先在节点连接页保存配对凭据。")
    private fun installation()=MemoryInstallationStore.open(this).read()?:error("先在「安装公钥登记」生成并登记安装公钥。")
    private fun identity(n:NodeEnrollment)=listOf(n.nodeId,n.endpoint.trimEnd('/'),n.tlsFingerprint.orEmpty(),installation().installationId,installation().keyId).joinToString("\n")
    override fun onCreate(state:Bundle?){super.onCreate(state)
        if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        sources=PhoneSources(applicationContext)
        val scroll=ScrollView(this)
        column=LinearLayout(this).apply{orientation=LinearLayout.VERTICAL;setPadding(dp(18),dp(16),dp(18),dp(24));filterTouchesWhenObscured=true}
        scroll.addView(column);setContentView(scroll)
        // API 35+ enforces edge-to-edge. Preserve scrollable controls above system bars and IME.
        scroll.setOnApplyWindowInsetsListener { v,i ->
            if(android.os.Build.VERSION.SDK_INT>=30){val b=i.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.ime());v.setPadding(b.left,b.top,b.right,b.bottom)}
            else @Suppress("DEPRECATION") v.setPadding(i.systemWindowInsetLeft,i.systemWindowInsetTop,i.systemWindowInsetRight,i.systemWindowInsetBottom)
            i
        }
        val restore=state?.getString("task")
        if(restore!=null && restore in ids()) detail(restore,false) else home()
    }
    override fun onSaveInstanceState(out:Bundle){super.onSaveInstanceState(out);if(page=="detail" && current.isNotBlank())out.putString("task",current)}
    override fun onResume(){super.onResume();visible=true;if(page=="home")home() else if(page=="detail")detail(current)}
    override fun onPause(){visible=false;wireInUse.get()?.cancel();epoch++;busy=false;ui.removeCallbacksAndMessages(null);selectedTitles.clear();super.onPause()}
    override fun onDestroy(){io.shutdownNow();super.onDestroy()}
    override fun previousStep(){if(page!="home")home() else finish()}
    private fun startPage(key:String){page=key;epoch++;busy=false;ui.removeCallbacksAndMessages(null);column.removeAllViews()}
    private fun home(){
        startPage("home");current="";live=null
        label("我的手机任务").textSize=25f
        label("数据由这台手机提供；不需要启动 Android Worker。预览前不外发记录。")
        label("通知："+sources.notificationStatus()+"\n日历："+sources.calendarStatus())
        button("设置通知 App 和日历"){startActivity(Intent(this,NativeToolsActivity::class.java))}
        button("Windows 节点配对 / 网络设置"){startActivity(Intent(this,NodeConnectionActivity::class.java))}
        button("安装公钥登记"){startActivity(Intent(this,superagent.android.local.intent.WorkIntentActivity::class.java))}
        question=EditText(this).apply{hint="问一个需要手机数据的问题";maxLines=5;setText(prefs.getString("draft",""));column.addView(this)}
        notice=CheckBox(this).apply{text="取所选 App 的通知（默认只有 App 和时间）";column.addView(this)}
        cal=CheckBox(this).apply{text="取所选日历的事件实例（标题、时段、全天）";column.addView(this)}
        range=Spinner(this).apply{adapter=ArrayAdapter(this@PhoneTaskActivity,android.R.layout.simple_spinner_dropdown_item,listOf("前后 1 小时","前后 6 小时","前后 24 小时"));column.addView(this)}
        button("可选：单条挑选公开通知标题"){pickTitles()}
        button("保存本地草稿（未同步）"){prefs.edit().putString("draft",question.text.toString().take(2000)).apply();say("草稿已保存在手机，不会自行同步。")}
        button("预览任务，再确认发送"){if(!notice.isChecked&&!cal.isChecked)prepareRouter() else prepare()}
        status=label("")
        label("最近任务").textSize=20f
        ids().forEach{id->button((prefs.getString("label:$id","任务")?:"任务")+" · "+id.take(8)){detail(id)}}
    }
    private fun ids()=prefs.getString("ids","").orEmpty().split(',').filter{it.isNotEmpty()}
    private fun pickTitles(){
        if(!notice.isChecked||!sources.listenerAllowed()){say("先勾选通知并授予系统通知访问。");return}
        val records=sources.activeRecords().take(12)
        if(records.isEmpty()){say("当前有界缓存里没有可选记录。");return}
        val dialog=AlertDialog.Builder(this).setTitle("逐条点选，只在点击时读取公开标题").setItems(
            records.map{it.packageName+" · "+time(it.postedAtMillis)}.toTypedArray()){_,i->
              val d=records[i];val t=sources.title(d)
              if(t==null||d.localKey==null){say("仅支持系统标为公开的提醒、日历或交通标题；私密、疑似验证码和已移除的记录不会读取或外发。");return@setItems}
              confirm("仅选这一条标题",d.packageName+"\n"+t+"\n尚未外发；最终预览可取消。","加入本次预览"){selectedTitles.add(d.localKey);say("已选 "+selectedTitles.size+" 条公开标题。")}
          }.setNegativeButton("取消",null).create();protect(dialog)
    }
    private fun protect(dialog: AlertDialog) {
        confirming = true
        dialog.setOnDismissListener { confirming = false }
        if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        dialog.show()
        if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) {
            dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.filterTouchesWhenObscured = true
    }
    private fun confirm(title:String,message:String,yes:String,act:()->Unit){
        val whenShown=epoch
        val d=AlertDialog.Builder(this).setTitle(title).setMessage(message).setNegativeButton("取消",null).setPositiveButton(yes){_,_->if(visible&&epoch==whenShown&&!busy)act()}.create();protect(d)
    }
    private fun checkLan(n:NodeEnrollment):Boolean {
        if(!PhoneLanAccess.missing(this,n.endpoint))return true
        say("直连局域网需要系统本地网络权限；授权后请重新预览或刷新。")
        PhoneLanAccess.request(this);return false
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
                        else->"连接未证实（离线、TLS 或局域网权限）；未把旧结果当成最新，也不会自动重发。"
                    };say(msg)
                }
            }
        }
    }
    private fun <T> using(n:NodeEnrollment,block:(PhoneTrialWire)->T):T = PhoneTrialWire(n).use { wire ->
        wireInUse.set(wire)
        try {require(visible){"页面已离开，未发起传输"};block(wire)} finally{wireInUse.compareAndSet(wire,null)}
    }
    private fun prepareRouter(){
        val q=question.text.toString().trim()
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
        for(old in all.drop(32))for(field in listOf("label","owner","target","source","checked","phase"))edit.remove("$field:$old")
        return edit.commit()
    }
    private fun prepare(){
        val q=question.text.toString().trim()
        if(q.isEmpty()||q.length>2000){say("请输入 1–2000 字的任务。");return}
        val n=runCatching{envelope()}.getOrElse{say("尚未配对或本机凭据不可读");return}
        if(!checkLan(n))return
        val takeN=notice.isChecked;val takeC=cal.isChecked;val h=listOf(1,6,24)[range.selectedItemPosition]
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
                        require(visible && page=="detail" && current==id){"页面已经离开，不外发。"}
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
    private fun detail(id:String,refresh:Boolean=true){
        startPage("detail");current=id;live=null
        label(prefs.getString("label:$id","任务").orEmpty()).textSize=23f
        label("任务 "+id+"\n"+prefs.getString("source:$id","未记录来源范围"))
        button("返回列表"){home()}
        button("从 Windows 刷新本单"){read()}
        val checked=prefs.getLong("checked:$id",0)
        status=label(if(checked==0L)"本机已保存编号，主控状态待核对。" else "上次核对："+time(checked)+"（缓存，仅供参考）："+prefs.getString("phase:$id","未知")+"；正在等待新回执。")
        if(refresh && visible)read()
    }
    private fun read(){
        val n=runCatching{envelope()}.getOrElse{say("未配对或无法读取凭据");return}
        if(!checkLan(n))return
        act("read",buildJsonObject{},false)
    }
    private fun act(action:String,values:JsonObject,mutating:Boolean){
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
        }){show(it)}
    }
    private fun sendWork(w:JsonObject,op:String,text:String){
                val title=if(op=="reply")"发送本条回复" else "停止这个 Worker（不停止其他工单）"
                confirm(title,w.string("title")+"\n"+w.string("assignment")+"\n"+text,"确认"){
                    act(op,buildJsonObject{
                        for(k in listOf("ticket","assignment","generation"))put(k,w.getValue(k))
                        if(op=="reply")put("text",text)
                    },true)
                }
            }
    private fun show(j:JsonObject){
        detail(current,false);live=j
        val phase=j.string("phase")
        val word=mapOf("reading" to "主控已接收，M4 正在读取","ready" to "数据任务已完成，可另行交办","router" to "Router 已接收，见下方实际进度","done" to "Router 已完成本回合","stopped" to "已停止本地后续或已获节点停止回执","unknown" to "结果未确认，不会自动重跑","forwarding" to "DSH 投递待确认","failed" to "失败")[phase]?:phase
        prefs.edit().putLong("checked:$current",System.currentTimeMillis()).putString("phase:$current",word).apply()
        say("最近核对："+time(System.currentTimeMillis())+"\n"+word+"\n"+j.string("note"))
        if(j.string("routerState").isNotBlank()) label("Windows：${j.string("routerState")}   ${j.string("project")} ${j.string("ticket")}")
        for((k,title) in listOf("result" to "本次手机数据答案","routerResult" to "Router 实际答复","report" to "本任务的工作报告"))if(j.string(k).isNotBlank())label(title+"\n"+j.string(k))
        if(phase=="ready"){
            val field=EditText(this).apply{hint="另行交给 Windows DSH 的指令（不带原始数据或上方答案）";column.addView(this)}
            val counts=j.string("counts")
            val share=CheckBox(this).apply{text="附上这次的两项记录数量（不含 App、标题或正文）："+counts;isChecked=false;column.addView(this)}
            button("预览后续指令"){val instruction=field.text.toString().trim();if(instruction.isBlank()||instruction.length>2000){say("请输入 1–2000 字的指令");return@button}
                confirm("交给 Windows 的共享 Router","以下是你另行写的指令；可由该部署配置的 Router、PM 和 Worker 处理。手机原始记录不会随行。"+(if(share.isChecked)"\n仅附带这些计数（将进入共享历史）："+counts else "")+"\n\n"+instruction,"确认交办"){
                    act("forward",buildJsonObject{put("instruction",instruction);if(share.isChecked)put("counts",counts)},true)
                }
            }
        }
        if(j["workFinished"]?.jsonPrimitive?.booleanOrNull==true)label("主控已记录工单结束；以报告和实际状态为准。")
        for(row in (j["work"] as? JsonArray).orEmpty()){
            val w=row.jsonObject
            label("当前工单："+w.string("title")+" · "+w.string("state")+"\n"+w.string("question"))
            val input=EditText(this).apply{hint="回复或补充本工单";column.addView(this)}
            button("回复本工单"){val text=input.text.toString().trim();if(text.length in 1..2000)sendWork(w,"reply",text) else say("请输入 1–2000 字。")}
            button("停止这个 Worker"){sendWork(w,"stop-work","主控将核对当前代际；接收停止请求不等于执行已结束。")}
        }
        val prop=j["proposal"] as? JsonObject
        if(prop!=null) for((cmd,title) in listOf("approve" to "确认转交","decline" to "拒绝提议")){
            button(title){confirm(title,prop.string("text"),title){act(cmd,buildJsonObject{put("proposal",prop.string("id"))},true)}}
        }
        if(phase=="reading"||j["turn"]!=null)button("停止本次读取／当前独占回合"){
            confirm("只停止本次操作","已送达服务端的数据无法收回；不停止其他任务。","确认停止"){
                act("stop",buildJsonObject{j["turn"]?.let{put("turn",it)}},true)
            }
        }
        if(phase in setOf("reading","router","forwarding")&&visible)scheduleRefresh(epoch)
    }
    private fun scheduleRefresh(token:Int) {
        ui.postDelayed({
            if(visible && epoch==token && page=="detail") {
                if(!busy && !confirming && (currentFocus as? EditText)?.text.isNullOrEmpty()) read() else scheduleRefresh(token)
            }
        },8000)
    }
}
