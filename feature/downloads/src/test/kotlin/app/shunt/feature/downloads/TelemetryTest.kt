package app.shunt.feature.downloads

import app.shunt.model.DownloadTask
import app.shunt.model.PieceMap
import app.shunt.model.RequestContext
import app.shunt.model.SegmentState
import app.shunt.model.TaskKind
import app.shunt.model.TaskStatus
import app.shunt.model.TransferSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

internal fun task(
    id: String,
    status: TaskStatus,
    kind: TaskKind = TaskKind.HTTP,
    total: Long = 1_000,
    downloaded: Long = 250,
    completedAt: Long? = null,
    name: String = "$id.bin",
) = DownloadTask(
    id = id,
    kind = kind,
    request = RequestContext("https://example.org/$id"),
    fileName = name,
    directory = "/sdcard/Download/Shunt",
    totalBytes = total,
    downloadedBytes = downloaded,
    status = status,
    createdAt = 1_000,
    completedAt = completedAt,
)

class TelemetryTest {

    @Test
    fun `filters split active from completed`() {
        assertTrue(DownloadsFilter.ACTIVE.matches(TaskStatus.SEEDING))
        assertTrue(DownloadsFilter.ACTIVE.matches(TaskStatus.FAILED))
        assertTrue(DownloadsFilter.ACTIVE.matches(TaskStatus.NEEDS_REFRESH))
        assertFalse(DownloadsFilter.ACTIVE.matches(TaskStatus.COMPLETED))
        assertTrue(DownloadsFilter.COMPLETED.matches(TaskStatus.COMPLETED))
        assertFalse(DownloadsFilter.COMPLETED.matches(TaskStatus.SEEDING))
    }

    @Test
    fun `task lists keep queue order for active and newest first for completed`() {
        val lists = TaskLists.of(
            listOf(
                task("a", TaskStatus.RUNNING),
                task("old", TaskStatus.COMPLETED, completedAt = 10),
                task("b", TaskStatus.SEEDING),
                task("new", TaskStatus.COMPLETED, completedAt = 20),
                task("c", TaskStatus.NEEDS_REFRESH),
            ),
        )
        assertEquals(listOf("a", "b", "c"), lists.active.map { it.id })
        assertEquals(listOf("new", "old"), lists.completed.map { it.id })
        assertEquals(5, lists.byId.size)
        assertEquals(lists.active, lists.of(DownloadsFilter.ACTIVE))
    }

    @Test
    fun `running http task draws its live segments`() {
        val item = TaskItemUi.of(task("h", TaskStatus.RUNNING, total = 1_000, downloaded = 100))
        val snapshot = TransferSnapshot(
            taskId = "h",
            downloadedBytes = 600,
            totalBytes = 1_000,
            speedBps = 5_000,
            etaSeconds = 12,
            connections = 2,
            segments = listOf(SegmentState(0, 499, 400, true), SegmentState(500, 999, 200, true)),
        )
        val t = telemetryOf(item, LiveUi.of(snapshot))
        assertEquals(600, t.downloaded)
        assertEquals(0.6f, t.fraction!!, 1e-6f)
        assertEquals(5_000, t.speedBps)
        assertEquals(2, t.connections)
        assertEquals(BarTone.ACTIVE, t.tone)
        val bar = t.bar as BarModel.Segments
        assertEquals(1_000, bar.total)
        assertEquals(listOf(0L, 500L), bar.segments.map { it.start })
    }

    @Test
    fun `paused task without telemetry falls back to persisted progress`() {
        val item = TaskItemUi.of(task("p", TaskStatus.PAUSED, total = 400, downloaded = 100))
        val t = telemetryOf(item, null)
        assertEquals(BarModel.Fraction(0.25f), t.bar)
        assertEquals(BarTone.PAUSED, t.tone)
        assertEquals(0, t.speedBps)
        assertEquals(-1, t.etaSeconds)
        assertFalse(t.live)
    }

    @Test
    fun `finished tasks render full`() {
        val done = telemetryOf(TaskItemUi.of(task("d", TaskStatus.COMPLETED, total = -1, downloaded = 77)), null)
        assertEquals(BarModel.Fraction(1f), done.bar)
        assertEquals(1f, done.fraction!!, 0f)
        assertEquals(BarTone.DONE, done.tone)
    }

    @Test
    fun `unknown size without pieces is indeterminate`() {
        val item = TaskItemUi.of(task("u", TaskStatus.RUNNING, kind = TaskKind.HLS, total = -1, downloaded = 0))
        val t = telemetryOf(item, LiveUi.of(TransferSnapshot("u", 5_000, -1, 900)))
        assertEquals(BarModel.Indeterminate, t.bar)
        assertNull(t.fraction)
        assertEquals(5_000, t.downloaded)
    }

    @Test
    fun `stream chunks give progress even without a byte total`() {
        val item = TaskItemUi.of(task("s", TaskStatus.RUNNING, kind = TaskKind.DASH, total = -1))
        val pieces = PieceMap(booleanArrayOf(true, true, true, false))
        val t = telemetryOf(item, LiveUi.of(TransferSnapshot("s", 5_000, -1, 900, pieces = pieces)))
        assertTrue(t.bar is BarModel.Pieces)
        assertEquals(0.75f, t.fraction!!, 0f)
    }

    @Test
    fun `an unchanged snapshot maps to an equal telemetry value so rows can skip`() {
        val item = TaskItemUi.of(task("t", TaskStatus.RUNNING, kind = TaskKind.TORRENT))
        fun snap() = TransferSnapshot("t", 10, 1_000, 5, pieces = PieceMap(booleanArrayOf(true, false, true)), peers = 3)
        assertEquals(telemetryOf(item, LiveUi.of(snap())), telemetryOf(item, LiveUi.of(snap())))
        assertEquals(TaskItemUi.of(task("t", TaskStatus.RUNNING)), TaskItemUi.of(task("t", TaskStatus.RUNNING)))
    }

    @Test
    fun `only web and magnet links are copyable`() {
        val web = TaskItemUi.of(task("w", TaskStatus.RUNNING))
        assertTrue(web.canCopyLink)
        val local = TaskItemUi.of(task("l", TaskStatus.RUNNING).copy(request = RequestContext("/sdcard/a.torrent")))
        assertFalse(local.canCopyLink)
        val magnet = TaskItemUi.of(task("m", TaskStatus.RUNNING).copy(request = RequestContext("magnet:?xt=urn:btih:abc")))
        assertTrue(magnet.canCopyLink)
    }

    @Test
    fun `file types come from the name and kind`() {
        assertEquals(FileType.VIDEO, fileTypeOf(TaskKind.HTTP, "movie.MKV"))
        assertEquals(FileType.STREAM, fileTypeOf(TaskKind.HLS, "movie.mp4"))
        assertEquals(FileType.TORRENT, fileTypeOf(TaskKind.TORRENT, "Some.Release.Folder"))
        assertEquals(FileType.VIDEO, fileTypeOf(TaskKind.TORRENT, "single-file.mp4"))
        assertEquals(FileType.APP, fileTypeOf(TaskKind.HTTP, "app.apk"))
        assertEquals(FileType.OTHER, fileTypeOf(TaskKind.HTTP, "blob"))
    }

    @Test
    fun `progress shares the unit when both sides agree`() {
        assertEquals("3.49" to "5.56 GB", compactProgress(3_747_000_000L, 5_970_000_000L))
        assertEquals("612 MB" to "1.28 GB", compactProgress(612L * 1024 * 1024, 1_310L * 1024 * 1024))
        assertEquals("0 B" to "412 MB", compactProgress(0, 412L * 1024 * 1024))
    }

    @Test
    fun `durations roll over to days`() {
        assertEquals("2m 21s", formatDuration(141))
        assertEquals("1d 1h", formatDuration(90_000))
        assertEquals("365d 0h", formatDuration(365L * 86_400))
    }
}
