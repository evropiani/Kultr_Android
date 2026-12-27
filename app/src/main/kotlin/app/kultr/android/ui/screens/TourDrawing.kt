package app.kultr.android.ui.screens

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import app.kultr.android.ui.theme.Kultr

/** The line drawings of the tour, in the look of the logo. The same as in Kultr on the web and for iOS. */
enum class TourPicture { MIX, KONNEKT, EDIT, OFFLINE, WIDGET, YOURS }

/** x, height and whether it stands back: like a waveform's, around the middle. */
private class Bar(val x: Int, val height: Int, val quiet: Boolean = false)

private val MIX = listOf(
    Bar(4, 30), Bar(24, 58), Bar(44, 96), Bar(64, 64), Bar(84, 38, true),
    Bar(104, 38, true), Bar(124, 64), Bar(144, 104), Bar(164, 60), Bar(184, 30),
)
private val CUT = listOf(
    Bar(6, 40), Bar(26, 74), Bar(62, 50, true), Bar(82, 84, true), Bar(102, 42, true),
    Bar(142, 88), Bar(162, 52), Bar(182, 30),
)

/** Drawn on a canvas of 216 by 140, moved in by 8 and 2. */
private const val WIDTH = 216f
private const val HEIGHT = 140f
private val LINE = Stroke(6f, cap = StrokeCap.Round, join = StrokeJoin.Round)

/** Draws in the picture's own points. */
private class Pen(private val scope: DrawScope, val accent: Color, val quiet: Color, val ground: Color) {
    fun stroke(path: Path, colour: Color = accent) = scope.drawPath(path, colour, style = LINE)

    fun box(x: Int, y: Int, width: Int, height: Int, radius: Float, colour: Color = accent) =
        scope.drawRoundRect(colour, Offset(x.toFloat(), y.toFloat()), Size(width.toFloat(), height.toFloat()), CornerRadius(radius), style = LINE)

    /** Points one after the other: x, y, x, y. */
    fun line(vararg at: Int, colour: Color = accent) = stroke(path(at), colour)

    fun bars(list: List<Bar>) = list.forEach { box(it.x, 70 - it.height / 2, 13, it.height, 6.5f, if (it.quiet) quiet else accent) }

    fun play(vararg corners: Int) {
        val shape = path(corners).apply { close() }
        scope.drawPath(shape, accent)
        stroke(shape)
    }

    fun knob(x: Int, y: Int, radius: Int, inside: Color) {
        val at = Offset(x.toFloat(), y.toFloat())
        scope.drawCircle(inside, radius.toFloat(), at)
        scope.drawCircle(accent, radius.toFloat(), at, style = LINE)
    }

    private fun path(at: IntArray) = Path().apply {
        for (i in at.indices step 2) if (i == 0) moveTo(at[0].toFloat(), at[1].toFloat()) else lineTo(at[i].toFloat(), at[i + 1].toFloat())
    }
}

@Composable
fun TourDrawing(picture: TourPicture, modifier: Modifier = Modifier) {
    val colors = Kultr.colors
    Canvas(modifier) {
        val scale = minOf(size.width / WIDTH, size.height / HEIGHT)
        withTransform({
            translate((size.width - WIDTH * scale) / 2, (size.height - HEIGHT * scale) / 2)
            scale(scale, scale, Offset.Zero)
            translate(8f, 2f)
        }) {
            Pen(this, colors.accent, colors.ink3.copy(alpha = colors.ink3.alpha * 0.55f), colors.background).draw(picture)
        }
    }
}

private fun Pen.draw(picture: TourPicture) = when (picture) {
    TourPicture.MIX -> bars(MIX)
    TourPicture.KONNEKT -> {
        box(14, 30, 112, 72, 10f)
        line(4, 118, 136, 118)
        line(164, 58, 178, 58)
        box(150, 46, 42, 76, 11f)
        play(62, 54, 62, 78, 82, 66)
        stroke(
            Path().apply {
                moveTo(160f, 24f)
                quadraticTo(171f, 15f, 182f, 24f)
                moveTo(152f, 13f)
                quadraticTo(171f, -2f, 190f, 13f)
            },
        )
    }
    TourPicture.EDIT -> {
        bars(CUT)
        for (x in listOf(50, 130)) {
            line(x, 14, x, 126)
            knob(x, 14, 6, accent)
        }
    }
    TourPicture.OFFLINE -> {
        box(46, 16, 108, 108, 22f)
        line(100, 42, 100, 90)
        line(80, 72, 100, 92, 120, 72)
    }
    TourPicture.WIDGET -> {
        box(62, 6, 76, 128, 18f)
        box(76, 26, 48, 34, 9f)
        play(94, 35, 94, 51, 108, 43)
        for (y in listOf(78, 96)) for (x in listOf(80, 97, 114)) line(x, y, x + 6, y, colour = quiet)
    }
    TourPicture.YOURS -> {
        for (y in listOf(34, 70, 106)) line(20, y, 180, y)
        knob(66, 34, 13, ground)
        knob(138, 70, 13, ground)
        knob(92, 106, 13, ground)
    }
}
