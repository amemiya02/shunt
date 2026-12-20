package app.shunt.feature.downloads

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.shunt.ui.LocalShuntColors
import kotlinx.coroutines.launch

@Immutable
internal data class BarColors(
    val track: Color,
    val fill: Color,
    val head: Color,
    val glow: Color,
    val flash: Color,
)

private enum class FillPattern { SOLID, DASHED, HATCHED, DOTTED }

private val BarTone.pattern: FillPattern
    get() = when (this) {
        BarTone.ACTIVE, BarTone.DONE, BarTone.QUEUED -> FillPattern.SOLID
        BarTone.PAUSED -> FillPattern.DASHED
        BarTone.FAILED -> FillPattern.HATCHED
        BarTone.NEEDS_REFRESH -> FillPattern.DOTTED
    }

@Composable
internal fun barColors(tone: BarTone): BarColors {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalShuntColors.current
    val dark = scheme.isDark
    val track = scheme.outlineVariant.copy(alpha = if (dark) 0.55f else 0.6f)
    val fill = when (tone) {
        BarTone.ACTIVE -> scheme.primary
        BarTone.QUEUED -> scheme.onSurfaceVariant.copy(alpha = 0.45f)
        BarTone.PAUSED -> scheme.onSurfaceVariant
        BarTone.FAILED -> scheme.error
        BarTone.NEEDS_REFRESH -> semantic.warning
        BarTone.DONE -> semantic.success
    }
    // The head reads "brighter" than the body in both themes: a lifted tint on dark, full strength over a
    // slightly translucent body on light.
    val head = if (dark) lerp(scheme.primary, Color.White, 0.55f) else scheme.primary
    return remember(tone, track, fill, head, scheme.onSurface) {
        BarColors(
            track = track,
            fill = if (tone == BarTone.ACTIVE && !dark) fill.copy(alpha = 0.78f) else fill,
            head = head,
            glow = scheme.primary.copy(alpha = 0.32f),
            flash = if (dark) Color.White else scheme.onSurface,
        )
    }
}

/**
 * The signature progress strip. HTTP segments sit at their true byte offsets; torrents and streams render as a
 * piece heat strip; an unknown size shimmers. Paused, failed and needs-refresh states differ by pattern
 * (dashes, hatching, dots), not only by colour.
 */
@Composable
internal fun LiveSegmentBar(
    model: BarModel,
    tone: BarTone,
    modifier: Modifier = Modifier,
    height: Dp = 4.dp,
    stateDescription: String? = null,
) {
    val colors = barColors(tone)
    val reducedMotion = rememberReducedMotion()
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    val pattern = tone.pattern

    val transition = remember { BarTransition(model) }
    val progress = remember { Animatable(1f) }
    val flash = remember { Animatable(0f) }
    var flashAt by remember { mutableStateOf(emptyList<Long>()) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(model) {
        val previous = transition.target
        if (previous is BarModel.Segments && model is BarModel.Segments) {
            val added = splitBoundaries(previous.segments, model.segments)
            if (added.isNotEmpty() && !reducedMotion) {
                flashAt = added
                // Separate scope: the next telemetry tick must not cut the highlight short.
                scope.launch {
                    flash.snapTo(1f)
                    flash.animateTo(0f, tween(durationMillis = 900, easing = FastOutSlowInEasing))
                }
            }
        }
        transition.retarget(model)
        if (transition.interpolates) {
            progress.snapTo(0f)
            progress.animateTo(1f, tween(durationMillis = 280, easing = LinearEasing))
        } else {
            progress.snapTo(1f)
        }
    }

    val shimmer: State<Float>? = if (model is BarModel.Indeterminate && tone == BarTone.ACTIVE && !reducedMotion) {
        // Previews render the first frame, where the band is still off the track; show it mid-sweep instead.
        if (LocalInspectionMode.current) remember { mutableFloatStateOf(0.5f) } else rememberInfiniteTransition(label = "shimmer").animateFloat(
            initialValue = -0.35f,
            targetValue = 1.35f,
            animationSpec = infiniteRepeatable(tween(1_400, easing = LinearEasing), RepeatMode.Restart),
            label = "shimmerOffset",
        )
    } else {
        null
    }

    val heat = remember { HeatCache() }
    val semanticsFraction = when (model) {
        is BarModel.Fraction -> model.value
        is BarModel.Segments -> model.segments.sumOf { it.downloaded }.toFloat() / model.total.coerceAtLeast(1)
        is BarModel.Pieces -> model.bits.done.toFloat() / model.bits.size
        BarModel.Indeterminate -> null
    }

    Canvas(
        modifier
            .fillMaxWidth()
            .height(height)
            .clip(RoundedCornerShape(height / 2))
            .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
            .semantics {
                progressBarRangeInfo = if (semanticsFraction == null) {
                    ProgressBarRangeInfo.Indeterminate
                } else {
                    ProgressBarRangeInfo(semanticsFraction.coerceIn(0f, 1f), 0f..1f)
                }
                if (stateDescription != null) this.stateDescription = stateDescription
            },
    ) {
        scale(scaleX = if (rtl) -1f else 1f, scaleY = 1f) {
            drawRect(colors.track)
            when (val target = transition.target) {
                is BarModel.Segments -> drawSegments(target, transition, progress.value, colors, pattern, tone)
                is BarModel.Pieces -> {
                    drawHeat(heat.runsFor(target.bits, size.width.toInt()), colors)
                    drawPatternMask(pattern)
                }
                is BarModel.Fraction -> {
                    val f = transition.fractionAt(progress.value)
                    drawFill(0f, size.width * f, colors.fill, pattern)
                }
                BarModel.Indeterminate -> drawIndeterminate(shimmer?.value, colors, tone)
            }
            if (flash.value > 0f && transition.target is BarModel.Segments) {
                drawFlashes(transition.target as BarModel.Segments, flashAt, flash.value, colors)
            }
        }
    }
}

/** Remembers the previous model so each tick glides from the old byte positions to the new ones. */
private class BarTransition(initial: BarModel) {
    var target: BarModel by mutableStateOf(initial)
        private set
    private var fromFraction = fractionOf(initial)
    private var fromDownloaded = LongArray(0)
    var interpolates = false
        private set

    fun retarget(next: BarModel) {
        val prev = target
        interpolates = false
        when {
            prev is BarModel.Fraction && next is BarModel.Fraction -> {
                fromFraction = prev.value
                interpolates = prev.value != next.value
            }
            prev is BarModel.Segments && next is BarModel.Segments -> {
                val byStart = HashMap<Long, Long>(prev.segments.size * 2)
                prev.segments.forEach { byStart[it.start] = it.downloaded }
                fromDownloaded = LongArray(next.segments.size) { i ->
                    val s = next.segments[i]
                    (byStart[s.start] ?: s.downloaded).coerceAtMost(s.downloaded)
                }
                interpolates = prev.total == next.total
            }
            else -> fromFraction = fractionOf(next)
        }
        target = next
    }

    fun fractionAt(t: Float): Float {
        val to = (target as? BarModel.Fraction)?.value ?: return 0f
        return fromFraction + (to - fromFraction) * t
    }

    fun downloadedAt(index: Int, to: Long, t: Float): Float {
        val from = if (interpolates && index < fromDownloaded.size) fromDownloaded[index] else to
        return from + (to - from) * t
    }

    private fun fractionOf(m: BarModel) = (m as? BarModel.Fraction)?.value ?: 0f
}

/** Re-buckets a piece map only when the bitmap or the pixel width changes, not every frame. */
private class HeatCache {
    private var bits: PieceBits? = null
    private var width = -1
    private var runs: List<HeatRun> = emptyList()

    fun runsFor(next: PieceBits, widthPx: Int): List<HeatRun> {
        if (next != bits || widthPx != width) {
            runs = heatRuns(bucketPieces(next, widthPx.coerceAtLeast(1)))
            bits = next
            width = widthPx
        }
        return runs
    }
}

private fun DrawScope.drawFill(from: Float, to: Float, color: Color, pattern: FillPattern) {
    if (to <= from) return
    val h = size.height
    when (pattern) {
        FillPattern.SOLID -> drawRect(color, Offset(from, 0f), Size(to - from, h))
        FillPattern.DASHED -> {
            val dash = (h * 2.5f).coerceAtLeast(6.dp.toPx())
            val gap = (h * 0.75f).coerceAtLeast(2.dp.toPx())
            var x = from
            while (x < to) {
                drawRect(color, Offset(x, 0f), Size(minOf(dash, to - x), h))
                x += dash + gap
            }
        }
        FillPattern.HATCHED -> {
            drawRect(color.copy(alpha = color.alpha * 0.35f), Offset(from, 0f), Size(to - from, h))
            val step = (h * 1.6f).coerceAtLeast(4.dp.toPx())
            val stroke = (step * 0.45f)
            clipRect(left = from, top = 0f, right = to, bottom = h) {
                var x = from - h
                while (x < to) {
                    drawLine(color, Offset(x, h), Offset(x + h, 0f), strokeWidth = stroke)
                    x += step
                }
            }
        }
        FillPattern.DOTTED -> {
            val dot = h.coerceAtMost(4.dp.toPx())
            val step = dot * 2f
            drawRect(color.copy(alpha = color.alpha * 0.3f), Offset(from, 0f), Size(to - from, h))
            var x = from
            while (x < to) {
                drawRect(color, Offset(x, (h - dot) / 2f), Size(minOf(dot, to - x), dot))
                x += step
            }
        }
    }
}

private fun DrawScope.drawSegments(
    model: BarModel.Segments,
    transition: BarTransition,
    t: Float,
    colors: BarColors,
    pattern: FillPattern,
    tone: BarTone,
) {
    val w = size.width
    val h = size.height
    val perByte = w / model.total.toFloat()
    val gap = 1.dp.toPx().coerceAtMost(w / 200f)
    val headWidth = (h * 0.6f).coerceIn(1.5.dp.toPx(), 3.dp.toPx())
    val glowWidth = headWidth * 4f
    model.segments.forEachIndexed { i, s ->
        val x0 = s.start * perByte
        val x1 = ((s.end + 1) * perByte).coerceAtMost(w)
        val done = transition.downloadedAt(i, s.downloaded, t).coerceAtMost(s.length.toFloat())
        val xf = (x0 + done * perByte).coerceAtMost(x1)
        drawFill(x0, xf, colors.fill, pattern)
        if (s.active && tone == BarTone.ACTIVE && xf < x1) {
            clipRect(left = x0, top = 0f, right = x1, bottom = h) {
                drawRect(
                    Brush.horizontalGradient(listOf(Color.Transparent, colors.glow), startX = xf - glowWidth, endX = xf),
                    Offset(xf - glowWidth, 0f),
                    Size(glowWidth, h),
                )
                drawRect(colors.head, Offset(xf - headWidth, 0f), Size(headWidth, h))
            }
        }
        if (s.start > 0 && x0 > 0f) {
            drawRect(Color.Black, Offset(x0 - gap / 2f, 0f), Size(gap, h), blendMode = BlendMode.Clear)
        }
    }
}

private fun DrawScope.drawFlashes(model: BarModel.Segments, at: List<Long>, alpha: Float, colors: BarColors) {
    val perByte = size.width / model.total.toFloat()
    val line = 2.dp.toPx()
    val halo = 10.dp.toPx()
    at.forEach { start ->
        val x = start * perByte
        drawRect(
            Brush.horizontalGradient(
                listOf(Color.Transparent, colors.flash.copy(alpha = 0.45f * alpha), Color.Transparent),
                startX = x - halo,
                endX = x + halo,
            ),
            Offset(x - halo, 0f),
            Size(halo * 2, size.height),
        )
        drawRect(colors.flash.copy(alpha = alpha), Offset(x - line / 2f, 0f), Size(line, size.height))
    }
}

private fun DrawScope.drawHeat(runs: List<HeatRun>, colors: BarColors) {
    if (runs.isEmpty()) return
    val perBucket = size.width / runs.last().end
    runs.forEach { run ->
        if (run.level <= 0f) return@forEach
        drawRect(
            lerp(colors.track, colors.fill, run.level),
            Offset(run.start * perBucket, 0f),
            Size((run.end - run.start) * perBucket, size.height),
        )
    }
}

/**
 * A heat strip is made of many short runs, so a per-run pattern would look like noise. Instead the state's
 * pattern is punched through the whole strip (needs the offscreen layer).
 */
private fun DrawScope.drawPatternMask(pattern: FillPattern) {
    val w = size.width
    val h = size.height
    when (pattern) {
        FillPattern.SOLID -> Unit
        FillPattern.DASHED -> {
            val dash = (h * 2.5f).coerceAtLeast(6.dp.toPx())
            val gap = (h * 0.75f).coerceAtLeast(2.dp.toPx())
            var x = dash
            while (x < w) {
                drawRect(Color.Black, Offset(x, 0f), Size(gap, h), blendMode = BlendMode.Clear)
                x += dash + gap
            }
        }
        FillPattern.HATCHED -> {
            val step = (h * 1.6f).coerceAtLeast(4.dp.toPx())
            var x = -h
            while (x < w) {
                drawLine(Color.Black, Offset(x, h), Offset(x + h, 0f), strokeWidth = step * 0.3f, blendMode = BlendMode.Clear)
                x += step
            }
        }
        FillPattern.DOTTED -> {
            val dot = h.coerceAtMost(4.dp.toPx())
            var x = dot
            while (x < w) {
                drawRect(Color.Black, Offset(x, 0f), Size(dot, h), blendMode = BlendMode.Clear)
                x += dot * 2f
            }
        }
    }
}

private fun DrawScope.drawIndeterminate(offset: Float?, colors: BarColors, tone: BarTone) {
    val w = size.width
    if (offset != null) {
        val band = w * 0.35f
        val center = offset * w
        drawRect(
            Brush.horizontalGradient(
                listOf(Color.Transparent, colors.fill, Color.Transparent),
                startX = center - band / 2f,
                endX = center + band / 2f,
            ),
        )
        return
    }
    // Static stand-in (reduced motion, or not transferring): an even dash pattern reads as "size unknown".
    val color = if (tone == BarTone.ACTIVE) colors.fill.copy(alpha = 0.55f) else colors.fill.copy(alpha = colors.fill.alpha * 0.5f)
    drawFill(0f, w, color, FillPattern.DASHED)
}
