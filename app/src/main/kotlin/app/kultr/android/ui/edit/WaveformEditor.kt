package app.kultr.android.ui.edit

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import app.kultr.android.ui.edit.SongEditorModel.Handle
import app.kultr.android.ui.theme.Kultr
import app.kultr.core.util.t
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * The song's waveform with what stays in the accent colour: drag the start
 * and end handles to trim, drag a cut's edges to change it, tap to move the
 * playhead. Zoomed in, it scrolls sideways.
 */
@Composable
fun WaveformEditor(model: SongEditorModel, height: Dp = 156.dp) {
    val colors = Kultr.colors
    val density = LocalDensity.current
    val haptics = LocalHapticFeedback.current
    val scroll = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxWidth().height(height)) {
        val outer = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val widthPx = outer * model.zoom
        val widthDp = with(density) { widthPx.toDp() }
        val grab = with(density) { 24.dp.toPx() }
        val description = t("Waveform. Start %@, end %@.", editClock(model.plan.start), editClock(model.plan.end))

        fun x(ms: Long): Float = if (model.plan.durationMs <= 0) 0f else ms.toFloat() / model.plan.durationMs * widthPx
        fun ms(x: Float): Long = (x.coerceIn(0f, widthPx) / widthPx * model.plan.durationMs).roundToLong()

        fun handleNear(px: Float): Handle? {
            val handles = buildList {
                add(Handle.Start to model.plan.start)
                add(Handle.End to model.plan.end)
                model.plan.cuts.forEach {
                    add(Handle.CutFrom(it.id) to it.from)
                    add(Handle.CutTo(it.id) to it.to)
                }
            }
            // The selected handle wins a tie, so stacked handles can still be told apart.
            return handles
                .map { (handle, at) -> Triple(handle, abs(x(at) - px), handle == model.selected) }
                .filter { it.second <= grab }
                .minWithOrNull(compareBy<Triple<Handle, Float, Boolean>> { it.second - if (it.third) grab / 3 else 0f })
                ?.first
        }

        Canvas(
            Modifier
                .horizontalScroll(scroll, enabled = model.zoom > 1)
                .width(widthDp)
                .height(height)
                .semantics { contentDescription = description }
                .pointerInput(widthPx) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val handle = handleNear(down.position.x)
                        if (handle != null) {
                            down.consume()
                            if (model.selected != handle) {
                                model.selected = handle
                                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                model.move(handle, ms(change.position.x))
                                change.consume()
                            }
                        } else {
                            // A tap moves the playhead; a drag is left to the sideways scroll.
                            val up = waitForUpOrCancellation()
                            if (up != null && (up.position - down.position).getDistance() < viewConfiguration.touchSlop) {
                                model.seek(ms(up.position.x))
                            }
                        }
                    }
                },
        ) {
            val plan = model.plan
            val radius = CornerRadius(14.dp.toPx())
            drawRoundRect(colors.sand, cornerRadius = radius)
            drawBars(model, colors.accent, colors.ink3.copy(alpha = 0.45f))
            // What is trimmed away at either end.
            drawRect(colors.ink.copy(alpha = 0.10f), size = Size(x(plan.start), size.height))
            drawRect(colors.ink.copy(alpha = 0.10f), topLeft = Offset(x(plan.end), 0f), size = Size((size.width - x(plan.end)).coerceAtLeast(0f), size.height))
            val selectedCut = model.selectedCutId
            plan.cuts.forEach { cut ->
                val left = x(minOf(cut.from, cut.to))
                val width = (x(maxOf(cut.from, cut.to)) - left).coerceAtLeast(2f)
                val corner = CornerRadius(4.dp.toPx())
                drawRoundRect(colors.danger.copy(alpha = if (cut.id == selectedCut) 0.24f else 0.14f), Offset(left, 0f), Size(width, size.height), corner)
                drawRoundRect(
                    colors.danger.copy(alpha = 0.7f),
                    Offset(left, 0f),
                    Size(width, size.height),
                    corner,
                    style = Stroke(1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx()))),
                )
            }
            drawRect(colors.ink, topLeft = Offset(x(model.playhead) - 1.dp.toPx(), 0f), size = Size(2.dp.toPx(), size.height))
            drawHandle(x(plan.start), colors.accent, model.selected == Handle.Start)
            drawHandle(x(plan.end), colors.accent, model.selected == Handle.End)
            plan.cuts.forEach { cut ->
                drawHandle(x(cut.from), colors.danger, model.selected == Handle.CutFrom(cut.id))
                drawHandle(x(cut.to), colors.danger, model.selected == Handle.CutTo(cut.id))
            }
        }
    }
}

private fun DrawScope.drawBars(model: SongEditorModel, kept: Color, removed: Color) {
    val peaks = model.peaks
    if (peaks.isEmpty()) return
    val plan = model.plan
    val spans = plan.kept
    val duration = maxOf(1L, plan.durationMs).toDouble()
    val step = size.width / peaks.size
    val barWidth = maxOf(1f, step * 0.62f)
    val middle = size.height / 2
    val usable = size.height - 16.dp.toPx()
    val corner = CornerRadius(barWidth / 2)
    for (index in peaks.indices) {
        val ms = ((index + 0.5) / peaks.size * duration).toLong()
        val barHeight = maxOf(2f, peaks[index] * usable)
        val inside = spans.any { ms in it }
        drawRoundRect(
            if (inside) kept else removed,
            topLeft = Offset(index * step, middle - barHeight / 2),
            size = Size(barWidth, barHeight),
            cornerRadius = corner,
        )
    }
}

private fun DrawScope.drawHandle(x: Float, color: Color, selected: Boolean) {
    val line = (if (selected) 3 else 2).dp.toPx()
    drawRect(color, topLeft = Offset(x - line / 2, 0f), size = Size(line, size.height))
    val width = (if (selected) 16 else 12).dp.toPx()
    val height = 38.dp.toPx()
    val top = (size.height - height) / 2
    if (selected) {
        drawRoundRect(Color.Black.copy(alpha = 0.18f), Offset(x - width / 2, top + 1.dp.toPx()), Size(width, height), CornerRadius(width / 2))
    }
    drawRoundRect(color, Offset(x - width / 2, top), Size(width, height), CornerRadius(width / 2))
    val grip = 2.dp.toPx()
    drawRoundRect(Color.White.copy(alpha = 0.85f), Offset(x - grip / 2, size.height / 2 - 8.dp.toPx()), Size(grip, 16.dp.toPx()), CornerRadius(grip / 2))
}
