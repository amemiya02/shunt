package app.shunt.feature.downloads

import android.content.ClipData
import android.content.res.Resources
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.EnterExitState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.shunt.model.Shunt
import app.shunt.model.TaskKind
import app.shunt.model.TaskStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The transfer list and task detail. On [wide] (expanded width) the detail sits beside the list; otherwise it
 * replaces the list and Back returns to it. The shell owns the navigation bar/rail; this pane handles the status
 * bar and IME insets of its own content.
 *
 * @param onAdd opens the Smart Probe sheet.
 * @param onRefreshLink opens the link-refresh flow for a task in [TaskStatus.NEEDS_REFRESH].
 */
@Composable
fun DownloadsPane(
    filter: DownloadsFilter,
    wide: Boolean,
    onAdd: () -> Unit,
    onRefreshLink: (taskId: String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val vm: DownloadsViewModel = viewModel { DownloadsViewModel(Shunt.controller) }
    val lists by vm.lists.collectAsStateWithLifecycle()
    // Kept as State objects and read only by the rows/labels that need them, so ticks never recompose the pane.
    val live = vm.live.collectAsStateWithLifecycle()
    val aggregate = vm.aggregate.collectAsStateWithLifecycle()
    val items = lists.of(filter)

    val ui = rememberSaveable(filter, saver = PaneUiState.Saver) { PaneUiState() }
    val listState = rememberSaveable(filter, saver = LazyListState.Saver) { LazyListState() }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val resources = LocalResources.current
    val clipboard = LocalClipboard.current
    val launcher = remember(context) { FileLauncher(context) }

    val visibleIds = remember(items) { items.mapTo(HashSet(items.size * 2)) { it.id } }
    val selection = remember(ui.selection, visibleIds) { ui.selection.filterTo(LinkedHashSet()) { it in visibleIds } }
    val detailItem = ui.detailId?.let { lists.byId[it] }

    val itemsState = rememberUpdatedState(items)
    val selectionState = rememberUpdatedState(selection)
    val onAddState = rememberUpdatedState(onAdd)
    val onRefreshState = rememberUpdatedState(onRefreshLink)
    val actions = remember(ui, vm, launcher, snackbar, scope, resources, clipboard) {
        PaneActions(ui, vm, launcher, snackbar, scope, resources, clipboard, itemsState, selectionState, onAddState, onRefreshState)
    }

    LaunchedEffect(visibleIds) {
        if (visibleIds.isNotEmpty() && !visibleIds.containsAll(ui.selection)) ui.selection = ui.selection.intersect(visibleIds)
    }

    BackHandler(enabled = selection.isNotEmpty() || detailItem != null) {
        if (selection.isNotEmpty()) ui.selection = emptySet() else ui.detailId = null
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        // The shell's size class says "wide", but a rail or a split-screen can still leave too little room for two
        // readable panes; below the threshold the single-pane flow is the better layout.
        // Large text needs proportionally more room before two panes stop crushing the rows.
        val textScale = LocalDensity.current.fontScale.coerceIn(1f, 1.6f)
        if (wide && maxWidth >= TwoPaneMinWidth * textScale) {
            ListDetailRow(
                list = { paneModifier ->
                    DownloadsListScreen(
                        filter = filter,
                        items = items,
                        live = live,
                        aggregate = aggregate,
                        selection = selection,
                        highlightedId = detailItem?.id,
                        listState = listState,
                        actions = actions,
                        listActions = actions,
                        modifier = paneModifier,
                    )
                },
                detail = { paneModifier ->
                    Box(paneModifier) {
                        if (detailItem != null) {
                            DetailRoute(
                                vm = vm,
                                item = detailItem,
                                live = live,
                                showBack = false,
                                onClose = { ui.detailId = null },
                                actions = actions,
                                snackbarHost = { SnackbarHost(snackbar) },
                            )
                        } else {
                            DetailPlaceholder()
                            SnackbarHost(
                                snackbar,
                                Modifier
                                    .align(Alignment.BottomCenter)
                                    .windowInsetsPadding(WindowInsets.ime),
                            )
                        }
                    }
                },
            )
        } else {
            val rtl = LocalLayoutDirection.current == LayoutDirection.Rtl
            AnimatedContent(
                targetState = detailItem?.id,
                transitionSpec = {
                    val forward = targetState != null
                    val sign = (if (forward) 1 else -1) * (if (rtl) -1 else 1)
                    (slideInHorizontally(tween(300)) { sign * it / 8 } + fadeIn(tween(220, delayMillis = 60)))
                        .togetherWith(slideOutHorizontally(tween(300)) { -sign * it / 8 } + fadeOut(tween(120)))
                },
                modifier = Modifier.fillMaxSize(),
                label = "listDetail",
            ) { id ->
                // Only the entering screen hosts the snackbar, so a message is never shown twice mid-transition.
                val host: @Composable () -> Unit = if (transition.targetState == EnterExitState.Visible) {
                    { SnackbarHost(snackbar) }
                } else {
                    {}
                }
                val item = id?.let { lists.byId[it] }
                if (item == null) {
                    DownloadsListScreen(
                        filter = filter,
                        items = items,
                        live = live,
                        aggregate = aggregate,
                        selection = selection,
                        highlightedId = null,
                        listState = listState,
                        actions = actions,
                        listActions = actions,
                        snackbarHost = host,
                    )
                } else {
                    DetailRoute(
                        vm = vm,
                        item = item,
                        live = live,
                        showBack = true,
                        onClose = { ui.detailId = null },
                        actions = actions,
                        snackbarHost = host,
                    )
                }
            }
        }
    }

    if (ui.pendingRemoval.isNotEmpty()) {
        RemoveDialog(
            count = ui.pendingRemoval.size,
            onConfirm = actions::confirmRemoval,
            onDismiss = { ui.pendingRemoval = emptyList() },
        )
    }
}

/** Narrowest pane that still fits a usable list beside a usable detail. */
internal val TwoPaneMinWidth = 640.dp

/** List at a bounded width beside the detail, which takes the rest. */
@Composable
internal fun ListDetailRow(
    list: @Composable (Modifier) -> Unit,
    detail: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
) {
    BoxWithConstraints(modifier.fillMaxSize()) {
        val textScale = LocalDensity.current.fontScale.coerceIn(1f, 1.6f)
        val listWidth = (maxWidth * 0.42f).coerceIn(320.dp * textScale, 480.dp * textScale).coerceAtMost(maxWidth * 0.6f)
        Row(Modifier.fillMaxSize()) {
            list(Modifier.width(listWidth).fillMaxHeight())
            VerticalDivider()
            detail(Modifier.weight(1f).fillMaxHeight())
        }
    }
}

/** Collects the detail-only streams; they stop (peer polling included) as soon as the detail leaves composition. */
@Composable
private fun DetailRoute(
    vm: DownloadsViewModel,
    item: TaskItemUi,
    live: State<Map<String, LiveUi>>,
    showBack: Boolean,
    onClose: () -> Unit,
    actions: TaskActions,
    snackbarHost: @Composable () -> Unit,
) {
    val speed by remember(vm, item.id) { vm.speedSeries(item.id) }.collectAsStateWithLifecycle(SpeedSeries.Empty)
    val swarmActive = item.kind == TaskKind.TORRENT && (item.status == TaskStatus.RUNNING || item.status == TaskStatus.SEEDING)
    val peers = if (swarmActive) {
        remember(vm, item.id) { vm.peers(item.id) }.collectAsStateWithLifecycle(PeersState.Loading).value
    } else {
        null
    }
    val streamUrl = if (item.kind == TaskKind.TORRENT && item.sequential && item.status != TaskStatus.FAILED) {
        remember(vm, item.id, item.status) { vm.streamUrl(item.id, item.streamFileIndex) }
    } else {
        null
    }
    TaskDetailScreen(
        item = item,
        live = live,
        speed = speed,
        peers = peers,
        canPlay = streamUrl != null,
        showBack = showBack,
        onClose = onClose,
        actions = actions,
        snackbarHost = snackbarHost,
    )
}

@Stable
internal class PaneUiState(detailId: String? = null, selection: Set<String> = emptySet(), pendingRemoval: List<String> = emptyList()) {
    var detailId by mutableStateOf(detailId)
    var selection by mutableStateOf(selection)
    var pendingRemoval by mutableStateOf(pendingRemoval)

    companion object {
        val Saver = listSaver<PaneUiState, Any?>(
            save = { listOf(it.detailId, ArrayList(it.selection), ArrayList(it.pendingRemoval)) },
            restore = {
                @Suppress("UNCHECKED_CAST")
                PaneUiState(it[0] as String?, (it[1] as List<String>).toSet(), it[2] as List<String>)
            },
        )
    }
}

private class PaneActions(
    private val ui: PaneUiState,
    private val vm: DownloadsViewModel,
    private val launcher: FileLauncher,
    private val snackbar: SnackbarHostState,
    private val scope: CoroutineScope,
    private val resources: Resources,
    private val clipboard: Clipboard,
    private val items: State<List<TaskItemUi>>,
    private val selection: State<Set<String>>,
    private val onAdd: State<() -> Unit>,
    private val onRefresh: State<(String) -> Unit>,
) : TaskActions, ListActions {

    override fun onOpenDetail(item: TaskItemUi) {
        ui.detailId = item.id
    }

    override fun onToggleSelect(item: TaskItemUi) {
        val current = selection.value
        ui.selection = if (item.id in current) current - item.id else current + item.id
    }

    override fun onPrimary(item: TaskItemUi) {
        when (primaryActionOf(item.status, item.errorCode)) {
            PrimaryAction.PAUSE -> vm.pause(item.id)
            PrimaryAction.RESUME, PrimaryAction.RETRY -> vm.resume(item.id)
            PrimaryAction.REFRESH_LINK -> onRefresh.value(item.id)
            PrimaryAction.OPEN -> onOpenFile(item)
            PrimaryAction.NONE -> Unit
        }
    }

    override fun onResume(item: TaskItemUi) = vm.resume(item.id)

    override fun onRefreshLink(item: TaskItemUi) = onRefresh.value(item.id)

    override fun onOpenFile(item: TaskItemUi) {
        scope.launch { report(launcher.open(item.finalPath, item.mimeType), item, R.string.downloads_msg_no_app) }
    }

    override fun onShare(item: TaskItemUi) {
        scope.launch {
            val result = launcher.share(item.finalPath, item.mimeType, resources.getString(R.string.downloads_share_title))
            report(result, item, R.string.downloads_msg_no_app)
        }
    }

    override fun onCopy(text: String, label: String) {
        scope.launch {
            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText(label, text)))
            // Android 13+ shows its own clipboard confirmation.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                snackbar.showSnackbar(resources.getString(R.string.downloads_msg_copied))
            }
        }
    }

    override fun onRemove(ids: List<String>) {
        ui.pendingRemoval = ids
    }

    override fun onPlay(item: TaskItemUi) {
        val url = vm.streamUrl(item.id, item.streamFileIndex)
        if (url == null) {
            show(resources.getString(R.string.downloads_msg_no_stream))
            return
        }
        if (launcher.play(url, item.fileName, item.mimeType) == LaunchResult.NO_APP) {
            show(resources.getString(R.string.downloads_msg_no_player))
        }
    }

    override fun onAdd() = onAdd.value()
    override fun onPauseAll() = vm.pauseAll()
    override fun onResumeAll() = vm.resumeAll()

    override fun onClearSelection() {
        ui.selection = emptySet()
    }

    override fun onSelectAll() {
        ui.selection = items.value.mapTo(LinkedHashSet()) { it.id }
    }

    override fun onPauseSelected() {
        vm.pause(selection.value)
        ui.selection = emptySet()
    }

    override fun onResumeSelected() {
        vm.resume(selection.value)
        ui.selection = emptySet()
    }

    override fun onRemoveSelected() {
        ui.pendingRemoval = selection.value.toList()
    }

    fun confirmRemoval(deleteFiles: Boolean) {
        val ids = ui.pendingRemoval
        vm.remove(ids, deleteFiles)
        ui.selection = ui.selection - ids.toSet()
        if (ui.detailId in ids) ui.detailId = null
        ui.pendingRemoval = emptyList()
    }

    private fun report(result: LaunchResult, item: TaskItemUi, noAppMessage: Int) {
        when (result) {
            LaunchResult.OK -> Unit
            LaunchResult.NO_APP -> show(resources.getString(noAppMessage))
            LaunchResult.MISSING -> show(resources.getString(R.string.downloads_msg_missing))
            LaunchResult.FOLDER -> show(resources.getString(R.string.downloads_msg_folder, item.finalPath))
        }
    }

    private fun show(message: String) {
        scope.launch { snackbar.showSnackbar(message) }
    }
}
