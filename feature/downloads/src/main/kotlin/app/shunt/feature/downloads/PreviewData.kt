package app.shunt.feature.downloads

import app.shunt.model.ErrorCode
import app.shunt.model.Links
import app.shunt.model.TaskKind
import app.shunt.model.TaskStatus
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/** Realistic fake telemetry for @Preview only. */
internal object PreviewData {
    private const val MB = 1024L * 1024
    private const val GB = 1024L * MB
    private val NOW = System.currentTimeMillis()

    private fun item(
        id: String,
        name: String,
        kind: TaskKind,
        status: TaskStatus,
        total: Long,
        downloaded: Long,
        errorCode: ErrorCode? = null,
        errorMessage: String? = null,
        url: String = "https://releases.example.org/files/$name",
        sequential: Boolean = false,
        actualChecksum: String? = null,
        expectedChecksum: String? = null,
        completedAt: Long? = null,
        connections: Int = 8,
        resumable: Boolean = true,
    ) = TaskItemUi(
        id = id,
        kind = kind,
        fileName = name,
        fileType = fileTypeOf(kind, name),
        status = status,
        totalBytes = total,
        downloadedBytes = downloaded,
        errorCode = errorCode,
        errorMessage = errorMessage,
        sourceUrl = url,
        pageUrl = null,
        finalPath = "/storage/emulated/0/Download/Shunt/${Links.categoryOf(name)}/$name",
        mimeType = null,
        resumable = resumable,
        connections = connections,
        sequential = sequential,
        streamFileIndex = 0,
        expectedChecksum = expectedChecksum,
        actualChecksum = actualChecksum,
        createdAt = NOW - 25 * 60_000,
        completedAt = completedAt,
    )

    val httpRunning = item("http", "ubuntu-24.04.1-desktop-amd64.iso", TaskKind.HTTP, TaskStatus.RUNNING, 5_970_000_000L, 2_400_000_000L,
        expectedChecksum = "sha256:c2e6f4dc37ac944e2ed507f87c6188dd4d3179bf4a3f9e110d3c88d1f3c0f6d1")
    val torrentRunning = item("torrent", "Big.Buck.Bunny.2008.2160p.HDR.mkv", TaskKind.TORRENT, TaskStatus.RUNNING, 3_280_000_000L, 1_310_000_000L,
        url = "magnet:?xt=urn:btih:dd8255ecdc7ca55fb0bbf81323d87062db1f6d1c&dn=Big+Buck+Bunny", sequential = true)
    val hlsUnknown = item("hls", "Live concert — encore set (1080p).mp4", TaskKind.HLS, TaskStatus.RUNNING, -1, 342 * MB,
        url = "https://cdn.example.net/live/encore/master.m3u8")
    val paused = item("paused", "Android-Studio-2026.2.1-mac_arm.dmg", TaskKind.HTTP, TaskStatus.PAUSED, 1_310 * MB, 612 * MB)
    val needsRefresh = item("refresh", "lecture-07-distributed-systems.mp4", TaskKind.HTTP, TaskStatus.NEEDS_REFRESH, 2 * GB, 870 * MB,
        errorCode = ErrorCode.LINK_EXPIRED, errorMessage = "HTTP 403 Forbidden (signature expired)")
    val failed = item("failed", "dataset-2026-q3-telemetry.tar.zst", TaskKind.HTTP, TaskStatus.FAILED, 48 * GB, 31 * GB,
        errorCode = ErrorCode.DISK_FULL, errorMessage = "ENOSPC: no space left on device (write 4194304 bytes)")
    val queued = item("queued", "noto-fonts-cjk-2.004.zip", TaskKind.HTTP, TaskStatus.QUEUED, 412 * MB, 0)
    val waiting = item("waiting", "pixel-10-factory-image.zip", TaskKind.HTTP, TaskStatus.WAITING_NETWORK, 3 * GB, 1_420 * MB)
    val seeding = item("seeding", "debian-13.2.0-amd64-netinst.iso", TaskKind.TORRENT, TaskStatus.SEEDING, 784 * MB, 784 * MB,
        url = "magnet:?xt=urn:btih:6a9759bffd5c0af65319979fb7832189f4f3c35d", completedAt = NOW - 3_600_000)
    val singleStream = item("single", "podcast-episode-212.mp3", TaskKind.HTTP, TaskStatus.RUNNING, 96 * MB, 41 * MB,
        connections = 1, resumable = false)
    val completed = listOf(
        item("done1", "Shunt-0.9.0-arm64-v8a.apk", TaskKind.HTTP, TaskStatus.COMPLETED, 38 * MB, 38 * MB,
            actualChecksum = "sha256:9f1c0d8e7b6a5f4e3d2c1b0a99887766554433221100ffeeddccbbaa99887766",
            expectedChecksum = "sha256:9f1c0d8e7b6a5f4e3d2c1b0a99887766554433221100ffeeddccbbaa99887766",
            completedAt = NOW - 5 * 60_000),
        item("done2", "IMG_20261218_181455_HDR.jpg", TaskKind.HTTP, TaskStatus.COMPLETED, 6 * MB, 6 * MB, completedAt = NOW - 2 * 3_600_000),
        item("done3", "The Pragmatic Programmer (20th Anniversary).epub", TaskKind.HTTP, TaskStatus.COMPLETED, 14 * MB, 14 * MB,
            completedAt = NOW - 26 * 3_600_000),
    )

    val active = listOf(httpRunning, torrentRunning, hlsUnknown, singleStream, paused, needsRefresh, failed, waiting, queued, seeding)

    /** Eight HTTP segments; the last one was just split by a work-steal (boundary at 15/16). */
    val stealSegments: List<SegmentUi> = run {
        val total = httpRunning.totalBytes
        val bounds = doubleArrayOf(0.0, 0.125, 0.25, 0.375, 0.5, 0.625, 0.75, 0.875, 0.9375, 1.0)
        val done = doubleArrayOf(1.0, 0.94, 0.61, 0.73, 0.52, 0.38, 0.47, 0.71, 0.02)
        (0 until bounds.size - 1).map { i ->
            val start = (bounds[i] * total).toLong()
            val end = (bounds[i + 1] * total).toLong() - 1
            val len = end - start + 1
            SegmentUi(start, end, (done[i] * len).toLong(), active = done[i] < 1.0)
        }
    }

    val pieces: PieceBits = run {
        val rnd = Random(7)
        val n = 1_564
        // Sequential download: the head is dense, the tail sparse, with the last piece fetched early.
        PieceBits.of(BooleanArray(n) { i -> i == n - 1 || rnd.nextFloat() < (1.15f - i.toFloat() / n).coerceIn(0.05f, 1f) * if (i < n * 0.3f) 1f else 0.55f })
    }

    val hlsChunks: PieceBits = PieceBits.of(BooleanArray(480) { it < 142 || it == 150 })

    val live: Map<String, LiveUi> = mapOf(
        httpRunning.id to LiveUi(
            downloaded = stealSegments.sumOf { it.downloaded }, total = httpRunning.totalBytes, speedBps = 23_400_000,
            uploadBps = 0, etaSeconds = 141, connections = 8, segments = stealSegments, pieces = null, peers = 0, seeds = 0, uploaded = 0,
        ),
        torrentRunning.id to LiveUi(
            downloaded = 1_310_000_000L, total = torrentRunning.totalBytes, speedBps = 6_800_000, uploadBps = 410_000, etaSeconds = 290,
            connections = 0, segments = emptyList(), pieces = pieces, peers = 37, seeds = 12, uploaded = 220 * MB,
        ),
        hlsUnknown.id to LiveUi(
            downloaded = 342 * MB, total = -1, speedBps = 2_100_000, uploadBps = 0, etaSeconds = -1, connections = 4,
            segments = emptyList(), pieces = null, peers = 0, seeds = 0, uploaded = 0,
        ),
        singleStream.id to LiveUi(
            downloaded = 41 * MB, total = 96 * MB, speedBps = 1_250_000, uploadBps = 0, etaSeconds = 46, connections = 1,
            segments = listOf(SegmentUi(0, 96 * MB - 1, 41 * MB, active = true)), pieces = null, peers = 0, seeds = 0, uploaded = 0,
        ),
        seeding.id to LiveUi(
            downloaded = 784 * MB, total = 784 * MB, speedBps = 0, uploadBps = 1_900_000, etaSeconds = -1, connections = 0,
            segments = emptyList(), pieces = null, peers = 9, seeds = 2, uploaded = 1_130 * MB,
        ),
    )

    val speed: SpeedSeries = SpeedHistory().run {
        val rnd = Random(3)
        for (i in 0 until 200) {
            val t = i * 300L
            val wave = 18_000_000 + 6_000_000 * sin(i / 40.0 * 2 * PI) + rnd.nextInt(-2_500_000, 2_500_000)
            val ramp = if (i < 20) i / 20.0 else 1.0
            record(t, (wave * ramp).toLong())
        }
        series(200 * 300L)
    }

    val peerList: List<PeerUi> = listOf(
        PeerUi("185.21.217.44:51413", "qBittorrent 5.1.2", 1_840_000, 64_000, 1f),
        PeerUi("[2a01:4f8:c17:1a2::1]:6881", "Transmission 4.0.6", 1_210_000, 22_000, 0.82f),
        PeerUi("91.121.73.18:49160", "libtorrent 2.0.11", 760_000, 180_000, 0.47f),
        PeerUi("73.42.105.9:60111", "Deluge 2.1.1", 120_000, 0, 0.12f),
    )
}
