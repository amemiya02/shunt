package app.shunt.feature.downloads

import android.content.res.Configuration
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import app.shunt.model.ShuntSettings
import app.shunt.model.TaskStatus
import app.shunt.model.ThemeMode
import app.shunt.ui.ShuntTheme

@Preview(name = "Light", showBackground = true)
@Preview(name = "Dark", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_NORMAL)
private annotation class ThemePreviews

@Composable
private fun PreviewTheme(amoled: Boolean = false, content: @Composable () -> Unit) {
    val settings = ShuntSettings(
        themeMode = if (amoled) ThemeMode.DARK else ThemeMode.SYSTEM,
        dynamicColor = false,
        amoledBlack = amoled,
    )
    ShuntTheme(settings) {
        Surface(color = MaterialTheme.colorScheme.background, content = content)
    }
}

@Composable
private fun previewLive(): State<Map<String, LiveUi>> = remember { mutableStateOf(PreviewData.live) }

@Composable
private fun previewAggregate(): State<Aggregate> = remember { mutableStateOf(Aggregate(33_550_000, 2_310_000, 4)) }

@ThemePreviews
@Composable
private fun ActiveListPreview() = PreviewTheme {
    DownloadsListScreen(
        filter = DownloadsFilter.ACTIVE,
        items = PreviewData.active,
        live = previewLive(),
        aggregate = previewAggregate(),
        selection = emptySet(),
        highlightedId = null,
        listState = remember { LazyListState() },
        actions = TaskActions.None,
        listActions = ListActions.None,
    )
}

@Preview(name = "AMOLED · selection", showBackground = true)
@Composable
private fun SelectionListPreview() = PreviewTheme(amoled = true) {
    DownloadsListScreen(
        filter = DownloadsFilter.ACTIVE,
        items = PreviewData.active,
        live = previewLive(),
        aggregate = previewAggregate(),
        selection = setOf(PreviewData.paused.id, PreviewData.failed.id),
        highlightedId = null,
        listState = remember { LazyListState() },
        actions = TaskActions.None,
        listActions = ListActions.None,
    )
}

@ThemePreviews
@Composable
private fun CompletedListPreview() = PreviewTheme {
    DownloadsListScreen(
        filter = DownloadsFilter.COMPLETED,
        items = PreviewData.completed,
        live = previewLive(),
        aggregate = previewAggregate(),
        selection = emptySet(),
        highlightedId = null,
        listState = remember { LazyListState() },
        actions = TaskActions.None,
        listActions = ListActions.None,
    )
}

@ThemePreviews
@Composable
private fun EmptyActivePreview() = PreviewTheme {
    DownloadsListScreen(
        filter = DownloadsFilter.ACTIVE,
        items = emptyList(),
        live = previewLive(),
        aggregate = remember { mutableStateOf(Aggregate.Idle) },
        selection = emptySet(),
        highlightedId = null,
        listState = remember { LazyListState() },
        actions = TaskActions.None,
        listActions = ListActions.None,
    )
}

@Preview(name = "Empty · completed", showBackground = true)
@Composable
private fun EmptyCompletedPreview() = PreviewTheme { EmptyState(DownloadsFilter.COMPLETED, onAdd = {}) }

@ThemePreviews
@Composable
private fun RowVariantsPreview() = PreviewTheme {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val live = PreviewData.live
        (PreviewData.active + PreviewData.completed.first()).forEach { item ->
            TaskRow(
                item = item,
                telemetry = telemetryOf(item, live[item.id]),
                selected = false,
                selectionMode = false,
                highlighted = item.id == PreviewData.httpRunning.id,
                actions = TaskActions.None,
            )
        }
    }
}

@Preview(name = "RTL · font 1.3×", showBackground = true, locale = "ar", fontScale = 1.3f, widthDp = 360)
@Composable
private fun RowRtlLargeFontPreview() = PreviewTheme {
    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf(PreviewData.httpRunning, PreviewData.torrentRunning, PreviewData.needsRefresh).forEach { item ->
            TaskRow(
                item = item,
                telemetry = telemetryOf(item, PreviewData.live[item.id]),
                selected = false,
                selectionMode = false,
                highlighted = false,
                actions = TaskActions.None,
            )
        }
    }
}

@ThemePreviews
@Composable
private fun SegmentBarPreview() = PreviewTheme {
    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        val total = PreviewData.httpRunning.totalBytes
        BarSample("HTTP · mid work-steal") { LiveSegmentBar(BarModel.Segments(total, PreviewData.stealSegments), BarTone.ACTIVE, height = 10.dp) }
        BarSample("Torrent · heat strip") { LiveSegmentBar(BarModel.Pieces(PreviewData.pieces), BarTone.ACTIVE, height = 10.dp) }
        BarSample("HLS chunks") { LiveSegmentBar(BarModel.Pieces(PreviewData.hlsChunks), BarTone.ACTIVE, height = 10.dp) }
        BarSample("Indeterminate") { LiveSegmentBar(BarModel.Indeterminate, BarTone.ACTIVE, height = 10.dp) }
        BarSample("Paused") { LiveSegmentBar(BarModel.Fraction(0.47f), BarTone.PAUSED, height = 10.dp) }
        BarSample("Failed") { LiveSegmentBar(BarModel.Fraction(0.65f), BarTone.FAILED, height = 10.dp) }
        BarSample("Needs refresh") { LiveSegmentBar(BarModel.Fraction(0.42f), BarTone.NEEDS_REFRESH, height = 10.dp) }
        BarSample("Queued") { LiveSegmentBar(BarModel.Fraction(0.2f), BarTone.QUEUED, height = 10.dp) }
        BarSample("Paused torrent") { LiveSegmentBar(BarModel.Pieces(PreviewData.pieces), BarTone.PAUSED, height = 10.dp) }
        BarSample("Done") { LiveSegmentBar(BarModel.Fraction(1f), BarTone.DONE, height = 10.dp) }
    }
}

@Composable
private fun BarSample(label: String, bar: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        bar()
    }
}

@ThemePreviews
@Composable
private fun HttpDetailPreview() = PreviewTheme {
    TaskDetailScreen(
        item = PreviewData.httpRunning,
        live = previewLive(),
        speed = PreviewData.speed,
        peers = null,
        canPlay = false,
        showBack = true,
        onClose = {},
        actions = TaskActions.None,
    )
}

@Preview(name = "Torrent detail · AMOLED", showBackground = true, heightDp = 1400)
@Composable
private fun TorrentDetailPreview() = PreviewTheme(amoled = true) {
    TaskDetailScreen(
        item = PreviewData.torrentRunning,
        live = previewLive(),
        speed = PreviewData.speed,
        peers = PeersState.Loaded(PreviewData.peerList),
        canPlay = true,
        showBack = true,
        onClose = {},
        actions = TaskActions.None,
    )
}

@ThemePreviews
@Composable
private fun NeedsRefreshDetailPreview() = PreviewTheme {
    TaskDetailScreen(
        item = PreviewData.needsRefresh,
        live = previewLive(),
        speed = SpeedSeries.Empty,
        peers = null,
        canPlay = false,
        showBack = true,
        onClose = {},
        actions = TaskActions.None,
    )
}

@Preview(name = "Completed detail", showBackground = true)
@Composable
private fun CompletedDetailPreview() = PreviewTheme {
    TaskDetailScreen(
        item = PreviewData.completed.first(),
        live = previewLive(),
        speed = SpeedSeries.Empty,
        peers = null,
        canPlay = false,
        showBack = true,
        onClose = {},
        actions = TaskActions.None,
    )
}

@Preview(name = "Wide · list + detail", showBackground = true, widthDp = 1100, heightDp = 800)
@Composable
private fun WidePreview() = PreviewTheme {
    ListDetailRow(
        list = { paneModifier ->
            DownloadsListScreen(
                filter = DownloadsFilter.ACTIVE,
                items = PreviewData.active,
                live = previewLive(),
                aggregate = previewAggregate(),
                selection = emptySet(),
                highlightedId = PreviewData.httpRunning.id,
                listState = remember { LazyListState() },
                actions = TaskActions.None,
                listActions = ListActions.None,
                modifier = paneModifier,
            )
        },
        detail = { paneModifier ->
            TaskDetailScreen(
                item = PreviewData.httpRunning,
                live = previewLive(),
                speed = PreviewData.speed,
                peers = null,
                canPlay = false,
                showBack = false,
                onClose = {},
                actions = TaskActions.None,
                modifier = paneModifier,
            )
        },
    )
}

@Preview(name = "Status chips", showBackground = true)
@Composable
private fun StatusChipsPreview() = PreviewTheme {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        TaskStatus.entries.filter { it != TaskStatus.RUNNING }.forEach { StatusChip(it) }
    }
}
