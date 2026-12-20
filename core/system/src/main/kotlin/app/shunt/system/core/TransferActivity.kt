package app.shunt.system.core

import app.shunt.model.DownloadTask
import app.shunt.model.TaskStatus
import app.shunt.model.TransferSnapshot

/** Aggregate view of the queue that drives the background host, locks and the ongoing notification. */
data class TransferActivity(
    val queued: Int = 0,
    val running: Int = 0,
    val waitingNetwork: Int = 0,
    val postprocessing: Int = 0,
    val seeding: Int = 0,
    val paused: Int = 0,
    /** Summed over RUNNING tasks. */
    val downloadedBytes: Long = 0,
    /** Summed over RUNNING tasks; meaningful only when [sizeKnown]. */
    val totalBytes: Long = 0,
    val sizeKnown: Boolean = true,
    val downloadBps: Long = 0,
    val uploadBps: Long = 0,
    /** Bytes still to fetch across active tasks of known size; -1 when nothing is known. */
    val remainingBytes: Long = -1,
    val bytesMoving: Boolean = false,
    /** Name of the only RUNNING / POSTPROCESSING task, when there is exactly one. */
    val focusName: String? = null,
    /** Finished torrents kept loaded because a player still reads them; the process must stay up to serve it. */
    val streaming: Int = 0,
) {
    val active: Int get() = queued + running + waitingNetwork + postprocessing + seeding + streaming
    val needsHost: Boolean get() = active > 0

    /** 0..1, or null when the total is unknown. */
    val progress: Float?
        get() = if (sizeKnown && totalBytes > 0) (downloadedBytes.toDouble() / totalBytes).toFloat().coerceIn(0f, 1f) else null

    companion object {
        fun of(tasks: List<DownloadTask>, snapshots: Map<String, TransferSnapshot>, streaming: Int = 0): TransferActivity {
            var queued = 0; var running = 0; var waiting = 0; var post = 0; var seeding = 0; var paused = 0
            var downloaded = 0L; var total = 0L; var sizeKnown = true
            var down = 0L; var up = 0L; var remaining = 0L; var remainingKnown = false
            var seedingTraffic = false
            var focus: String? = null; var focusCount = 0
            for (task in tasks) {
                val snap = snapshots[task.id]
                when (task.status) {
                    TaskStatus.QUEUED -> queued++
                    TaskStatus.RUNNING -> {
                        running++
                        val got = snap?.downloadedBytes ?: task.downloadedBytes
                        val size = snap?.totalBytes?.takeIf { it > 0 } ?: task.totalBytes
                        downloaded += got
                        if (size > 0) total += size else sizeKnown = false
                        down += snap?.speedBps ?: 0
                        up += snap?.uploadBps ?: 0
                    }
                    TaskStatus.WAITING_NETWORK -> waiting++
                    TaskStatus.POSTPROCESSING -> post++
                    TaskStatus.SEEDING -> {
                        seeding++
                        up += snap?.uploadBps ?: 0
                        if (snap != null && (snap.uploadBps > 0 || snap.speedBps > 0)) seedingTraffic = true
                    }
                    TaskStatus.PAUSED -> paused++
                    else -> Unit
                }
                if (task.status == TaskStatus.RUNNING || task.status == TaskStatus.POSTPROCESSING) {
                    focusCount++
                    focus = task.fileName
                }
                if (task.status == TaskStatus.QUEUED || task.status == TaskStatus.RUNNING || task.status == TaskStatus.WAITING_NETWORK) {
                    val size = snap?.totalBytes?.takeIf { it > 0 } ?: task.totalBytes
                    if (size > 0) {
                        remaining += (size - (snap?.downloadedBytes ?: task.downloadedBytes)).coerceAtLeast(0)
                        remainingKnown = true
                    }
                }
            }
            return TransferActivity(
                queued = queued,
                running = running,
                waitingNetwork = waiting,
                postprocessing = post,
                seeding = seeding,
                paused = paused,
                downloadedBytes = downloaded,
                totalBytes = total,
                sizeKnown = sizeKnown,
                downloadBps = down,
                uploadBps = up,
                remainingBytes = if (remainingKnown) remaining else -1,
                bytesMoving = running > 0 || post > 0 || seedingTraffic,
                focusName = if (focusCount == 1) focus else null,
                streaming = streaming,
            )
        }
    }
}
