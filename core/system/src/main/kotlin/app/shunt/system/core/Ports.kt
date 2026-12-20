package app.shunt.system.core

import app.shunt.model.DownloadTask
import app.shunt.model.ShuntSettings
import app.shunt.model.TaskKind

/** Default network as the controller sees it. */
data class NetworkState(val connected: Boolean, val metered: Boolean) {
    companion object {
        val Unmetered = NetworkState(connected = true, metered = false)
        val Offline = NetworkState(connected = false, metered = false)
    }
}

/** Localised texts the controller stores in [DownloadTask.errorMessage] or throws. */
interface ControllerMessages {
    fun linkExpired(httpStatus: Int): String
    fun diskFull(neededBytes: Long, availableBytes: Long): String
    fun checksumMismatch(expected: String, actual: String): String
    fun invalidChecksum(value: String): String
    fun unsupportedLink(url: String): String
    fun noEngine(kind: TaskKind): String
    fun taskNotFound(): String
}

/** Where post-processing left the payload. [extraFiles] are side files kept next to it (e.g. separate audio). */
data class RemuxOutcome(val path: String, val extraFiles: List<String> = emptyList(), val note: String? = null)

data class FinalLocation(val directory: String, val fileName: String, val note: String? = null)

/** The controller's naming rules, for files post-processing writes next to a task's payload. */
interface PayloadNames {
    /**
     * [desired], or the first free `name (n).ext`, in the task's directory: not used by an existing file, a partial
     * download or another task. [own] are paths that already belong to this task and do not count as taken.
     */
    suspend fun free(desired: String, own: Set<String> = emptySet()): String

    /** Like [free], and makes the result the task's file name so that no task added meanwhile can take it. */
    suspend fun claim(desired: String, own: Set<String> = emptySet()): String
}

/**
 * Everything the controller needs from the platform: storage policy, post-processing, notifications.
 * Kept free of Android types so the controller runs in plain JVM tests.
 */
interface ControllerPlatform {
    val messages: ControllerMessages

    /** Absolute download root under the current storage policy (no category sub-folder). */
    fun downloadRoot(settings: ShuntSettings): String

    /** Private directory for an engine's sidecar files of one task. */
    fun stateDir(taskId: String): String

    fun exists(path: String): Boolean

    fun isFile(path: String): Boolean

    /** Creates [path] if needed; false when it cannot be written. */
    fun isWritableDirectory(path: String): Boolean

    /** Free bytes on the volume holding [directory]; -1 when unknown. */
    fun freeBytes(directory: String): Long

    /** A torrent can only seed from where it was downloaded if that location is final (not app-private). */
    fun canSeedInPlace(task: DownloadTask): Boolean

    /** Copies a `content://` document into app-private storage and returns its absolute path. */
    suspend fun importContent(uri: String): String

    /**
     * Turns HLS/DASH artifacts into the task's final file (or keeps them playable when that is impossible).
     * [container] is the engine's "ts", "fmp4" or "webm"; a WebM result is named `.webm`. Every name other than
     * the task's current one is chosen through [names].
     */
    suspend fun remux(
        task: DownloadTask,
        artifacts: List<String>,
        container: String,
        names: PayloadNames,
        onProgress: (done: Long, total: Long) -> Unit,
    ): RemuxOutcome

    /**
     * Publishes a finished payload (MediaStore when it sits in app-private storage) and media-scans it.
     * When the payload moves, [onMoved] is awaited once the new copy is complete and before the old one is
     * deleted, so the new location can be made durable first; the caller learns it even when cancelled afterwards.
     * Publishing a folder never merges it into an existing public folder.
     */
    suspend fun finalizeLocation(
        task: DownloadTask,
        path: String,
        extraFiles: List<String>,
        onProgress: (done: Long, total: Long) -> Unit,
        onMoved: suspend (FinalLocation) -> Unit,
    ): FinalLocation

    /** Size of a file, or the summed size of a directory tree. */
    fun sizeOf(path: String): Long

    /**
     * Deletes a finished payload wherever it ended up (including MediaStore-owned files): the task's own
     * `directory/fileName` (a torrent's root folder) and stream side files, never its directory.
     */
    suspend fun deletePayload(task: DownloadTask)

    /** Deletes [directory] when it is empty (a torrent's own wrapper folder); anything with content stays. */
    fun removeIfEmpty(directory: String)

    /** Removes per-task private leftovers: engine state dir, imported `.torrent` copy. */
    fun cleanupTask(task: DownloadTask)

    /** Deletes stale imported documents that no task references. */
    fun pruneImports(referencedUrls: Set<String>)

    fun onCompleted(task: DownloadTask)

    fun reportError(where: String, error: Throwable)
}
