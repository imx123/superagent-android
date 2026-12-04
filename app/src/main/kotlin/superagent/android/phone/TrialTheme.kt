package superagent.android.phone

import android.os.Bundle
import android.view.MotionEvent
import android.view.Window
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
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

private val Light = lightColorScheme(
    primary = Color(0xFF2C54A0), onPrimary = Color.White,
    primaryContainer = Color(0xFFDCE7FF), onPrimaryContainer = Color(0xFF102650),
    secondary = Color(0xFF4B5E86), secondaryContainer = Color(0xFFDFE8FB),
    onSecondaryContainer = Color(0xFF1B2F53),
    background = Color(0xFFF1F3FA), onBackground = Color(0xFF17243B),
    surface = Color(0xFFFBFCFF), onSurface = Color(0xFF17243B),
    surfaceVariant = Color(0xFFE5E9F4), onSurfaceVariant = Color(0xFF45536B),
    outline = Color(0xFF697990), outlineVariant = Color(0xFFD2D9E9),
)

private val Dark = darkColorScheme(
    primary = Color(0xFFB5CBFF), onPrimary = Color(0xFF142C56),
    primaryContainer = Color(0xFF294577), onPrimaryContainer = Color(0xFFE0EAFF),
    secondary = Color(0xFFBFCDF3), secondaryContainer = Color(0xFF253559),
    onSecondaryContainer = Color(0xFFDDE7FF),
    background = Color(0xFF111929), onBackground = Color(0xFFE6ECFF),
    surface = Color(0xFF182237), onSurface = Color(0xFFE6ECFF),
    surfaceVariant = Color(0xFF28354C), onSurfaceVariant = Color(0xFFC6D2EB),
    outline = Color(0xFF8797B4), outlineVariant = Color(0xFF3B4963),
)

@Composable
internal fun TrialTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) Dark else Light,
        shapes = Shapes(small = RoundedCornerShape(12.dp), medium = RoundedCornerShape(18.dp),
            large = RoundedCornerShape(26.dp), extraLarge = RoundedCornerShape(32.dp)),
        content = content)
}

@Composable
internal fun TrialSheet(
    title: String,
    dismiss: () -> Unit,
    actionLabel: String? = null,
    action: () -> Unit = {},
    body: @Composable ColumnScope.() -> Unit,
) {
    Dialog(onDismissRequest = dismiss, properties = DialogProperties(
        securePolicy = if (BuildConfig.PROTECT_SENSITIVE_WINDOWS) SecureFlagPolicy.SecureOn else SecureFlagPolicy.Inherit,
    )) {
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
        Surface(shape = MaterialTheme.shapes.large, tonalElevation = 4.dp, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(title, style = MaterialTheme.typography.titleLarge)
                Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp), content = body)
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (actionLabel != null) Button(onClick = action, modifier = Modifier.fillMaxWidth()) { Text(actionLabel) }
                    TextButton(onClick = dismiss, modifier = Modifier.fillMaxWidth()) { Text("取消") }
                }
            }
        }
    }
}
