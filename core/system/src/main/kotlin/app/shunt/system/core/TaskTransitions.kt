package app.shunt.system.core

import app.shunt.model.DownloadTask
import app.shunt.model.ErrorCode
import app.shunt.model.Links
import app.shunt.model.TaskKind
import app.shunt.model.TaskStatus

/** Pure status rules for user actions and engine events. A null result means "ignore". */
object TaskTransitions {
    val TaskKind.isStream: Boolean get() = this == TaskKind.HLS || this == TaskKind.DASH

    fun pauseTarget(task: DownloadTask): TaskStatus? = if (task.status.canPause) TaskStatus.PAUSED else null

    /** A paused or failed torrent whose payload already completed goes back to seeding, not to the queue. */
    fun resumeTarget(task: DownloadTask): TaskStatus? = when {
        !task.status.canResume -> null
        task.kind == TaskKind.TORRENT && task.completedAt != null -> TaskStatus.SEEDING
        else -> TaskStatus.QUEUED
    }

    /** The payload on disk is known to be wrong: resuming must start over instead of continuing. */
    fun restartsFromScratch(task: DownloadTask): Boolean =
        task.status == TaskStatus.FAILED && task.errorCode == ErrorCode.CHECKSUM_MISMATCH

    /** Tasks "Resume all" picks up: those that can plausibly succeed without user input. */
    fun resumableByResumeAll(task: DownloadTask): Boolean =
        task.status == TaskStatus.PAUSED ||
            (task.status == TaskStatus.FAILED && task.errorCode != ErrorCode.CHECKSUM_MISMATCH &&
                task.errorCode != ErrorCode.UNSUPPORTED && task.errorCode != ErrorCode.PERMISSION)

    /**
     * A network failure while the network policy is no longer satisfied is a wait, not an error:
     * the queue resumes the task when connectivity returns.
     */
    fun onFailed(task: DownloadTask, code: ErrorCode, message: String, networkAllows: Boolean): DownloadTask? {
        if (task.status != TaskStatus.RUNNING && task.status != TaskStatus.SEEDING) return null
        if (code == ErrorCode.NETWORK && !networkAllows) return task.copy(status = TaskStatus.WAITING_NETWORK)
        return task.copy(status = TaskStatus.FAILED, errorCode = code, errorMessage = message)
    }

    fun onNeedsRefresh(task: DownloadTask, message: String): DownloadTask? =
        if (task.status == TaskStatus.RUNNING) {
            task.copy(status = TaskStatus.NEEDS_REFRESH, errorCode = ErrorCode.LINK_EXPIRED, errorMessage = message)
        } else {
            null
        }

    /**
     * A torrent's file name is the root its engine writes on disk (libtorrent's already sanitised path element),
     * so it is taken verbatim; anything that could not be a single path element is refused (null).
     */
    fun torrentRoot(name: String?): String? =
        name?.takeIf { it.isNotBlank() && it != "." && it != ".." && '/' !in it && '\u0000' !in it }

    fun onMetadata(task: DownloadTask, totalBytes: Long, fileName: String?): DownloadTask? {
        val reported = fileName?.takeIf { it.isNotBlank() }
        val name = when {
            reported == null -> task.fileName
            task.kind == TaskKind.TORRENT -> torrentRoot(reported) ?: task.fileName
            else -> Links.sanitizeFileName(reported)
        }
        val total = if (totalBytes >= 0) totalBytes else task.totalBytes
        if (name == task.fileName && total == task.totalBytes) return null
        return task.copy(fileName = name, totalBytes = total)
    }

    /**
     * Whether a `Completed` event starts post-processing. Re-emissions are ignored: a torrent restarted for
     * seeding reports completion again, and a pipeline that is already running must not be started twice.
     */
    fun acceptsCompletion(task: DownloadTask): Boolean =
        task.completedAt == null && task.status != TaskStatus.COMPLETED && task.status != TaskStatus.POSTPROCESSING

    fun completedStatus(task: DownloadTask, seed: Boolean): TaskStatus =
        if (task.kind == TaskKind.TORRENT && seed) TaskStatus.SEEDING else TaskStatus.COMPLETED
}
