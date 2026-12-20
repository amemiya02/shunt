package app.shunt.feature.downloads

import androidx.compose.runtime.Immutable
import app.shunt.model.DownloadTask
import app.shunt.model.ErrorCode
import app.shunt.model.Links
import app.shunt.model.PeerInfo
import app.shunt.model.SegmentState
import app.shunt.model.TaskKind
import app.shunt.model.TaskStatus
import app.shunt.model.TransferSnapshot

/** Which half of the transfer list the app shell is showing. */
enum class DownloadsFilter { ACTIVE, COMPLETED }

internal fun DownloadsFilter.matches(status: TaskStatus): Boolean = when (this) {
    DownloadsFilter.ACTIVE -> status != TaskStatus.COMPLETED
    DownloadsFilter.COMPLETED -> status == TaskStatus.COMPLETED
}

internal enum class FileType { VIDEO, AUDIO, ARCHIVE, APP, DOCUMENT, IMAGE, TORRENT, STREAM, OTHER }

internal fun fileTypeOf(kind: TaskKind, fileName: String): FileType {
    if (kind == TaskKind.HLS || kind == TaskKind.DASH) return FileType.STREAM
    return when (Links.categoryOf(fileName)) {
        "Video" -> FileType.VIDEO
        "Audio" -> FileType.AUDIO
        "Archives" -> FileType.ARCHIVE
        "Apps" -> FileType.APP
        "Docs" -> FileType.DOCUMENT
        "Images" -> FileType.IMAGE
        "Torrents" -> FileType.TORRENT
        else -> if (kind == TaskKind.TORRENT) FileType.TORRENT else FileType.OTHER
    }
}

/** Persisted, slowly changing part of a task: changes only when [app.shunt.model.ShuntController.tasks] emits. */
@Immutable
internal data class TaskItemUi(
    val id: String,
    val kind: TaskKind,
    val fileName: String,
    val fileType: FileType,
    val status: TaskStatus,
    val totalBytes: Long,
    val downloadedBytes: Long,
    val errorCode: ErrorCode?,
    val errorMessage: String?,
    val sourceUrl: String,
    val pageUrl: String?,
    val finalPath: String,
    val mimeType: String?,
    val resumable: Boolean,
    val connections: Int,
    val sequential: Boolean,
    val streamFileIndex: Int,
    val expectedChecksum: String?,
    val actualChecksum: String?,
    val createdAt: Long,
    val completedAt: Long?,
) {
    /** Only web and magnet links are worth copying; a local `.torrent` path is not a link. */
    val canCopyLink: Boolean
        get() = sourceUrl.startsWith("http://", true) || sourceUrl.startsWith("https://", true) || Links.isMagnet(sourceUrl)

    val isFinished: Boolean get() = status.isFinished

    companion object {
        fun of(task: DownloadTask) = TaskItemUi(
            id = task.id,
            kind = task.kind,
            fileName = task.fileName,
            fileType = fileTypeOf(task.kind, task.fileName),
            status = task.status,
            totalBytes = task.totalBytes,
            downloadedBytes = task.downloadedBytes,
            errorCode = task.errorCode,
            errorMessage = task.errorMessage,
            sourceUrl = task.request.url,
            pageUrl = task.pageUrl,
            finalPath = task.finalPath,
            mimeType = task.mimeType,
            resumable = task.resumable,
            connections = task.connections,
            sequential = task.sequential,
            streamFileIndex = task.selectedFiles?.firstOrNull() ?: 0,
            expectedChecksum = task.expectedChecksum,
            actualChecksum = task.actualChecksum,
            createdAt = task.createdAt,
            completedAt = task.completedAt,
        )
    }
}

@Immutable
internal data class SegmentUi(val start: Long, val end: Long, val downloaded: Long, val active: Boolean) {
    val length: Long get() = (end - start + 1).coerceAtLeast(0)
    val fraction: Float get() = if (length > 0) (downloaded.toDouble() / length).toFloat().coerceIn(0f, 1f) else 0f

    companion object {
        fun of(s: SegmentState) = SegmentUi(s.start, s.end, s.downloaded, s.active)
    }
}

/** Value-semantics wrapper over a piece bitmap; copies so an engine reusing its array cannot mutate what is on screen. */
@Immutable
internal class PieceBits private constructor(private val have: BooleanArray, val done: Int) {
    val size: Int get() = have.size
    operator fun get(index: Int): Boolean = have[index]

    override fun equals(other: Any?): Boolean =
        this === other || (other is PieceBits && done == other.done && have.contentEquals(other.have))

    override fun hashCode(): Int = have.contentHashCode()

    companion object {
        fun of(have: BooleanArray): PieceBits {
            val copy = have.copyOf()
            return PieceBits(copy, copy.count { it })
        }
    }
}

/** Live telemetry for one task, already reduced to what the UI draws. */
@Immutable
internal data class LiveUi(
    val downloaded: Long,
    val total: Long,
    val speedBps: Long,
    val uploadBps: Long,
    val etaSeconds: Long,
    val connections: Int,
    val segments: List<SegmentUi>,
    val pieces: PieceBits?,
    val peers: Int,
    val seeds: Int,
    val uploaded: Long,
) {
    companion object {
        fun of(s: TransferSnapshot) = LiveUi(
            downloaded = s.downloadedBytes,
            total = s.totalBytes,
            speedBps = s.speedBps,
            uploadBps = s.uploadBps,
            etaSeconds = s.etaSeconds,
            connections = s.connections,
            segments = s.segments.map(SegmentUi::of),
            pieces = s.pieces?.takeIf { it.total > 0 }?.let { PieceBits.of(it.have) },
            peers = s.peers,
            seeds = s.seeds,
            uploaded = s.uploadedBytes,
        )
    }
}

@Immutable
internal sealed interface BarModel {
    /** HTTP: every dynamic segment at its true byte position inside [total]. */
    data class Segments(val total: Long, val segments: List<SegmentUi>) : BarModel
    /** Torrent / HLS / DASH availability, drawn as a heat strip. */
    data class Pieces(val bits: PieceBits) : BarModel
    data class Fraction(val value: Float) : BarModel
    data object Indeterminate : BarModel
}

/** Visual treatment of a bar; each one differs by pattern as well as colour. */
internal enum class BarTone { ACTIVE, QUEUED, PAUSED, FAILED, NEEDS_REFRESH, DONE }

internal fun barToneOf(status: TaskStatus): BarTone = when (status) {
    TaskStatus.RUNNING, TaskStatus.POSTPROCESSING -> BarTone.ACTIVE
    TaskStatus.QUEUED, TaskStatus.WAITING_NETWORK -> BarTone.QUEUED
    TaskStatus.PAUSED -> BarTone.PAUSED
    TaskStatus.FAILED -> BarTone.FAILED
    TaskStatus.NEEDS_REFRESH -> BarTone.NEEDS_REFRESH
    TaskStatus.SEEDING, TaskStatus.COMPLETED -> BarTone.DONE
}

/** Persisted task merged with its live snapshot: the one value a row renders. */
@Immutable
internal data class Telemetry(
    val downloaded: Long,
    /** -1 while unknown. */
    val total: Long,
    /** null while the size is unknown. */
    val fraction: Float?,
    val speedBps: Long,
    val uploadBps: Long,
    val etaSeconds: Long,
    val connections: Int,
    val peers: Int,
    val seeds: Int,
    val uploaded: Long,
    val bar: BarModel,
    val tone: BarTone,
    val live: Boolean,
)

internal fun telemetryOf(item: TaskItemUi, live: LiveUi?): Telemetry {
    val total = live?.total?.takeIf { it > 0 } ?: item.totalBytes
    val downloaded = live?.downloaded ?: item.downloadedBytes
    val done = item.status == TaskStatus.COMPLETED || item.status == TaskStatus.SEEDING
    val pieces = live?.pieces
    val fraction = when {
        done -> 1f
        total > 0 -> (downloaded.toDouble() / total).toFloat().coerceIn(0f, 1f)
        pieces != null -> pieces.done.toFloat() / pieces.size
        else -> null
    }
    val bar = when {
        done -> BarModel.Fraction(1f)
        live != null && live.segments.isNotEmpty() && total > 0 -> BarModel.Segments(total, live.segments)
        pieces != null -> BarModel.Pieces(pieces)
        fraction != null -> BarModel.Fraction(fraction)
        else -> BarModel.Indeterminate
    }
    return Telemetry(
        downloaded = downloaded,
        total = total,
        fraction = fraction,
        speedBps = live?.speedBps ?: 0,
        uploadBps = live?.uploadBps ?: 0,
        etaSeconds = live?.etaSeconds ?: -1,
        connections = live?.connections ?: 0,
        peers = live?.peers ?: 0,
        seeds = live?.seeds ?: 0,
        uploaded = live?.uploaded ?: 0,
        bar = bar,
        tone = barToneOf(item.status),
        live = live != null,
    )
}

@Immutable
internal data class Aggregate(val downBps: Long, val upBps: Long, val running: Int) {
    companion object {
        val Idle = Aggregate(0, 0, 0)
    }
}

/** Tasks split for both filters; recomputed only when the task list changes, never on telemetry ticks. */
@Immutable
internal data class TaskLists(
    val byId: Map<String, TaskItemUi>,
    val active: List<TaskItemUi>,
    val completed: List<TaskItemUi>,
) {
    fun of(filter: DownloadsFilter): List<TaskItemUi> = if (filter == DownloadsFilter.ACTIVE) active else completed

    companion object {
        val Empty = TaskLists(emptyMap(), emptyList(), emptyList())

        fun of(tasks: List<DownloadTask>): TaskLists {
            val items = tasks.map(TaskItemUi::of)
            val (completed, active) = items.partition { DownloadsFilter.COMPLETED.matches(it.status) }
            return TaskLists(
                byId = items.associateBy { it.id },
                active = active,
                completed = completed.sortedByDescending { it.completedAt ?: it.createdAt },
            )
        }
    }
}

@Immutable
internal data class PeerUi(val address: String, val client: String, val downBps: Long, val upBps: Long, val progress: Float) {
    companion object {
        fun of(p: PeerInfo) = PeerUi(p.address, p.client, p.downBps, p.upBps, p.progress.coerceIn(0f, 1f))
    }
}

@Immutable
internal sealed interface PeersState {
    data object Loading : PeersState
    data class Loaded(val peers: List<PeerUi>) : PeersState
    data class Failed(val message: String?) : PeersState
}
