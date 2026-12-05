package superagent.android.phoneuse

import android.content.ComponentName
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import superagent.android.phone.Ledger
import superagent.android.phone.StateMark
import superagent.android.phone.TrialActivity
import superagent.android.phone.TrialAlarm
import superagent.android.phone.TrialNote
import superagent.android.phone.TrialSection
import superagent.android.phone.TrialTheme
import superagent.android.phone.TrialTopBar
import superagent.android.phone.WorkState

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
class PhoneUseControlActivity : TrialActivity() {

    /** The state of the service, as it is shown. */
    private var statusText by mutableStateOf("")

    /** The state of the service, as the line and the word say it. */
    private var statusState by mutableStateOf(WorkState.Unconfirmed)

    /** The word of the state of the service. */
    private var statusWord by mutableStateOf("")

    /** True when the system settings really list the service as enabled. */
    private var serviceEnabled by mutableStateOf(false)

    /** The clicks that wait for the user. */
    private var pending by mutableStateOf(emptyList<PhoneUsePendingRequest>())

    /** The clicks the user allowed. */
    private var allowed by mutableStateOf(emptyList<PhoneUsePendingRequest>())

    /** The line that tells what the screen could not do. */
    private var noteText by mutableStateOf("")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            TrialTheme {
                PhoneUsePage()
            }
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        render()
    }

    // ------------------------------------------------------------------ ui

    /**
     * The screen: the state of the service, the clicks that wait for the user and the clicks the
     * user allowed.
     */
    @Composable
    private fun PhoneUsePage() {
        Scaffold(
            containerColor = MaterialTheme.colorScheme.background,
            topBar = { TrialTopBar("受控手机使用", ::finish) },
        ) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                TrialNote(
                    "先在系统设置里开启服务，再在任务里选定要操作的应用。你每次确认，只允许那一次任务点这个控件一次。",
                )
                TrialSection("服务状态", state = statusState, word = statusWord) {
                    TrialNote(statusText)
                    if (!serviceEnabled) {
                        OutlinedButton(
                            onClick = { openAccessibilitySettings() },
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                        ) {
                            Text("打开系统无障碍设置（由你手动开启）")
                        }
                    }
                    Button(
                        onClick = { render() },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    ) {
                        Text("刷新状态")
                    }
                }
                TrialSection("等待你确认的点击") {
                    if (pending.isEmpty()) {
                        TrialNote("暂无待确认的点击。")
                    } else {
                        Ledger {
                            pending.forEachIndexed { index, request ->
                                if (index > 0) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                }
                                ClickRow(
                                    title = "会话 ${request.sessionId.take(64)} 请求点击",
                                    state = WorkState.Flag,
                                    word = "等待你确认",
                                    facts = listOf(request.packageName, request.resourceId),
                                ) {
                                    Button(
                                        onClick = { answer(request, approved = true) },
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    ) {
                                        Text("允许此会话点击一次")
                                    }
                                    OutlinedButton(
                                        onClick = { answer(request, approved = false) },
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    ) {
                                        Text("拒绝")
                                    }
                                }
                            }
                        }
                    }
                }
                TrialSection("你已允许的点击") {
                    if (allowed.isEmpty()) {
                        TrialNote("还没有允许任何点击。")
                    } else {
                        Ledger {
                            allowed.forEachIndexed { index, request ->
                                if (index > 0) {
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                }
                                ClickRow(
                                    title = "会话 ${request.sessionId}",
                                    state = WorkState.Live,
                                    word = "已允许",
                                    facts = listOf(request.packageName, request.resourceId),
                                ) {
                                    OutlinedButton(
                                        onClick = { withdraw(request) },
                                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                                    ) {
                                        Text("撤回")
                                    }
                                }
                            }
                        }
                    }
                }
                if (noteText.isNotBlank()) {
                    TrialAlarm(noteText)
                }
            }
        }
    }

    /** One click of the phone use: what it is, the state it waits in, and what may be done about it. */
    @Composable
    private fun ClickRow(
        title: String,
        state: WorkState,
        word: String,
        facts: List<String>,
        actions: @Composable ColumnScope.() -> Unit,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Text(title, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                StateMark(state, word)
            }
            facts.forEach { fact ->
                Text(
                    fact,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            actions()
        }
    }

    // ------------------------------------------------------------------ state

    private fun render() {
        val status = PhoneUseHost.status()
        val enabled = serviceEnabledInSettings()
        serviceEnabled = enabled
        statusText = buildString {
            append("系统设置里已开启：").append(yesNo(enabled))
            append(" · 平台已绑定：").append(yesNo(status.serviceBound))
            append(" · 节点已装载策略：").append(yesNo(status.installed))
            append("\n等待确认的点击：").append(status.pendingRequests)
            append(" · 已允许的点击：").append(status.allowedClicks)
            append(" · 等待动作的观察：").append(status.waitingObservations)
            append("\n最近一次真实结果：").append(status.lastOutcome)
        }
        statusState = when {
            !enabled -> WorkState.Flag
            !status.serviceBound -> WorkState.Waiting
            !status.installed -> WorkState.Waiting
            else -> WorkState.Live
        }
        statusWord = when {
            !enabled -> "系统设置里还没有开启服务"
            !status.serviceBound -> "系统设置已开启，平台尚未绑定"
            !status.installed -> "平台已绑定，节点尚未装载策略"
            else -> "服务已开启并绑定"
        }
        pending = PhoneUseHost.approvals().pending()
        allowed = PhoneUseHost.approvals().allowed()
    }

    /** Answers one click that waits for the user. */
    private fun answer(request: PhoneUsePendingRequest, approved: Boolean) {
        PhoneUseHost.approvals().answer(request.id, approved = approved)
        render()
    }

    /** Withdraws one allow. */
    private fun withdraw(request: PhoneUsePendingRequest) {
        PhoneUseHost.approvals().withdraw(request.id)
        render()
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
            noteText = "无法打开系统设置。"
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

    // ------------------------------------------------------------------ helpers

    private fun yesNo(value: Boolean): String = if (value) "是" else "否"
}
