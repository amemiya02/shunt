package app.shunt.feature.intake

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.unit.dp
import app.shunt.model.ErrorCode
import app.shunt.model.IntakeRequest
import app.shunt.model.Links
import app.shunt.model.ProbeResult
import app.shunt.model.RequestContext
import app.shunt.model.ShuntSettings
import app.shunt.model.StreamVariant
import app.shunt.model.TaskKind
import app.shunt.model.TorrentFileEntry
import app.shunt.ui.ShuntTheme

private val previewDefaults = ShuntSettings(dynamicColor = false)

private fun previewSession(vararg items: ProbeItem) = ProbeSession(
    controller = null,
    defaults = previewDefaults,
    directoryResolver = { name -> "/storage/emulated/0/Download/Shunt/" + Links.categoryOf(name) },
    clock = { 0L },
).apply { items.forEach(::addForPreview) }

private fun item(key: Long, url: String, result: ProbeResult? = null, phase: ProbePhase? = null) =
    ProbeItem(key, IntakeRequest(RequestContext(url)), previewDefaults).apply {
        if (result != null) applyResult(result)
        if (phase != null) this.phase = phase
    }

private val httpResult = ProbeResult(
    kind = TaskKind.HTTP,
    request = RequestContext("https://cdn.example.com/films/big-buck-bunny-1080p.mkv"),
    fileName = "big-buck-bunny-1080p.mkv",
    totalBytes = 1_523_000_000,
    resumable = true,
    mimeType = "video/x-matroska",
)

private val singleStreamResult = ProbeResult(
    kind = TaskKind.HTTP,
    request = RequestContext("https://downloads.example.org/tools/setup-2.4.1.exe"),
    fileName = "setup-2.4.1.exe",
    totalBytes = 84_213_000,
    resumable = false,
)

private val hlsResult = ProbeResult(
    kind = TaskKind.HLS,
    request = RequestContext("https://stream.example.com/keynote/master.m3u8"),
    fileName = "Keynote 2026.mp4",
    totalBytes = -1,
    resumable = true,
    variants = listOf(
        StreamVariant("v1080", "1080p · 5.2 Mbps", 5_200_000, 1920, 1080),
        StreamVariant("v720", "720p · 2.8 Mbps", 2_800_000, 1280, 720),
        StreamVariant("v480", "480p · 1.2 Mbps", 1_200_000, 854, 480),
        StreamVariant("v360", "360p · 700 kbps", 700_000, 640, 360),
    ),
)

private val torrentResult = ProbeResult(
    kind = TaskKind.TORRENT,
    request = RequestContext("magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Open+Movies"),
    fileName = "Open Movies Collection",
    totalBytes = 3_960_000_000,
    resumable = true,
    torrentFiles = listOf(
        TorrentFileEntry(0, "Open Movies Collection/Sintel (2010)/sintel-1080p.mkv", 1_250_000_000),
        TorrentFileEntry(1, "Open Movies Collection/Sintel (2010)/subtitles/en.srt", 48_000),
        TorrentFileEntry(2, "Open Movies Collection/Tears of Steel (2012)/tears-of-steel-1080p.mkv", 1_610_000_000),
        TorrentFileEntry(3, "Open Movies Collection/Episodes/Ep 2.mp4", 520_000_000),
        TorrentFileEntry(4, "Open Movies Collection/Episodes/Ep 10.mp4", 579_000_000),
        TorrentFileEntry(5, "Open Movies Collection/README.txt", 2_400),
    ),
)

@Composable
private fun SheetFrame(content: @Composable ColumnScope.() -> Unit) {
    ShuntTheme(previewDefaults) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        ) {
            Column(Modifier.padding(top = 24.dp).heightIn(max = 900.dp), content = content)
        }
    }
}

@Composable
private fun SessionPreview(session: ProbeSession) = SheetFrame {
    ProbeSheetContent(
        session = session,
        entryText = "",
        onEntryTextChange = {},
        onSubmitLinks = {},
        onPickTorrent = {},
        onRemove = {},
        onChangeDirectory = {},
    )
}

@PreviewLightDark
@Composable
private fun EntryPreview() = SheetFrame {
    EntryView(
        text = "https://cdn.example.com/a.zip\nmagnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567",
        onTextChange = {},
        onSubmit = {},
        onPickTorrent = {},
    )
}

@PreviewLightDark
@Composable
private fun ProbingPreview() = SessionPreview(
    previewSession(item(1, "https://cdn.example.com/films/big-buck-bunny-1080p.mkv")),
)

@PreviewLightDark
@Composable
private fun MagnetProbingPreview() = SessionPreview(
    previewSession(
        item(1, "magnet:?xt=urn:btih:0123456789abcdef0123456789abcdef01234567&dn=Open+Movies", phase = ProbePhase.Probing(-23_000)),
    ),
)

@PreviewLightDark
@Composable
private fun FilePreview() = SessionPreview(
    previewSession(item(1, httpResult.request.url, httpResult).apply { checksumText = "sha256:" + "ab".repeat(32) }),
)

@PreviewLightDark
@Composable
private fun SingleStreamPreview() = SessionPreview(previewSession(item(1, singleStreamResult.request.url, singleStreamResult)))

@PreviewLightDark
@Composable
private fun HlsPreview() = SessionPreview(previewSession(item(1, hlsResult.request.url, hlsResult)))

@PreviewLightDark
@Composable
private fun TorrentPreview() = SessionPreview(
    previewSession(item(1, torrentResult.request.url, torrentResult).apply { selectedFiles = selectedFiles - 3 }),
)

@PreviewLightDark
@Composable
private fun BatchPreview() = SessionPreview(
    previewSession(
        item(1, httpResult.request.url, httpResult),
        item(2, "https://mirror.example.net/iso/distro-26.04-amd64.iso"),
        item(3, singleStreamResult.request.url, singleStreamResult),
        item(4, "https://files.example.com/expired/report.pdf", phase = ProbePhase.Failed(ErrorCode.LINK_EXPIRED, "HTTP 403")),
    ),
)

@PreviewLightDark
@Composable
private fun ErrorPreview() = SessionPreview(
    previewSession(
        item(1, "https://files.example.com/expired/report.pdf", phase = ProbePhase.Failed(ErrorCode.LINK_EXPIRED, "HTTP 403 Forbidden")),
    ),
)
