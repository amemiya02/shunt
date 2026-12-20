package app.shunt.feature.downloads

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp

/**
 * Smoothed 60-second speed trace. Newest sample sits at the end edge; the scale snaps to a 1/2/5 step above
 * the peak so the line keeps headroom and the gridlines stay meaningful.
 */
@Composable
internal fun SpeedSparkline(
    series: SpeedSeries,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    val line = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Spacer(
        modifier
            .fillMaxWidth()
            .semantics { this.contentDescription = contentDescription }
            .drawWithCache {
                val w = size.width
                val h = size.height
                val stroke = 2.dp.toPx()
                val top = stroke * 2
                val bottom = h - stroke
                val scaleMax = niceCeiling(series.peakBps * 1.1).toFloat().coerceAtLeast(1f)
                val slots = (series.windowSeconds - 1).coerceAtLeast(1)
                val dx = w / slots
                val n = series.values.size
                val ys = FloatArray(n) { bottom - (series.values[it] / scaleMax) * (bottom - top) }
                val xs = FloatArray(n) { w - (n - 1 - it) * dx }
                val tangents = monotoneTangents(ys)

                val curve = Path()
                if (n > 0) {
                    curve.moveTo(xs[0], ys[0])
                    for (i in 1 until n) {
                        val third = (xs[i] - xs[i - 1]) / 3f
                        curve.cubicTo(
                            xs[i - 1] + third, ys[i - 1] + tangents[i - 1] / 3f,
                            xs[i] - third, ys[i] - tangents[i] / 3f,
                            xs[i], ys[i],
                        )
                    }
                }
                val area = Path().apply {
                    if (n > 1) {
                        addPath(curve)
                        lineTo(xs[n - 1], bottom)
                        lineTo(xs[0], bottom)
                        close()
                    }
                }
                val areaBrush = Brush.verticalGradient(listOf(line.copy(alpha = 0.28f), line.copy(alpha = 0f)), startY = top, endY = bottom)
                val gridEffect = PathEffect.dashPathEffect(floatArrayOf(2.dp.toPx(), 4.dp.toPx()))
                val curveStroke = Stroke(width = stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)

                onDrawBehind {
                    scale(scaleX = if (rtl) -1f else 1f, scaleY = 1f) {
                        for (fraction in floatArrayOf(0f, 0.5f, 1f)) {
                            val y = bottom - fraction * (bottom - top)
                            drawLine(
                                grid.copy(alpha = if (fraction == 0f) 0.9f else 0.5f),
                                Offset(0f, y),
                                Offset(w, y),
                                strokeWidth = 1.dp.toPx(),
                                pathEffect = if (fraction == 0f) null else gridEffect,
                            )
                        }
                        if (n > 1) {
                            drawPath(area, areaBrush)
                            drawPath(curve, line, style = curveStroke)
                        }
                        if (n > 0) {
                            drawCircle(line.copy(alpha = 0.25f), radius = stroke * 3f, center = Offset(xs[n - 1], ys[n - 1]))
                            drawCircle(line, radius = stroke * 1.4f, center = Offset(xs[n - 1], ys[n - 1]))
                        }
                    }
                }
            },
    )
}
