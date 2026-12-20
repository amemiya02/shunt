package app.shunt.feature.intake

import androidx.annotation.StringRes
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.LinearScale
import androidx.compose.material.icons.outlined.Stream
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.shunt.model.ErrorCode
import app.shunt.model.Links
import app.shunt.model.TaskKind
import app.shunt.ui.LocalShuntColors
import app.shunt.ui.tabular
import kotlin.math.roundToInt

internal fun fileIcon(fileName: String, kind: TaskKind? = null): ImageVector = when (kind) {
    TaskKind.TORRENT -> Icons.Outlined.Hub
    TaskKind.HLS, TaskKind.DASH -> Icons.Outlined.Stream
    else -> when (Links.categoryOf(fileName)) {
        "Video" -> Icons.Outlined.VideoFile
        "Audio" -> Icons.Outlined.AudioFile
        "Archives" -> Icons.Outlined.FolderZip
        "Apps" -> Icons.Outlined.Android
        "Docs" -> Icons.Outlined.Description
        "Images" -> Icons.Outlined.Image
        "Torrents" -> Icons.Outlined.Hub
        else -> Icons.AutoMirrored.Outlined.InsertDriveFile
    }
}

/** A 48 dp tile holding the file-type glyph; the only place the accent tints an icon. */
@Composable
internal fun FileTypeTile(icon: ImageVector, modifier: Modifier = Modifier) {
    Box(
        modifier = modifier
            .size(48.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
    }
}

/** Instrument-style readout: small caps label over a tabular value. */
@Composable
internal fun TelemetryStrip(cells: List<Pair<String, String>>, modifier: Modifier = Modifier) {
    Row(modifier = modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        cells.forEachIndexed { index, (label, value) ->
            Column(modifier = if (index == cells.lastIndex) Modifier.weight(1f) else Modifier) {
                Text(
                    text = label.uppercase(),
                    style = MaterialTheme.typography.labelSmall.copy(letterSpacing = 1.2.sp),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                )
                Text(
                    text = value,
                    style = MaterialTheme.typography.titleMedium.tabular,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Resume Ready / Single Stream. Colour is backed by an icon and a word, never colour alone. */
@Composable
internal fun CapabilityBadge(resumable: Boolean, modifier: Modifier = Modifier) {
    val colors = LocalShuntColors.current
    val tint: Color = if (resumable) colors.success else colors.warning
    val label = stringResource(if (resumable) R.string.intake_badge_resume_ready else R.string.intake_badge_single_stream)
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(tint.copy(alpha = 0.12f))
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = if (resumable) Icons.Outlined.Bolt else Icons.Outlined.LinearScale,
            contentDescription = null,
            tint = tint,
            modifier = Modifier.size(16.dp),
        )
        Spacer(Modifier.width(6.dp))
        Text(text = label, style = MaterialTheme.typography.labelLarge, color = tint)
    }
}

/** Discrete integer slider on the state-based M3 API; [value] stays the single source of truth. */
@Composable
internal fun IntSlider(
    value: Int,
    range: IntRange,
    onValueChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val state = remember(range) {
        SliderState(
            value = value.toFloat(),
            steps = (range.last - range.first - 1).coerceAtLeast(0),
            trackRange = range.first.toFloat()..range.last.toFloat(),
        )
    }
    SideEffect {
        if (state.value.roundToInt() != value) state.value = value.toFloat()
    }
    Slider(
        state = state,
        onValueChange = { raw ->
            state.value = raw
            val snapped = raw.roundToInt().coerceIn(range)
            if (snapped != value) onValueChange(snapped)
        },
        enabled = enabled,
        modifier = modifier,
    )
}

@Composable
internal fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text.uppercase(),
        style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 1.2.sp),
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .padding(top = 20.dp, bottom = 8.dp)
            .semantics { heading() },
    )
}

@StringRes
internal fun errorTitle(code: ErrorCode?): Int = when (code) {
    ErrorCode.NETWORK -> R.string.intake_error_network
    ErrorCode.HTTP_STATUS -> R.string.intake_error_http
    ErrorCode.LINK_EXPIRED -> R.string.intake_error_expired
    ErrorCode.DISK_FULL -> R.string.intake_error_disk_full
    ErrorCode.IO -> R.string.intake_error_io
    ErrorCode.UNSUPPORTED -> R.string.intake_error_unsupported
    ErrorCode.PERMISSION -> R.string.intake_error_permission
    ErrorCode.CANCELLED -> R.string.intake_error_cancelled
    else -> R.string.intake_error_unknown
}

/** "1920×1080", or empty when the playlist does not say. */
internal fun resolutionLabel(width: Int, height: Int): String =
    if (width > 0 && height > 0) "${width}×$height" else ""

internal fun bitrateLabel(bitsPerSecond: Long): String = when {
    bitsPerSecond <= 0 -> ""
    bitsPerSecond >= 1_000_000 -> String.format(java.util.Locale.US, "%.1f Mbps", bitsPerSecond / 1_000_000.0)
    else -> String.format(java.util.Locale.US, "%d kbps", bitsPerSecond / 1000)
}
