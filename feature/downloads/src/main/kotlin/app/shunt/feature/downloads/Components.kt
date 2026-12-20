package app.shunt.feature.downloads

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.Merge
import androidx.compose.material.icons.outlined.Movie
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.Schedule
import androidx.compose.material.icons.outlined.Stream
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material.icons.outlined.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.ResolvedTextDirection
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.shunt.model.Format
import app.shunt.model.TaskKind
import app.shunt.model.TaskStatus
import app.shunt.ui.LocalShuntColors
import app.shunt.ui.tabular
import java.util.Locale
import kotlin.math.ceil

/** Merges a row's persisted task with its live slice; the read of [live] happens inside, so only this row's scope reacts. */
@Composable
internal fun rememberTelemetry(item: TaskItemUi, live: State<Map<String, LiveUi>>): Telemetry {
    val telemetry by remember(item, live) { derivedStateOf { telemetryOf(item, live.value[item.id]) } }
    return telemetry
}

internal fun FileType.icon(): ImageVector = when (this) {
    FileType.VIDEO -> Icons.Outlined.Movie
    FileType.AUDIO -> Icons.Outlined.MusicNote
    FileType.ARCHIVE -> Icons.Outlined.FolderZip
    FileType.APP -> Icons.Outlined.Android
    FileType.DOCUMENT -> Icons.Outlined.Description
    FileType.IMAGE -> Icons.Outlined.Image
    FileType.TORRENT -> Icons.Outlined.Hub
    FileType.STREAM -> Icons.Outlined.Stream
    FileType.OTHER -> Icons.AutoMirrored.Outlined.InsertDriveFile
}

/** Neutral square tile; the accent colour is reserved for live progress. In selection mode it flips to a check. */
@Composable
internal fun FileTile(type: FileType, selected: Boolean, modifier: Modifier = Modifier, size: Dp = 40.dp) {
    val scheme = MaterialTheme.colorScheme
    Box(
        modifier
            .size(size)
            .clip(RoundedCornerShape(size / 4))
            .background(if (selected) scheme.primary else scheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedVisibility(visible = !selected, enter = fadeIn() + scaleIn(initialScale = 0.8f), exit = fadeOut() + scaleOut(targetScale = 0.8f)) {
            Icon(type.icon(), contentDescription = null, tint = scheme.onSurfaceVariant, modifier = Modifier.size(size * 0.5f))
        }
        AnimatedVisibility(visible = selected, enter = fadeIn() + scaleIn(initialScale = 0.6f), exit = fadeOut() + scaleOut(targetScale = 0.6f)) {
            Icon(Icons.Outlined.Check, contentDescription = null, tint = scheme.onPrimary, modifier = Modifier.size(size * 0.55f))
        }
    }
}

@Immutable
private data class ChipStyle(val container: Color, val content: Color, val icon: ImageVector)

@Composable
internal fun statusLabel(status: TaskStatus): String = stringResource(
    when (status) {
        TaskStatus.QUEUED -> R.string.downloads_status_queued
        TaskStatus.RUNNING -> R.string.downloads_status_running
        TaskStatus.PAUSED -> R.string.downloads_status_paused
        TaskStatus.WAITING_NETWORK -> R.string.downloads_status_waiting_network
        TaskStatus.NEEDS_REFRESH -> R.string.downloads_status_needs_refresh
        TaskStatus.POSTPROCESSING -> R.string.downloads_status_postprocessing
        TaskStatus.SEEDING -> R.string.downloads_status_seeding
        TaskStatus.COMPLETED -> R.string.downloads_status_completed
        TaskStatus.FAILED -> R.string.downloads_status_failed
    },
)

/** Icon + text label for every non-running state, so status never depends on colour alone. */
@Composable
internal fun StatusChip(status: TaskStatus, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalShuntColors.current
    val style = when (status) {
        TaskStatus.QUEUED -> ChipStyle(scheme.surfaceContainerHighest, scheme.onSurfaceVariant, Icons.Outlined.Schedule)
        TaskStatus.WAITING_NETWORK -> ChipStyle(scheme.surfaceContainerHighest, scheme.onSurfaceVariant, Icons.Outlined.WifiOff)
        TaskStatus.PAUSED -> ChipStyle(scheme.secondaryContainer, scheme.onSecondaryContainer, Icons.Outlined.Pause)
        TaskStatus.FAILED -> ChipStyle(scheme.errorContainer, scheme.onErrorContainer, Icons.Outlined.ErrorOutline)
        TaskStatus.NEEDS_REFRESH -> ChipStyle(semantic.warning.copy(alpha = 0.16f), semantic.warning, Icons.Outlined.LinkOff)
        TaskStatus.POSTPROCESSING -> ChipStyle(scheme.secondaryContainer, scheme.onSecondaryContainer, Icons.Outlined.Merge)
        TaskStatus.SEEDING -> ChipStyle(semantic.success.copy(alpha = 0.16f), semantic.success, Icons.Outlined.Upload)
        TaskStatus.COMPLETED -> ChipStyle(semantic.success.copy(alpha = 0.16f), semantic.success, Icons.Outlined.CheckCircle)
        TaskStatus.RUNNING -> return
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(6.dp),
        color = style.container,
        contentColor = style.content,
    ) {
        Row(
            Modifier.padding(PaddingValues(start = 6.dp, end = 8.dp, top = 2.dp, bottom = 2.dp)),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(style.icon, contentDescription = null, modifier = Modifier.size(14.dp))
            Text(statusLabel(status), style = MaterialTheme.typography.labelMedium, maxLines = 1)
        }
    }
}

/**
 * Single-line file name that ellipsizes in the middle and always keeps the extension (and the end of the stem)
 * visible: `ubuntu-24.04.1-desk…-amd64.iso`. The run follows the name's own direction so a Latin name keeps
 * its order inside an RTL layout.
 */
@Composable
internal fun MiddleEllipsisText(
    text: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
) {
    val parts = remember(text) { splitForMiddleEllipsis(text) }
    val textDirection = remember(text) { if (isRtlText(text)) LayoutDirection.Rtl else LayoutDirection.Ltr }
    val head = remember { HeadExtent() }
    // The Box aligns to the UI's start edge; only the inner run adopts the name's own direction.
    Box(modifier.clearAndSetSemantics { contentDescription = text }, contentAlignment = Alignment.CenterStart) {
        CompositionLocalProvider(LocalLayoutDirection provides textDirection) {
            Layout(
                content = {
                    Text(
                        parts.head,
                        style = style,
                        color = color,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        onTextLayout = head::update,
                    )
                    if (parts.tail.isNotEmpty()) Text(parts.tail, style = style, color = color, maxLines = 1, softWrap = false)
                },
            ) { measurables, constraints ->
                val loose = constraints.copy(minWidth = 0)
                val tail = measurables.getOrNull(1)?.measure(loose)
                val tailWidth = tail?.width ?: 0
                val headPlaceable = measurables[0].measure(loose.copy(maxWidth = (loose.maxWidth - tailWidth).coerceAtLeast(0)))
                // An ellipsized Text reports the full width it was given; butt the tail against the glyphs instead.
                val used = head.visibleWidth.coerceIn(0, headPlaceable.width)
                val height = maxOf(headPlaceable.height, tail?.height ?: 0)
                layout(used + tailWidth, height) {
                    headPlaceable.placeRelative(0, (height - headPlaceable.height) / 2)
                    tail?.placeRelative(used, (height - tail.height) / 2)
                }
            }
        }
    }
}

/** Written from the head's onTextLayout, which runs inside its measure, so the parent reads it in the same pass. */
private class HeadExtent {
    var visibleWidth = 0
        private set

    fun update(result: TextLayoutResult) {
        if (result.lineCount == 0) {
            visibleWidth = 0
            return
        }
        val extent = if (result.getParagraphDirection(0) == ResolvedTextDirection.Rtl) {
            result.size.width - result.getLineLeft(0)
        } else {
            result.getLineRight(0)
        }
        visibleWidth = ceil(extent).toInt()
    }
}

/**
 * Tabular digits plus content-derived direction: a readout like `3.49 / 5.56 GB` keeps its order inside an RTL
 * layout instead of being reshuffled by the bidi algorithm.
 */
internal val TextStyle.readout: TextStyle get() = tabular.copy(textDirection = TextDirection.Content)

/** Aligns to the layout's start edge even when the text's own direction differs (e.g. a Latin path in RTL). */
@Composable
internal fun layoutStartAlign(): TextAlign =
    if (LocalLayoutDirection.current == LayoutDirection.Rtl) TextAlign.Right else TextAlign.Left

internal fun kindLabelRes(kind: TaskKind): Int = when (kind) {
    TaskKind.HTTP -> R.string.downloads_kind_http
    TaskKind.HLS -> R.string.downloads_kind_hls
    TaskKind.DASH -> R.string.downloads_kind_dash
    TaskKind.TORRENT -> R.string.downloads_kind_torrent
}

internal fun formatPercentValue(fraction: Float): String = percentOf(fraction).toString()

internal fun formatPrecisePercent(fraction: Float): String = String.format(Locale.getDefault(), "%.1f", precisePercent(fraction))

internal fun formatRatio(uploaded: Long, downloaded: Long): String =
    if (downloaded <= 0) "—" else String.format(Locale.getDefault(), "%.2f", uploaded.toDouble() / downloaded)

/** Like [Format.eta] but rolls over to days, for elapsed times of long-lived tasks. */
internal fun formatDuration(seconds: Long): String =
    if (seconds >= 86_400) "${seconds / 86_400}d ${(seconds % 86_400) / 3_600}h" else Format.eta(seconds)

/**
 * `3.49 / 5.56 GB` when both sides share a unit, else `612 MB / 1.28 GB`; returns the two arguments for the
 * `downloads_progress_of` template.
 */
internal fun compactProgress(done: Long, total: Long): Pair<String, String> {
    val a = Format.bytes(done)
    val b = Format.bytes(total)
    val unitA = a.substringAfterLast(' ', "")
    val unitB = b.substringAfterLast(' ', "")
    return if (unitA.isNotEmpty() && unitA == unitB) a.substringBeforeLast(' ') to b else a to b
}

/** Dot-joined telemetry fragments; [separator] comes from resources so locales can change it. */
internal fun joinTelemetry(separator: String, vararg parts: String?): String =
    parts.filterNot { it.isNullOrEmpty() }.joinToString(separator)
