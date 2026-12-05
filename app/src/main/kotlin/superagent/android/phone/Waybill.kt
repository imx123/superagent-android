package superagent.android.phone

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.dp

/**
 * How one line of work stands. The line says it in one form and the word says it in another, so a reader who cannot
 * tell the lines apart still reads the word. `Flag` is the only state that asks the person for something.
 */
internal enum class WorkState { Live, Unconfirmed, Waiting, Stopped, Flag }

/**
 * The state as a line: solid and blue while the work is live, dashed where nothing confirmed it, short while it waits,
 * struck through where it stopped, red where the person has to decide. It carries no text and no semantics of its own.
 */
@Composable
internal fun StateLine(state: WorkState, modifier: Modifier = Modifier, onPaper: Boolean = false) {
    val live = if (onPaper) Waybill.Scan else MaterialTheme.colorScheme.primary
    val flag = if (onPaper) Waybill.Flag else MaterialTheme.colorScheme.error
    val quiet = if (onPaper) Waybill.PaperDim else MaterialTheme.colorScheme.onSurfaceVariant
    val color = when (state) {
        WorkState.Live -> live
        WorkState.Flag -> flag
        WorkState.Unconfirmed, WorkState.Waiting, WorkState.Stopped -> quiet
    }
    val lineWidth = if (state == WorkState.Waiting) 9.dp else 18.dp
    Canvas(modifier.size(lineWidth, 10.dp).clearAndSetSemantics {}) {
        val stroke = 2.dp.toPx()
        val middle = size.height / 2
        drawLine(
            color = color,
            start = Offset(0f, middle),
            end = Offset(size.width, middle),
            strokeWidth = stroke,
            pathEffect = if (state == WorkState.Unconfirmed) {
                PathEffect.dashPathEffect(floatArrayOf(stroke * 2.5f, stroke * 2f))
            } else null,
        )
        if (state == WorkState.Stopped) {
            drawLine(
                color = color,
                start = Offset(0f, size.height - stroke / 2),
                end = Offset(size.width, stroke / 2),
                strokeWidth = stroke,
            )
        }
    }
}

/** The state as a line and the word the control plane itself uses for it. */
@Composable
internal fun StateMark(state: WorkState, word: String, modifier: Modifier = Modifier, onPaper: Boolean = false) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StateLine(state, onPaper = onPaper)
        Text(
            word,
            style = MaterialTheme.typography.labelLarge,
            color = if (onPaper) Waybill.PaperInk else MaterialTheme.colorScheme.onSurface,
        )
    }
}

internal data class SlipField(val label: String, val value: String)

internal enum class ScanTone { Plain, Current, Flag }

internal data class SlipScan(val at: String, val text: String, val tone: ScanTone = ScanTone.Plain)

/**
 * One task's own record: the fields it was created with, and every scan since. It is paper in both schemes, because a
 * slip is a slip whether the desk is lit or dark.
 */
@Composable
internal fun Slip(
    no: String,
    title: String,
    fields: List<SlipField>,
    log: List<SlipScan>,
    modifier: Modifier = Modifier,
    note: String? = null,
    state: WorkState? = null,
    word: String? = null,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = Waybill.Paper,
        contentColor = Waybill.PaperInk,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, Waybill.PaperRule),
    ) {
        Column {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Bottom,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    if (state != null && word != null) StateMark(state, word, onPaper = true)
                }
                Text(
                    no,
                    style = MaterialTheme.typography.labelMedium.tabular(),
                    color = Waybill.PaperDim,
                )
            }
            HorizontalDivider(thickness = 2.dp, color = Waybill.PaperInk)
            fields.chunked(2).forEach { row ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                    row.forEachIndexed { index, field ->
                        if (index > 0) VerticalDivider(color = Waybill.PaperRule)
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp, vertical = 8.dp)) {
                            Text(field.label, style = MaterialTheme.typography.labelSmall, color = Waybill.PaperDim)
                            Text(field.value, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                HorizontalDivider(color = Waybill.PaperRule)
            }
            if (note != null) {
                Text(
                    note,
                    Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = Waybill.PaperDim,
                )
            }
            if (log.isNotEmpty()) {
                Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp)) {
                    log.forEachIndexed { index, scan ->
                        if (index > 0) DashedRule(Waybill.PaperRule)
                        Row(
                            Modifier.padding(vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                scan.at,
                                Modifier.width(72.dp),
                                style = MaterialTheme.typography.bodySmall.tabular(),
                                color = Waybill.PaperDim,
                            )
                            Text(
                                scan.text,
                                Modifier.weight(1f),
                                style = MaterialTheme.typography.bodySmall,
                                color = when (scan.tone) {
                                    ScanTone.Current -> Waybill.Scan
                                    ScanTone.Flag -> Waybill.Flag
                                    ScanTone.Plain -> Waybill.PaperInk
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The rule between two scans: dashed, because a scan record is a record of an event and not a table row. */
@Composable
private fun DashedRule(color: Color) {
    Canvas(Modifier.fillMaxWidth().height(1.dp)) {
        drawLine(
            color = color,
            start = Offset(0f, size.height / 2),
            end = Offset(size.width, size.height / 2),
            strokeWidth = size.height,
            pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())),
        )
    }
}

/** A list the control plane keeps: rows separated by a rule, inside one bordered surface. */
@Composable
internal fun Ledger(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 4.dp), content = content)
    }
}

/**
 * One record of a ledger: what it is, the state word the record itself carries, the facts beside it and the actions a
 * person may take on it. The line form only repeats the word, so a state is never told apart by colour alone.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun LedgerRow(
    title: String,
    state: WorkState,
    word: String,
    facts: List<String>,
    modifier: Modifier = Modifier,
    rule: Boolean = true,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    Column(modifier.fillMaxWidth()) {
        if (rule) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Column(
            Modifier.padding(vertical = 10.dp),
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
            val shown = facts.filter { it.isNotBlank() }
            if (shown.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    shown.forEach { fact ->
                        Text(
                            fact,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            if (actions != null) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    content = actions,
                )
            }
        }
    }
}
