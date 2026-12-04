package superagent.android.phoneuse

import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.util.TypedValue
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import superagent.android.BuildConfig

/**
 * The trusted screen of the controlled phone use of this device.
 *
 * The screen is not exported, it declares no intent filter and it reads nothing from the intent
 * that opens it, so everything on it comes from the taps of the person who holds the phone. No
 * model and no session opens this screen: a model has no way to start an authorization flow and
 * no way to say that the user pressed something.
 *
 * The screen does three things and nothing else:
 *
 * - it shows whether the accessibility service of the phone use is really enabled and bound, and
 *   it opens the system settings where the user turns it on by hand. The app can never turn the
 *   service on by itself;
 * - it shows the clicks that wait for the user and the clicks the user allowed, and it lets the
 *   user allow one exact resource of one exact app or withdraw an allow;
 * - it shows what the engine really did last, read only, so the user sees the real state of the
 *   background work and never a claim.
 */
class PhoneUseControlActivity : Activity() {

    private lateinit var column: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var pendingColumn: LinearLayout
    private lateinit var allowedColumn: LinearLayout
    private lateinit var noteView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        buildUi()
        render()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    // ------------------------------------------------------------------ ui

    private fun buildUi() {
        val padding = dp(20)
        column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
        }
        setContentView(ScrollView(this).apply {
            isFillViewport = true
            addView(column)
        })

        addHeading("受控手机使用")
        addNote(
            "先在系统设置开启服务，再在会话权限中选择目标应用。每次确认只允许指定会话点击该控件一次。",
        )

        addHeading("一、服务状态")
        statusView = addLabel("")
        addButton("打开系统无障碍设置（由你手动开启）") { openAccessibilitySettings() }
        addButton("刷新状态") { render() }

        addHeading("二、等待你确认的点击")
        pendingColumn = addColumn()

        addHeading("三、你已允许的点击")
        allowedColumn = addColumn()

        noteView = addLabel("")
    }

    private fun render() {
        val status = PhoneUseHost.status()
        val enabled = serviceEnabledInSettings()
        statusView.text = buildString {
            append("系统设置里已开启：").append(yesNo(enabled))
            append(" · 平台已绑定：").append(yesNo(status.serviceBound))
            append(" · 节点已装载策略：").append(yesNo(status.installed))
            append("\n等待确认的点击：").append(status.pendingRequests)
            append(" · 已允许的点击：").append(status.allowedClicks)
            append(" · 等待动作的观察：").append(status.waitingObservations)
            append("\n最近一次真实结果：").append(status.lastOutcome)
        }
        renderPending()
        renderAllowed()
    }

    private fun renderPending() {
        pendingColumn.removeAllViews()
        val pending = PhoneUseHost.approvals().pending()
        if (pending.isEmpty()) {
            pendingColumn.addView(noteText("暂无待确认的点击。"))
            return
        }
        pending.forEach { request ->
            pendingColumn.addView(TextView(this).apply {
                text = "会话 ${request.sessionId.take(64)} 请求点击\n${request.packageName}\n${request.resourceId}"
            })
            pendingColumn.addView(Button(this).apply {
                text = "允许此会话点击一次"
                setOnClickListener {
                    PhoneUseHost.approvals().answer(request.id, approved = true)
                    render()
                }
            })
            pendingColumn.addView(Button(this).apply {
                text = "拒绝"
                setOnClickListener {
                    PhoneUseHost.approvals().answer(request.id, approved = false)
                    render()
                }
            })
        }
    }

    private fun renderAllowed() {
        allowedColumn.removeAllViews()
        val allowed = PhoneUseHost.approvals().allowed()
        if (allowed.isEmpty()) {
            allowedColumn.addView(noteText("还没有允许任何点击。"))
            return
        }
        allowed.forEach { request ->
            allowedColumn.addView(TextView(this).apply { text = "会话 " + request.sessionId + "\n" + request.packageName + "\n" + request.resourceId })
            allowedColumn.addView(Button(this).apply {
                text = "撤回"
                setOnClickListener {
                    PhoneUseHost.approvals().withdraw(request.id)
                    render()
                }
            })
        }
    }

    /**
     * Opens the system settings where the user turns the accessibility service on by hand.
     *
     * This tap only opens that screen. The app can never grant itself the accessibility access.
     */
    private fun openAccessibilitySettings() {
        val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        try {
            startActivity(intent)
        } catch (failure: Exception) {
            noteView.text = "无法打开系统设置。"
        }
    }

    /** True when the system settings really list the service of the phone use as enabled. */
    private fun serviceEnabledInSettings(): Boolean = runCatching {
        val component = ComponentName(this, PhoneUseAccessibilityService::class.java)
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)
            .orEmpty()
            .split(':')
            .mapNotNull { ComponentName.unflattenFromString(it) }
        enabled.any { it == component }
    }.getOrDefault(false)

    // ------------------------------------------------------------------ widgets

    private fun addHeading(text: String) {
        column.addView(TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            setPadding(0, dp(16), 0, dp(6))
        })
    }

    private fun addNote(text: String) {
        column.addView(noteText(text))
    }

    private fun addLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        setPadding(0, dp(4), 0, dp(4))
        column.addView(this)
    }

    private fun addColumn(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        column.addView(this)
    }


    private fun addButton(text: String, onClick: () -> Unit) {
        column.addView(Button(this).apply {
            this.text = text
            setOnClickListener { onClick() }
        })
    }

    private fun noteText(text: String): TextView = TextView(this).apply {
        this.text = text
        setPadding(0, dp(2), 0, dp(2))
    }

    private fun yesNo(value: Boolean): String = if (value) "是" else "否"

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()
}
