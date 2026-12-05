package superagent.android.phone

import android.os.Bundle
import android.view.MotionEvent
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.compose.ui.window.SecureFlagPolicy
import superagent.android.BuildConfig

/** All trial panels reject fully and partially obscured touch input. */
abstract class TrialActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean =
        obscured(event) || super.dispatchTouchEvent(event)
}

private fun obscured(event: MotionEvent): Boolean =
    event.flags and (MotionEvent.FLAG_WINDOW_IS_OBSCURED or MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED) != 0

/**
 * The world's colours: paper, ink, the scan line's blue and the flag's red. The phone uses the light desk by default;
 * the dark desk is the same world at night, not an inversion of it.
 */
internal object Waybill {
    val Paper = Color(0xFFFAF7F0)
    val PaperInk = Color(0xFF1D1B18)
    val PaperDim = Color(0xFF6F685A)
    val PaperRule = Color(0xFFE0D9C8)
    val Desk = Color(0xFFF2EDE1)
    val Scan = Color(0xFF1F5FBF)
    val Flag = Color(0xFFB3261E)
    val NightDesk = Color(0xFF14130F)
    val NightInk = Color(0xFFECE7DA)
    val NightDim = Color(0xFFA39C8B)
    val NightRule = Color(0xFF34322B)
    val NightScan = Color(0xFF7FB0FF)
    val NightFlag = Color(0xFFF0705F)
}

private val Light = lightColorScheme(
    primary = Waybill.Scan, onPrimary = Color.White,
    primaryContainer = Color(0xFFDBE7FA), onPrimaryContainer = Color(0xFF0E2C5E),
    secondary = Color(0xFF4A453B), onSecondary = Color.White,
    secondaryContainer = Color(0xFFEBE5D6), onSecondaryContainer = Waybill.PaperInk,
    tertiary = Color(0xFF4A453B), onTertiary = Color.White,
    tertiaryContainer = Color(0xFFEBE5D6), onTertiaryContainer = Waybill.PaperInk,
    error = Waybill.Flag, onError = Color.White,
    errorContainer = Color(0xFFF7DDD9), onErrorContainer = Color(0xFF5C1410),
    background = Waybill.Desk, onBackground = Waybill.PaperInk,
    surface = Waybill.Paper, onSurface = Waybill.PaperInk,
    surfaceVariant = Color(0xFFF0EBDD), onSurfaceVariant = Waybill.PaperDim,
    surfaceContainerLowest = Waybill.Paper, surfaceContainerLow = Waybill.Paper,
    surfaceContainer = Color(0xFFF6F2E8), surfaceContainerHigh = Color(0xFFF0EBDD),
    surfaceContainerHighest = Color(0xFFEAE4D5),
    outline = Color(0xFF8A8271), outlineVariant = Waybill.PaperRule,
    inverseSurface = Waybill.PaperInk, inverseOnSurface = Waybill.Paper, inversePrimary = Waybill.NightScan,
)

private val Dark = darkColorScheme(
    primary = Waybill.NightScan, onPrimary = Color(0xFF0D2244),
    primaryContainer = Color(0xFF1D3A6B), onPrimaryContainer = Color(0xFFD6E4FF),
    secondary = Color(0xFFCFC7B4), onSecondary = Color(0xFF2A2822),
    secondaryContainer = Color(0xFF2A2822), onSecondaryContainer = Waybill.NightInk,
    tertiary = Color(0xFFCFC7B4), onTertiary = Color(0xFF2A2822),
    tertiaryContainer = Color(0xFF2A2822), onTertiaryContainer = Waybill.NightInk,
    error = Waybill.NightFlag, onError = Color(0xFF3B0D09),
    errorContainer = Color(0xFF4A1A15), onErrorContainer = Color(0xFFFFD9D3),
    background = Waybill.NightDesk, onBackground = Waybill.NightInk,
    surface = Color(0xFF1C1B17), onSurface = Waybill.NightInk,
    surfaceVariant = Color(0xFF24231E), onSurfaceVariant = Waybill.NightDim,
    surfaceContainerLowest = Color(0xFF0E0D0A), surfaceContainerLow = Color(0xFF1A1915),
    surfaceContainer = Color(0xFF1C1B17), surfaceContainerHigh = Color(0xFF24231E),
    surfaceContainerHighest = Color(0xFF2E2C26),
    outline = Color(0xFF5A564A), outlineVariant = Waybill.NightRule,
    inverseSurface = Waybill.NightInk, inverseOnSurface = Waybill.NightDesk, inversePrimary = Waybill.Scan,
)

/** Numbers, identifiers and times are set in the monospace face so columns of them line up. */
internal fun TextStyle.tabular(): TextStyle = copy(fontFamily = FontFamily.Monospace)

@Composable
internal fun TrialTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        shapes = Shapes(
            small = RoundedCornerShape(8.dp), medium = RoundedCornerShape(12.dp),
            large = RoundedCornerShape(16.dp), extraLarge = RoundedCornerShape(28.dp),
        ),
        content = content,
    )
}

@Composable
internal fun TrialSheet(
    title: String,
    dismiss: () -> Unit,
    actionLabel: String? = null,
    action: () -> Unit = {},
    body: @Composable ColumnScope.() -> Unit,
) {
    Dialog(
        onDismissRequest = dismiss,
        properties = DialogProperties(
            securePolicy = if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
        ),
    ) {
        val dialogWindow = (LocalView.current.parent as? DialogWindowProvider)?.window
        DisposableEffect(dialogWindow) {
            val original = dialogWindow?.callback
            val guarded = if (original != null) object : Window.Callback by original {
                override fun dispatchTouchEvent(event: MotionEvent): Boolean =
                    obscured(event) || original.dispatchTouchEvent(event)
            } else null
            if (guarded != null) dialogWindow?.callback = guarded
            onDispose { if (dialogWindow?.callback === guarded) dialogWindow?.callback = original }
        }
        Surface(
            shape = MaterialTheme.shapes.large,
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                Column(
                    Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    content = body,
                )
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (actionLabel != null) Button(onClick = action, modifier = Modifier.fillMaxWidth()) { Text(actionLabel) }
                    TextButton(onClick = dismiss, modifier = Modifier.fillMaxWidth()) { Text("取消") }
                }
            }
        }
    }
}
