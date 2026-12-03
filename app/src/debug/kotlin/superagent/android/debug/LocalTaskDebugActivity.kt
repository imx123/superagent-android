package superagent.android.debug

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowInsets
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread
import superagent.android.policy.PolicyLocalBridge

class LocalTaskDebugActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val status = TextView(this).apply { text = "运行合成会话，检查逐会话授权和撤权。" }
        val action = Button(this).apply { text = "运行权限隔离检查" }
        val padding = (20 * resources.displayMetrics.density).toInt()
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding, padding, padding)
            setOnApplyWindowInsetsListener { view, insets ->
                val top = if (Build.VERSION.SDK_INT >= 30) {
                    insets.getInsets(WindowInsets.Type.systemBars()).top
                } else {
                    @Suppress("DEPRECATION")
                    insets.systemWindowInsetTop
                }
                view.setPadding(padding, padding + top, padding, padding)
                insets
            }
            addView(action)
            addView(status)
        }
        setContentView(page)
        action.setOnClickListener {
            action.isEnabled = false
            status.text = "检查中…"
            thread(name = "local-session-isolation") {
                val summary = try {
                    val policy = PolicyLocalBridge.open(applicationContext)
                    val checks = runBlocking { SessionIsolationDemo.run(policy) }
                    val passed = checks.count { it.passed }
                    Log.i("LocalSessionIsolation", "passed=$passed total=${checks.size}")
                    checks.joinToString(
                        separator = "\n",
                        prefix = "已通过 $passed / ${checks.size}\n\n",
                    ) { check -> "${if (check.passed) "通过" else "失败"}  ${check.name}" }
                } catch (failure: Exception) {
                    Log.w("LocalSessionIsolation", "Check interrupted (${failure.javaClass.simpleName})")
                    "检查未完成，请查看调试日志。"
                }
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) {
                        status.text = summary
                        action.isEnabled = true
                    }
                }
            }
        }
    }
}
