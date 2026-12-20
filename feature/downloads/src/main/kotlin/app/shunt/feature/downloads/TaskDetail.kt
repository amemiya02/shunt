package app.shunt.feature.downloads

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.GppMaybe
import androidx.compose.material.icons.outlined.HourglassEmpty
import androidx.compose.material.icons.outlined.LinkOff
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.shunt.model.Format
import app.shunt.model.TaskKind
import app.shunt.model.TaskStatus
import app.shunt.ui.LocalShuntColors

private val DetailGutter = 20.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TaskDetailScreen(
    item: TaskItemUi,
    live: State<Map<String, LiveUi>>,
    speed: SpeedSeries,
    peers: PeersState?,
    canPlay: Boolean,
    showBack: Boolean,
    onClose: () -> Unit,
    actions: TaskActions,
    modifier: Modifier = Modifier,
    snackbarHost: @Composable () -> Unit = {},
) {
    val t = rememberTelemetry(item, live)
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    Scaffold(
        modifier = modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.downloads_detail_title), maxLines = 1) },
                navigationIcon = {
                    IconButton(onClick = onClose) {
                        if (showBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.downloads_back))
                        } else {
                            Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.downloads_close_details))
                        }
                    }
                },
                actions = { RowOverflowMenu(item, actions) },
                windowInsets = WindowInsets.statusBars,
                scrollBehavior = scrollBehavior,
            )
        },
        snackbarHost = snackbarHost,
        contentWindowInsets = WindowInsets.statusBars.union(WindowInsets.ime),
    ) { padding ->
        LazyColumn(
            contentPadding = PaddingValues(top = padding.calculateTopPadding(), bottom = padding.calculateBottomPadding() + 32.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            val advice = errorAdviceOf(item.status, item.errorCode)
            item(key = "header", contentType = "header") { DetailHeader(item, t) }
            item(key = "progress", contentType = "progress") { ProgressBlock(item, t) }
            if (advice != null) {
                item(key = "error", contentType = "error") { ErrorCard(item, advice, actions) }
            }
            // A stopped task's next step lives in the error card; repeating it here would split the call to action.
            item(key = "actions", contentType = "actions") { ActionRow(item, canPlay, showPrimary = advice == null, actions) }
            // A stopped task that never moved in this session has nothing to chart.
            if (item.status != TaskStatus.COMPLETED && (item.status == TaskStatus.RUNNING || speed.peakBps > 0)) {
                item(key = "speed", contentType = "speed") { SpeedCard(speed) }
            }
            item(key = "stats", contentType = "stats") { StatsGrid(statCells(item, t)) }
            item(key = "fields", contentType = "fields") { FieldsBlock(item, actions) }
            kindSection(item, t, peers)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DetailHeader(item: TaskItemUi, t: Telemetry) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = DetailGutter, vertical = 8.dp),
    ) {
        FileTile(item.fileType, selected = false, size = 48.dp)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                item.fileName,
                style = MaterialTheme.typography.titleMedium.copy(textDirection = TextDirection.Content),
                textAlign = layoutStartAlign(),
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(8.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                StatusChip(item.status)
                val sep = stringResource(R.string.downloads_separator)
                Text(
                    joinTelemetry(
                        sep,
                        stringResource(kindLabelRes(item.kind)),
                        if (item.kind == TaskKind.TORRENT && item.sequential) stringResource(R.string.downloads_kind_sequential) else null,
                        if (item.status == TaskStatus.RUNNING && item.kind != TaskKind.TORRENT && t.connections > 0) {
                            stringResource(R.string.downloads_connections_short, t.connections)
                        } else {
                            null
                        },
                    ),
                    style = MaterialTheme.typography.labelMedium.readout,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ProgressBlock(item: TaskItemUi, t: Telemetry) {
    val scheme = MaterialTheme.colorScheme
    Column(Modifier.padding(horizontal = DetailGutter, vertical = 12.dp)) {
        // A flow so the readouts drop under the big figure in a narrow pane instead of being clipped.
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.Bottom,
        ) {
            Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.padding(end = 12.dp)) {
                if (t.fraction != null) {
                    Text(
                        formatPrecisePercent(t.fraction),
                        style = MaterialTheme.typography.displaySmall.readout.copy(fontWeight = FontWeight.Medium),
                        color = scheme.onSurface,
                        maxLines = 1,
                        softWrap = false,
                    )
                    Text(
                        "%",
                        style = MaterialTheme.typography.titleLarge,
                        color = scheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 2.dp, bottom = 6.dp),
                    )
                } else {
                    Text(
                        Format.bytes(t.downloaded),
                        style = MaterialTheme.typography.displaySmall.readout.copy(fontWeight = FontWeight.Medium),
                        color = scheme.onSurface,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
            Column(horizontalAlignment = Alignment.End, modifier = Modifier.padding(bottom = 6.dp)) {
                if (item.status == TaskStatus.RUNNING) {
                    Text(
                        Format.speed(t.speedBps),
                        style = MaterialTheme.typography.titleMedium.readout,
                        color = scheme.primary,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
                Text(
                    if (t.total > 0) {
                        stringResource(R.string.downloads_progress_of, Format.bytes(t.downloaded), Format.bytes(t.total))
                    } else {
                        stringResource(R.string.downloads_unknown_size)
                    },
                    style = MaterialTheme.typography.bodySmall.readout,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.height(12.dp))
        LiveSegmentBar(
            model = t.bar,
            tone = t.tone,
            height = 12.dp,
            stateDescription = barStateDescription(item.status, t.fraction),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ActionRow(item: TaskItemUi, canPlay: Boolean, showPrimary: Boolean, actions: TaskActions) {
    val action = if (showPrimary) primaryActionOf(item.status, item.errorCode) else PrimaryAction.NONE
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = DetailGutter, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (action != PrimaryAction.NONE) {
            val (icon, label) = primaryActionVisual(action)
            Button(onClick = { actions.onPrimary(item) }) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(label)
            }
        }
        if (canPlay) {
            FilledTonalButton(onClick = { actions.onPlay(item) }) {
                Icon(Icons.Outlined.PlayCircle, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.downloads_play_while_downloading))
            }
        }
        if (item.isFinished) {
            OutlinedButton(onClick = { actions.onShare(item) }) {
                Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.downloads_share))
            }
        }
        OutlinedButton(onClick = { actions.onRemove(listOf(item.id)) }) {
            Icon(Icons.Outlined.DeleteOutline, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.downloads_remove_ellipsis))
        }
    }
}

@Composable
private fun ErrorCard(item: TaskItemUi, advice: ErrorAdvice, actions: TaskActions) {
    val scheme = MaterialTheme.colorScheme
    val shunt = LocalShuntColors.current
    val warning = shunt.warning
    val refresh = item.status == TaskStatus.NEEDS_REFRESH
    val container = if (refresh) warning.copy(alpha = 0.12f) else scheme.errorContainer
    val content = if (refresh) scheme.onSurface else scheme.onErrorContainer
    val accent = if (refresh) warning else scheme.error
    Surface(
        color = container,
        contentColor = content,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = DetailGutter, vertical = 8.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(if (refresh) Icons.Outlined.LinkOff else Icons.Outlined.ErrorOutline, contentDescription = null, tint = accent)
                Spacer(Modifier.width(12.dp))
                Text(
                    stringResource(errorTitleRes(advice)),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.semantics { heading() },
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(stringResource(errorBodyRes(advice)), style = MaterialTheme.typography.bodyMedium)
            item.errorMessage?.takeIf { it.isNotBlank() }?.let { message ->
                Spacer(Modifier.height(8.dp))
                SelectionContainer {
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, textDirection = TextDirection.Content),
                        textAlign = layoutStartAlign(),
                        color = content.copy(alpha = 0.8f),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            val (label, onClick) = when (advice.next) {
                NextAction.RETRY -> stringResource(R.string.downloads_retry) to { actions.onResume(item) }
                NextAction.REFRESH_LINK -> stringResource(R.string.downloads_refresh_link) to { actions.onRefreshLink(item) }
                NextAction.REMOVE -> stringResource(R.string.downloads_remove_ellipsis) to { actions.onRemove(listOf(item.id)) }
            }
            // Filled in the card's accent: the one call to action on a tinted surface needs more than a tonal fill.
            Button(
                onClick = onClick,
                colors = ButtonDefaults.buttonColors(
                    containerColor = accent,
                    contentColor = if (refresh) shunt.onWarning else scheme.onError,
                ),
            ) { Text(label) }
        }
    }
}

@Composable
private fun SectionLabel(text: String, modifier: Modifier = Modifier, trailing: String? = null) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            text.uppercase(),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier
                .weight(1f)
                .semantics { heading() },
        )
        if (trailing != null) {
            Text(trailing, style = MaterialTheme.typography.labelMedium.readout, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SpeedCard(speed: SpeedSeries) {
    val scheme = MaterialTheme.colorScheme
    val now = Format.speed(speed.currentBps)
    val peak = Format.speed(speed.peakBps)
    Surface(
        color = scheme.surfaceContainerLow,
        shape = RoundedCornerShape(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = DetailGutter - 4.dp, vertical = 8.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            SectionLabel(stringResource(R.string.downloads_speed_header))
            Spacer(Modifier.height(8.dp))
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalArrangement = Arrangement.spacedBy(2.dp),
                itemVerticalAlignment = Alignment.Bottom,
            ) {
                Text(
                    stringResource(R.string.downloads_speed_now, now),
                    style = MaterialTheme.typography.titleMedium.readout,
                    color = scheme.primary,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(end = 12.dp),
                )
                Text(
                    stringResource(R.string.downloads_speed_peak, peak),
                    style = MaterialTheme.typography.labelLarge.readout,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            Spacer(Modifier.height(12.dp))
            SpeedSparkline(
                series = speed,
                contentDescription = stringResource(R.string.downloads_speed_a11y, now, peak),
                modifier = Modifier.height(96.dp),
            )
            Spacer(Modifier.height(6.dp))
            Row {
                Text(stringResource(R.string.downloads_speed_axis_start), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                Spacer(Modifier.weight(1f))
                Text(stringResource(R.string.downloads_speed_axis_end), style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
            }
        }
    }
}

@Immutable
private data class StatCell(val label: String, val value: String, val emphasis: Boolean = false)

@Composable
private fun statCells(item: TaskItemUi, t: Telemetry): List<StatCell> {
    val running = item.status == TaskStatus.RUNNING
    val cells = ArrayList<StatCell>(12)
    cells += StatCell(stringResource(R.string.downloads_stat_size), if (t.total > 0) Format.bytes(t.total) else "—")
    cells += StatCell(stringResource(R.string.downloads_stat_downloaded), Format.bytes(t.downloaded))
    if (item.status != TaskStatus.COMPLETED) {
        cells += StatCell(stringResource(R.string.downloads_stat_speed), if (t.live) Format.speed(t.speedBps) else "—", emphasis = running)
        cells += StatCell(stringResource(R.string.downloads_stat_eta), if (running) Format.eta(t.etaSeconds) else "—")
    }
    val end = item.completedAt ?: System.currentTimeMillis()
    if (item.createdAt > 0) {
        cells += StatCell(stringResource(R.string.downloads_stat_elapsed), formatDuration(((end - item.createdAt) / 1000).coerceAtLeast(0)))
    }
    when (item.kind) {
        TaskKind.TORRENT -> {
            cells += StatCell(stringResource(R.string.downloads_stat_peers), if (t.live) t.peers.toString() else "—")
            cells += StatCell(stringResource(R.string.downloads_stat_seeds), if (t.live) t.seeds.toString() else "—")
            cells += StatCell(stringResource(R.string.downloads_stat_upload), if (t.live) Format.speed(t.uploadBps) else "—")
            cells += StatCell(stringResource(R.string.downloads_stat_uploaded), Format.bytes(t.uploaded))
            cells += StatCell(stringResource(R.string.downloads_stat_ratio), formatRatio(t.uploaded, t.downloaded))
        }
        TaskKind.HTTP -> {
            cells += StatCell(
                stringResource(R.string.downloads_stat_connections),
                if (t.live) "${t.connections} / ${item.connections}" else item.connections.toString(),
            )
            cells += StatCell(
                stringResource(R.string.downloads_stat_resumable),
                stringResource(if (item.resumable) R.string.downloads_yes else R.string.downloads_no_single_stream),
            )
        }
        TaskKind.HLS, TaskKind.DASH -> {
            val pieces = (t.bar as? BarModel.Pieces)?.bits
            if (pieces != null) cells += StatCell(stringResource(R.string.downloads_stat_chunks), "${pieces.done} / ${pieces.size}")
            if (t.live) cells += StatCell(stringResource(R.string.downloads_stat_connections), t.connections.toString())
        }
    }
    return cells
}

@Composable
private fun StatsGrid(cells: List<StatCell>) {
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = DetailGutter, vertical = 12.dp),
    ) {
        val columns = (maxWidth / 150.dp).toInt().coerceIn(2, 4)
        Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
            cells.chunked(columns).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { cell -> StatTile(cell, Modifier.weight(1f)) }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

@Composable
private fun StatTile(cell: StatCell, modifier: Modifier = Modifier) {
    Column(modifier.semantics(mergeDescendants = true) {}) {
        Text(cell.label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2)
        Spacer(Modifier.height(2.dp))
        Text(
            cell.value,
            style = MaterialTheme.typography.titleMedium.readout,
            color = if (cell.emphasis) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

@Composable
private fun FieldsBlock(item: TaskItemUi, actions: TaskActions) {
    val savePath = stringResource(R.string.downloads_field_save_path)
    val source = stringResource(R.string.downloads_field_source)
    val page = stringResource(R.string.downloads_field_page)
    val sha = stringResource(R.string.downloads_field_sha256)
    val expected = stringResource(R.string.downloads_field_expected)
    val checksum = checksumStateOf(item.expectedChecksum, item.actualChecksum, item.status, item.errorCode)
    Column(Modifier.padding(vertical = 8.dp)) {
        CopyField(savePath, item.finalPath, mono = false) { actions.onCopy(item.finalPath, savePath) }
        CopyField(source, item.sourceUrl, mono = false) { actions.onCopy(item.sourceUrl, source) }
        item.pageUrl?.takeIf { it.isNotBlank() }?.let { url -> CopyField(page, url, mono = false) { actions.onCopy(url, page) } }
        val actual = parseChecksum(item.actualChecksum)?.takeIf { it.first == "sha256" }?.second
        if (actual != null) {
            CopyField(sha, actual, mono = true, badge = { ChecksumBadge(checksum) }) { actions.onCopy(actual, sha) }
        } else if (item.expectedChecksum != null) {
            val shown = parseChecksum(item.expectedChecksum)?.let { "${it.first}:${it.second}" } ?: item.expectedChecksum
            CopyField(expected, shown, mono = true, badge = { ChecksumBadge(checksum) }) { actions.onCopy(shown, expected) }
        }
    }
}

@Composable
private fun CopyField(
    label: String,
    value: String,
    mono: Boolean,
    badge: (@Composable () -> Unit)? = null,
    onCopy: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = DetailGutter, end = 8.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                badge?.invoke()
            }
            Spacer(Modifier.height(2.dp))
            SelectionContainer {
                Text(
                    value,
                    style = if (mono) {
                        MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, textDirection = TextDirection.Content)
                    } else {
                        MaterialTheme.typography.bodyMedium.copy(textDirection = TextDirection.Content)
                    },
                    textAlign = layoutStartAlign(),
                    maxLines = 4,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
        IconButton(onClick = onCopy) {
            Icon(
                Icons.Outlined.ContentCopy,
                contentDescription = stringResource(R.string.downloads_copy_value, label),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun ChecksumBadge(state: ChecksumState) {
    val scheme = MaterialTheme.colorScheme
    val semantic = LocalShuntColors.current
    val (icon, label, color) = when (state) {
        ChecksumState.NONE -> return
        ChecksumState.VERIFIED -> Triple(Icons.Outlined.CheckCircle, stringResource(R.string.downloads_checksum_verified), semantic.success)
        ChecksumState.MISMATCH -> Triple(Icons.Outlined.GppMaybe, stringResource(R.string.downloads_checksum_mismatch), scheme.error)
        ChecksumState.PENDING -> Triple(Icons.Outlined.HourglassEmpty, stringResource(R.string.downloads_checksum_pending), scheme.onSurfaceVariant)
    }
    Badge(icon, label, color)
}

@Composable
private fun Badge(icon: ImageVector, label: String, color: Color) {
    Surface(shape = RoundedCornerShape(6.dp), color = color.copy(alpha = 0.14f), contentColor = color) {
        Row(
            Modifier.padding(start = 4.dp, end = 6.dp, top = 1.dp, bottom = 1.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(12.dp))
            Text(label, style = MaterialTheme.typography.labelSmall)
        }
    }
}

private fun LazyListScope.kindSection(item: TaskItemUi, t: Telemetry, peers: PeersState?) {
    when (item.kind) {
        TaskKind.HTTP -> {
            val segments = (t.bar as? BarModel.Segments)?.segments ?: return
            item(key = "segments-header", contentType = "section") {
                SectionLabel(
                    stringResource(R.string.downloads_segments_header),
                    trailing = pluralStringResource(
                        R.plurals.downloads_segments_summary,
                        segments.size,
                        segments.size,
                        segments.count { it.active },
                    ),
                    modifier = Modifier.padding(start = DetailGutter, end = DetailGutter, top = 20.dp, bottom = 4.dp),
                )
            }
            itemsIndexed(segments, key = { _, s -> "segment-${s.start}" }, contentType = { _, _ -> "segment" }) { index, s ->
                SegmentRow(index + 1, s, t.tone)
            }
        }
        TaskKind.TORRENT -> {
            if (peers == null) return
            item(key = "peers-header", contentType = "section") {
                SectionLabel(
                    stringResource(R.string.downloads_peers_header),
                    trailing = (peers as? PeersState.Loaded)?.peers?.size?.toString(),
                    modifier = Modifier.padding(start = DetailGutter, end = DetailGutter, top = 20.dp, bottom = 4.dp),
                )
            }
            when (peers) {
                PeersState.Loading -> Unit
                is PeersState.Failed -> item(key = "peers-error", contentType = "note") {
                    Note(stringResource(R.string.downloads_peers_error))
                }
                is PeersState.Loaded -> if (peers.peers.isEmpty()) {
                    item(key = "peers-empty", contentType = "note") { Note(stringResource(R.string.downloads_peers_empty)) }
                } else {
                    items(peers.peers, key = { "peer-${it.address}" }, contentType = { "peer" }) { PeerRow(it) }
                }
            }
        }
        TaskKind.HLS, TaskKind.DASH -> Unit
    }
}

@Composable
private fun Note(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = DetailGutter, vertical = 8.dp),
    )
}

@Composable
private fun SegmentRow(index: Int, s: SegmentUi, tone: BarTone) {
    val scheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 44.dp)
            .padding(horizontal = DetailGutter, vertical = 6.dp)
            .semantics(mergeDescendants = true) {},
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.downloads_segment_index, index),
            style = MaterialTheme.typography.labelMedium.readout,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.widthIn(min = 32.dp),
        )
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.downloads_segment_range, Format.bytes(s.start), Format.bytes(s.end + 1)),
                    style = MaterialTheme.typography.bodySmall.readout,
                    color = scheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
                if (s.active && tone == BarTone.ACTIVE) {
                    Box(
                        Modifier
                            .size(6.dp)
                            .background(scheme.primary, CircleShape),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.downloads_segment_active), style = MaterialTheme.typography.labelSmall, color = scheme.primary)
                }
            }
            Spacer(Modifier.height(4.dp))
            LiveSegmentBar(BarModel.Fraction(s.fraction), if (s.fraction >= 1f) BarTone.DONE else tone, height = 3.dp)
        }
        Text(
            stringResource(R.string.downloads_percent, formatPercentValue(s.fraction)),
            style = MaterialTheme.typography.labelMedium.readout,
            color = scheme.onSurfaceVariant,
            modifier = Modifier
                .padding(start = 12.dp)
                .widthIn(min = 40.dp),
        )
    }
}

@Composable
private fun PeerRow(peer: PeerUi) {
    val scheme = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = DetailGutter, vertical = 8.dp)
            .semantics(mergeDescendants = true) {},
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    peer.address,
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace, textDirection = TextDirection.Content),
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (peer.client.isNotBlank()) {
                    Text(peer.client, style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Column(horizontalAlignment = Alignment.End, modifier = Modifier.padding(start = 12.dp)) {
                Text(
                    stringResource(R.string.downloads_aggregate_down, Format.speed(peer.downBps)),
                    style = MaterialTheme.typography.labelMedium.readout,
                    color = scheme.onSurface,
                )
                Text(
                    stringResource(R.string.downloads_aggregate_up, Format.speed(peer.upBps)),
                    style = MaterialTheme.typography.labelSmall.readout,
                    color = scheme.onSurfaceVariant,
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        LiveSegmentBar(BarModel.Fraction(peer.progress), BarTone.QUEUED, height = 2.dp)
    }
}
