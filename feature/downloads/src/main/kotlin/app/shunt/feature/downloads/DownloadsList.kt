package app.shunt.feature.downloads

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.PauseCircle
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.PlayCircle
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.TopAppBarScrollBehavior
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import app.shunt.model.Format

/** List-level commands (top bars, FAB, multi-select). */
@Stable
internal interface ListActions {
    fun onAdd()
    fun onPauseAll()
    fun onResumeAll()
    fun onClearSelection()
    fun onSelectAll()
    fun onPauseSelected()
    fun onResumeSelected()
    fun onRemoveSelected()

    companion object {
        val None: ListActions = object : ListActions {
            override fun onAdd() = Unit
            override fun onPauseAll() = Unit
            override fun onResumeAll() = Unit
            override fun onClearSelection() = Unit
            override fun onSelectAll() = Unit
            override fun onPauseSelected() = Unit
            override fun onResumeSelected() = Unit
            override fun onRemoveSelected() = Unit
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DownloadsListScreen(
    filter: DownloadsFilter,
    items: List<TaskItemUi>,
    live: State<Map<String, LiveUi>>,
    aggregate: State<Aggregate>,
    selection: Set<String>,
    highlightedId: String?,
    listState: LazyListState,
    actions: TaskActions,
    listActions: ListActions,
    modifier: Modifier = Modifier,
    snackbarHost: @Composable () -> Unit = {},
) {
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()
    var fabWanted by remember { mutableStateOf(true) }
    val fabConnection = remember {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                if (available.y < -1f) fabWanted = false else if (available.y > 1f) fabWanted = true
                return Offset.Zero
            }
        }
    }
    val atTop by remember(listState) {
        derivedStateOf { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0 }
    }
    val selectionMode = selection.isNotEmpty()

    Scaffold(
        modifier = modifier
            .nestedScroll(scrollBehavior.nestedScrollConnection)
            .nestedScroll(fabConnection),
        topBar = {
            AnimatedContent(
                targetState = selectionMode,
                transitionSpec = { fadeIn() togetherWith fadeOut() },
                label = "topBar",
            ) { selecting ->
                if (selecting) {
                    SelectionTopBar(items, selection, listActions)
                } else {
                    MainTopBar(filter, items, aggregate, listActions, scrollBehavior)
                }
            }
        },
        floatingActionButton = {
            AnimatedVisibility(
                visible = (fabWanted || atTop) && !selectionMode,
                enter = slideInVertically { it } + fadeIn(),
                exit = slideOutVertically { it } + fadeOut(),
            ) {
                ExtendedFloatingActionButton(
                    onClick = listActions::onAdd,
                    icon = { Icon(Icons.Outlined.Add, contentDescription = null) },
                    text = { Text(stringResource(R.string.downloads_new)) },
                )
            }
        },
        snackbarHost = snackbarHost,
        contentWindowInsets = WindowInsets.statusBars.union(WindowInsets.ime),
    ) { padding ->
        if (items.isEmpty()) {
            EmptyState(filter, onAdd = listActions::onAdd, modifier = Modifier.padding(padding))
        } else {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(
                    start = 12.dp,
                    end = 12.dp,
                    top = padding.calculateTopPadding() + 4.dp,
                    bottom = padding.calculateBottomPadding() + 96.dp,
                ),
                verticalArrangement = Arrangement.spacedBy(6.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(items, key = { it.id }, contentType = { "task" }) { item ->
                    val telemetry = rememberTelemetry(item, live)
                    TaskRow(
                        item = item,
                        telemetry = telemetry,
                        selected = item.id in selection,
                        selectionMode = selectionMode,
                        highlighted = item.id == highlightedId,
                        actions = actions,
                        modifier = Modifier.animateItem(),
                    )
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MainTopBar(
    filter: DownloadsFilter,
    items: List<TaskItemUi>,
    aggregate: State<Aggregate>,
    listActions: ListActions,
    scrollBehavior: TopAppBarScrollBehavior,
) {
    TopAppBar(
        title = {
            Column {
                Text(
                    stringResource(if (filter == DownloadsFilter.ACTIVE) R.string.downloads_title_active else R.string.downloads_title_completed),
                    style = MaterialTheme.typography.titleLarge,
                    maxLines = 1,
                )
                if (filter == DownloadsFilter.ACTIVE) AggregateLine(aggregate) else CompletedSummary(items)
            }
        },
        actions = {
            if (filter == DownloadsFilter.ACTIVE) {
                val canPause = items.any { it.status.canPause }
                val canResume = items.any { it.status.canResume }
                IconButton(onClick = listActions::onPauseAll, enabled = canPause) {
                    Icon(Icons.Outlined.PauseCircle, contentDescription = stringResource(R.string.downloads_pause_all))
                }
                IconButton(onClick = listActions::onResumeAll, enabled = canResume) {
                    Icon(Icons.Outlined.PlayCircle, contentDescription = stringResource(R.string.downloads_resume_all))
                }
            }
        },
        windowInsets = WindowInsets.statusBars,
        scrollBehavior = scrollBehavior,
    )
}

/** Reads the ticking aggregate in its own scope so a speed change never recomposes the bar or the list. */
@Composable
private fun AggregateLine(aggregate: State<Aggregate>) {
    val a = aggregate.value
    val scheme = MaterialTheme.colorScheme
    val sep = stringResource(R.string.downloads_separator)
    val style = MaterialTheme.typography.labelMedium.readout
    if (a.running == 0 && a.downBps == 0L && a.upBps == 0L) {
        Text(stringResource(R.string.downloads_idle), style = style, color = scheme.onSurfaceVariant, maxLines = 1)
        return
    }
    val down = stringResource(R.string.downloads_aggregate_down, Format.speed(a.downBps))
    val up = if (a.upBps > 0) stringResource(R.string.downloads_aggregate_up, Format.speed(a.upBps)) else null
    val running = if (a.running > 0) pluralStringResource(R.plurals.downloads_running_count, a.running, a.running) else null
    // One paragraph rather than a Row of Texts: at large font scales it ellipsizes as a whole instead of
    // word-wrapping its last fragment out of sight.
    val line = buildAnnotatedString {
        withStyle(SpanStyle(color = scheme.primary)) { append(down) }
        for (part in listOfNotNull(up, running)) {
            append(sep)
            append(part)
        }
    }
    Text(line, style = style, color = scheme.onSurfaceVariant, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun CompletedSummary(items: List<TaskItemUi>) {
    val total = remember(items) { items.sumOf { it.totalBytes.coerceAtLeast(it.downloadedBytes).coerceAtLeast(0) } }
    Text(
        pluralStringResource(R.plurals.downloads_completed_summary, items.size, items.size, Format.bytes(total)),
        style = MaterialTheme.typography.labelMedium.readout,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SelectionTopBar(items: List<TaskItemUi>, selection: Set<String>, listActions: ListActions) {
    val chosen = remember(items, selection) { items.filter { it.id in selection } }
    TopAppBar(
        navigationIcon = {
            IconButton(onClick = listActions::onClearSelection) {
                Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.downloads_clear_selection))
            }
        },
        title = {
            Text(
                pluralStringResource(R.plurals.downloads_selected_count, selection.size, selection.size),
                style = MaterialTheme.typography.titleLarge.readout,
                maxLines = 1,
            )
        },
        actions = {
            IconButton(onClick = listActions::onSelectAll) {
                Icon(Icons.Outlined.SelectAll, contentDescription = stringResource(R.string.downloads_select_all))
            }
            IconButton(onClick = listActions::onPauseSelected, enabled = chosen.any { it.status.canPause }) {
                Icon(Icons.Outlined.Pause, contentDescription = stringResource(R.string.downloads_pause))
            }
            IconButton(onClick = listActions::onResumeSelected, enabled = chosen.any { it.status.canResume }) {
                Icon(Icons.Outlined.PlayArrow, contentDescription = stringResource(R.string.downloads_resume))
            }
            IconButton(onClick = listActions::onRemoveSelected) {
                Icon(Icons.Outlined.DeleteOutline, contentDescription = stringResource(R.string.downloads_remove))
            }
        },
        windowInsets = WindowInsets.statusBars,
        colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
    )
}

@Composable
internal fun EmptyState(filter: DownloadsFilter, onAdd: () -> Unit, modifier: Modifier = Modifier) {
    val active = filter == DownloadsFilter.ACTIVE
    // Centered when it fits, scrollable when a large font scale makes it taller than the viewport.
    BoxWithConstraints(modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .heightIn(min = maxHeight)
                .padding(horizontal = 32.dp, vertical = 48.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            IdleInstrument(complete = !active, modifier = Modifier.size(width = 160.dp, height = 56.dp))
            Spacer(Modifier.height(28.dp))
            Text(
                stringResource(if (active) R.string.downloads_empty_active_title else R.string.downloads_empty_completed_title),
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 360.dp),
            )
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(if (active) R.string.downloads_empty_active_hint else R.string.downloads_empty_completed_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = 360.dp),
            )
            if (active) {
                Spacer(Modifier.height(24.dp))
                FilledTonalButton(onClick = onAdd) {
                    Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.size(8.dp))
                    Text(stringResource(R.string.downloads_new_download))
                }
            }
        }
    }
}

/** Empty-state glyph: a resting gauge — scale ticks over an idle (or, for Completed, filled) segment strip. */
@Composable
private fun IdleInstrument(complete: Boolean, modifier: Modifier = Modifier) {
    val scheme = MaterialTheme.colorScheme
    val tick = scheme.outlineVariant
    val accent = scheme.primary
    val track = scheme.outlineVariant.copy(alpha = 0.6f)
    val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
    Canvas(modifier) {
        scale(scaleX = if (rtl) -1f else 1f, scaleY = 1f) {
            val w = size.width
            val barH = 6.dp.toPx()
            val barY = size.height - barH
            val radius = CornerRadius(barH / 2, barH / 2)
            for (i in 0..20) {
                val x = w * i / 20f
                val major = i % 5 == 0
                val h = if (major) 14.dp.toPx() else 7.dp.toPx()
                drawLine(tick, Offset(x, barY - 10.dp.toPx() - h), Offset(x, barY - 10.dp.toPx()), strokeWidth = 1.5.dp.toPx())
            }
            if (complete) {
                drawRoundRect(accent, Offset(0f, barY), Size(w, barH), radius)
            } else {
                drawRoundRect(track, Offset(0f, barY), Size(w, barH), radius)
                drawLine(
                    accent.copy(alpha = 0.7f),
                    Offset(0f, barY + barH / 2),
                    Offset(w * 0.18f, barY + barH / 2),
                    strokeWidth = barH,
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(barH * 2, barH)),
                )
                drawCircle(accent, radius = barH, center = Offset(w * 0.18f + barH, barY + barH / 2))
            }
        }
    }
}

@Composable
internal fun DetailPlaceholder(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(32.dp)) {
            IdleInstrument(complete = false, modifier = Modifier.size(width = 120.dp, height = 44.dp))
            Spacer(Modifier.height(20.dp))
            Text(
                stringResource(R.string.downloads_detail_placeholder),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
