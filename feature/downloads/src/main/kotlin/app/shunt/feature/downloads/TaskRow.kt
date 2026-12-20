package app.shunt.feature.downloads

import android.text.format.DateUtils
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Replay
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.shunt.model.Format
import app.shunt.model.TaskKind
import app.shunt.model.TaskStatus
import app.shunt.ui.LocalShuntColors

/** Everything a row or the detail can ask the host to do. Implemented once by the pane; no-op in previews. */
@Stable
internal interface TaskActions {
    fun onOpenDetail(item: TaskItemUi)
    fun onToggleSelect(item: TaskItemUi)
    fun onPrimary(item: TaskItemUi)
    fun onResume(item: TaskItemUi)
    fun onRefreshLink(item: TaskItemUi)
    fun onOpenFile(item: TaskItemUi)
    fun onShare(item: TaskItemUi)
    fun onCopy(text: String, label: String)
    fun onRemove(ids: List<String>)
    fun onPlay(item: TaskItemUi)

    companion object {
        val None: TaskActions = object : TaskActions {
            override fun onOpenDetail(item: TaskItemUi) = Unit
            override fun onToggleSelect(item: TaskItemUi) = Unit
            override fun onPrimary(item: TaskItemUi) = Unit
            override fun onResume(item: TaskItemUi) = Unit
            override fun onRefreshLink(item: TaskItemUi) = Unit
            override fun onOpenFile(item: TaskItemUi) = Unit
            override fun onShare(item: TaskItemUi) = Unit
            override fun onCopy(text: String, label: String) = Unit
            override fun onRemove(ids: List<String>) = Unit
            override fun onPlay(item: TaskItemUi) = Unit
        }
    }
}

@OptIn(ExperimentalFoundationApi::class, ExperimentalLayoutApi::class)
@Composable
internal fun TaskRow(
    item: TaskItemUi,
    telemetry: Telemetry,
    selected: Boolean,
    selectionMode: Boolean,
    highlighted: Boolean,
    actions: TaskActions,
    modifier: Modifier = Modifier,
) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(16.dp)
    // Selection is a primary tint plus an outline (not a container role) so status chips keep their own fill.
    val container = when {
        selected -> scheme.primaryContainer.copy(alpha = 0.5f).compositeOver(scheme.surfaceContainerLow)
        highlighted -> scheme.surfaceContainerHigh
        else -> scheme.surfaceContainerLow
    }
    val showDetails = stringResource(R.string.downloads_show_details)
    val select = stringResource(R.string.downloads_select)
    Surface(
        color = container,
        contentColor = scheme.onSurface,
        shape = shape,
        border = if (selected) BorderStroke(1.dp, scheme.primary.copy(alpha = 0.7f)) else null,
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .combinedClickable(
                onClickLabel = if (selectionMode) select else showDetails,
                onLongClickLabel = select,
                onLongClick = { actions.onToggleSelect(item) },
                onClick = { if (selectionMode) actions.onToggleSelect(item) else actions.onOpenDetail(item) },
            )
            .semantics(mergeDescendants = true) { if (selectionMode) this.selected = selected },
    ) {
        Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 12.dp)) {
            FileTile(item.fileType, selected, Modifier.padding(top = 4.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                    MiddleEllipsisText(
                        item.fileName,
                        style = MaterialTheme.typography.titleSmall,
                        color = scheme.onSurface,
                        modifier = Modifier.weight(1f),
                    )
                    PrimaryActionButton(item, actions)
                    RowOverflowMenu(item, actions)
                }
                Column(Modifier.padding(end = 12.dp)) {
                    LiveSegmentBar(
                        model = telemetry.bar,
                        tone = telemetry.tone,
                        stateDescription = barStateDescription(item.status, telemetry.fraction),
                    )
                    Spacer(Modifier.height(8.dp))
                    TelemetryLine(item, telemetry)
                }
            }
        }
    }
}

@Composable
internal fun barStateDescription(status: TaskStatus, fraction: Float?): String {
    val label = statusLabel(status)
    return if (fraction == null) label else stringResource(R.string.downloads_bar_state, label, stringResource(R.string.downloads_percent, formatPercentValue(fraction)))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TelemetryLine(item: TaskItemUi, t: Telemetry) {
    val scheme = MaterialTheme.colorScheme
    val sep = stringResource(R.string.downloads_separator)
    val style = MaterialTheme.typography.labelMedium.readout
    val left = when {
        item.status == TaskStatus.COMPLETED -> Format.bytes(t.total.takeIf { it > 0 } ?: t.downloaded)
        item.status == TaskStatus.FAILED -> errorTitle(errorAdviceOf(item.status, item.errorCode))
        t.total > 0 -> {
            val (done, total) = compactProgress(t.downloaded, t.total)
            joinTelemetry(
                sep,
                stringResource(R.string.downloads_progress_of, done, total),
                // While running the bar and speed carry the motion; a stopped row has room for the percentage.
                t.fraction?.takeIf { item.status != TaskStatus.RUNNING }?.let { stringResource(R.string.downloads_percent, formatPercentValue(it)) },
            )
        }
        t.downloaded > 0 -> Format.bytes(t.downloaded)
        else -> stringResource(R.string.downloads_unknown_size)
    }
    val count = if (item.kind == TaskKind.TORRENT) {
        if (t.live) pluralStringResource(R.plurals.downloads_peers_short, t.peers, t.peers) else null
    } else {
        if (t.live && t.connections > 0) stringResource(R.string.downloads_connections_short, t.connections) else null
    }
    val right = when (item.status) {
        TaskStatus.RUNNING -> joinTelemetry(
            sep,
            Format.speed(t.speedBps),
            t.etaSeconds.takeIf { it >= 0 }?.let { stringResource(R.string.downloads_eta_left, Format.eta(it)) },
            count,
        )
        TaskStatus.SEEDING -> joinTelemetry(sep, stringResource(R.string.downloads_aggregate_up, Format.speed(t.uploadBps)), count)
        TaskStatus.COMPLETED -> item.completedAt?.let {
            DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
        }
        else -> null
    }
    FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        // Trailing gap on the first group (not leading on the second) so a wrapped second line starts flush.
        // The group is itself a flow so the chip and the figures can stack at large font scales.
        FlowRow(
            modifier = Modifier.padding(end = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
            itemVerticalAlignment = Alignment.CenterVertically,
        ) {
            if (item.status != TaskStatus.RUNNING && item.status != TaskStatus.COMPLETED) StatusChip(item.status)
            Text(
                left,
                style = style,
                color = if (item.status == TaskStatus.FAILED) scheme.error else scheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (right != null) {
            Text(
                right,
                style = style.copy(fontWeight = FontWeight.Medium),
                color = if (item.status == TaskStatus.RUNNING) scheme.onSurface else scheme.onSurfaceVariant,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PrimaryActionButton(item: TaskItemUi, actions: TaskActions) {
    val action = primaryActionOf(item.status, item.errorCode)
    if (action == PrimaryAction.NONE) return
    val (icon, label) = primaryActionVisual(action)
    val tint = when (action) {
        PrimaryAction.REFRESH_LINK -> LocalShuntColors.current.warning
        PrimaryAction.RETRY, PrimaryAction.RESUME -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    IconButton(onClick = { actions.onPrimary(item) }, colors = IconButtonDefaults.iconButtonColors(contentColor = tint)) {
        Icon(icon, contentDescription = label)
    }
}

@Composable
internal fun primaryActionVisual(action: PrimaryAction): Pair<ImageVector, String> = when (action) {
    PrimaryAction.PAUSE -> Icons.Outlined.Pause to stringResource(R.string.downloads_pause)
    PrimaryAction.RESUME -> Icons.Outlined.PlayArrow to stringResource(R.string.downloads_resume)
    PrimaryAction.RETRY -> Icons.Outlined.Replay to stringResource(R.string.downloads_retry)
    PrimaryAction.REFRESH_LINK -> Icons.Outlined.Link to stringResource(R.string.downloads_refresh_link)
    PrimaryAction.OPEN -> Icons.AutoMirrored.Outlined.OpenInNew to stringResource(R.string.downloads_open)
    PrimaryAction.NONE -> Icons.Outlined.MoreVert to ""
}

@Composable
internal fun RowOverflowMenu(item: TaskItemUi, actions: TaskActions) {
    var open by rememberSaveable(item.id) { mutableStateOf(false) }
    val linkLabel = stringResource(R.string.downloads_clip_label_link)
    Box {
        IconButton(onClick = { open = true }) {
            Icon(Icons.Outlined.MoreVert, contentDescription = stringResource(R.string.downloads_more_options))
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            if (item.isFinished) {
                MenuEntry(Icons.AutoMirrored.Outlined.OpenInNew, stringResource(R.string.downloads_open)) { open = false; actions.onOpenFile(item) }
                MenuEntry(Icons.Outlined.Share, stringResource(R.string.downloads_share)) { open = false; actions.onShare(item) }
            }
            if (item.canCopyLink) {
                MenuEntry(Icons.Outlined.ContentCopy, stringResource(R.string.downloads_copy_link)) {
                    open = false
                    actions.onCopy(item.sourceUrl, linkLabel)
                }
            }
            MenuEntry(Icons.Outlined.DeleteOutline, stringResource(R.string.downloads_remove_ellipsis)) {
                open = false
                actions.onRemove(listOf(item.id))
            }
        }
    }
}

@Composable
private fun MenuEntry(icon: ImageVector, label: String, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(label) },
        leadingIcon = { Icon(icon, contentDescription = null) },
        onClick = onClick,
    )
}

@Composable
internal fun errorTitle(advice: ErrorAdvice?): String = stringResource(errorTitleRes(advice))

internal fun errorTitleRes(advice: ErrorAdvice?): Int = when (advice) {
    ErrorAdvice.NETWORK -> R.string.downloads_error_network_title
    ErrorAdvice.HTTP_STATUS -> R.string.downloads_error_http_title
    ErrorAdvice.LINK_EXPIRED -> R.string.downloads_error_expired_title
    ErrorAdvice.DISK_FULL -> R.string.downloads_error_disk_title
    ErrorAdvice.IO -> R.string.downloads_error_io_title
    ErrorAdvice.FILE_CHANGED -> R.string.downloads_error_changed_title
    ErrorAdvice.UNSUPPORTED -> R.string.downloads_error_unsupported_title
    ErrorAdvice.CANCELLED -> R.string.downloads_error_cancelled_title
    ErrorAdvice.CHECKSUM_MISMATCH -> R.string.downloads_error_checksum_title
    ErrorAdvice.PERMISSION -> R.string.downloads_error_permission_title
    ErrorAdvice.UNKNOWN, null -> R.string.downloads_error_unknown_title
}

internal fun errorBodyRes(advice: ErrorAdvice): Int = when (advice) {
    ErrorAdvice.NETWORK -> R.string.downloads_error_network_body
    ErrorAdvice.HTTP_STATUS -> R.string.downloads_error_http_body
    ErrorAdvice.LINK_EXPIRED -> R.string.downloads_error_expired_body
    ErrorAdvice.DISK_FULL -> R.string.downloads_error_disk_body
    ErrorAdvice.IO -> R.string.downloads_error_io_body
    ErrorAdvice.FILE_CHANGED -> R.string.downloads_error_changed_body
    ErrorAdvice.UNSUPPORTED -> R.string.downloads_error_unsupported_body
    ErrorAdvice.CANCELLED -> R.string.downloads_error_cancelled_body
    ErrorAdvice.CHECKSUM_MISMATCH -> R.string.downloads_error_checksum_body
    ErrorAdvice.PERMISSION -> R.string.downloads_error_permission_body
    ErrorAdvice.UNKNOWN -> R.string.downloads_error_unknown_body
}
