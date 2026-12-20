package app.shunt.engine

import app.shunt.model.ErrorCode
import app.shunt.model.PeerInfo
import app.shunt.model.ProbeResult
import app.shunt.model.RefreshOutcome
import app.shunt.model.RequestContext
import app.shunt.model.TaskKind
import app.shunt.model.TorrentFileEntry
import app.shunt.model.TransferSnapshot
import kotlinx.coroutines.flow.SharedFlow

/**
 * A transfer engine. The controller in :core:system owns queueing, persistence of task rows and policy;
 * an engine owns bytes on disk and its own resume state (sidecar files in [EngineTaskSpec.stateDir]),
 * so that [start] on a task that was interrupted — including by process death — continues where it stopped.
 *
 * Threading: every function may be called from any thread; suspend functions must not block the caller's dispatcher.
 */
interface DownloadEngine {
    val kinds: Set<TaskKind>

    /** Cheap syntactic check used to route an intake link to an engine (no I/O). */
    fun accepts(url: String): Boolean

    /**
     * Resolve metadata without creating a task. HTTP: the probe must not burn a single-use link —
     * issue `GET` with `Range: bytes=0-` and read headers only. HLS/DASH: list variants.
     * Torrent: fetch metadata for a magnet (may take a while) and return the file tree.
     * Throws [app.shunt.model.ShuntException].
     */
    suspend fun probe(request: RequestContext): ProbeResult

    /** Start or resume. Idempotent for a task that is already running. Returns once the task is loaded. */
    suspend fun start(spec: EngineTaskSpec)

    /** Stop transferring and durably persist resume state. Unknown ids are ignored. */
    suspend fun pause(taskId: String)

    /** Stop and forget the task; delete partial and state files, and the finished payload too when [deleteFiles]. */
    suspend fun remove(spec: EngineTaskSpec, deleteFiles: Boolean)

    /**
     * Hot-swap the request of a paused / expired task after validating that [request] addresses the same
     * resource (size, ETag / Last-Modified when present, otherwise a re-fetched sample of completed bytes).
     * Does not start the task.
     */
    suspend fun updateRequest(spec: EngineTaskSpec, request: RequestContext): RefreshOutcome

    /** Telemetry for every loaded task. Called by the controller about every 300 ms; must be cheap and lock-light. */
    fun snapshots(): List<TransferSnapshot>

    /** Terminal and state-changing notifications. Must not replay. */
    val events: SharedFlow<EngineEvent>

    fun configure(config: EngineConfig)

    /** fsync data and resume state of everything running, within ~2 s. Called before the process may be frozen or killed. */
    suspend fun flush()
}

data class EngineTaskSpec(
    val taskId: String,
    val kind: TaskKind,
    val request: RequestContext,
    /** Absolute path of the finished file (torrents: the save directory). Engines write `<outputPath>.shunt.part` until done. */
    val outputPath: String,
    /** Private app directory for sidecar/resume files of this task; survives restarts. */
    val stateDir: String,
    val totalBytes: Long = -1,
    val resumable: Boolean = true,
    val etag: String? = null,
    val lastModified: String? = null,
    val connections: Int = 8,
    val variantId: String? = null,
    val selectedFiles: List<Int>? = null,
    val sequential: Boolean = false,
    /** Keep seeding after a torrent completes. */
    val seed: Boolean = false,
)

sealed interface EngineEvent {
    val taskId: String

    /**
     * Payload is complete on disk.
     * HTTP / torrent: [artifacts] is the single final path, already renamed from `.shunt.part`.
     * HLS / DASH: [artifacts] are the downloaded elementary containers (one muxed file, or video + audio),
     * still to be remuxed by the controller into [EngineTaskSpec.outputPath]; [container] is "ts", "fmp4" or "webm" (DASH WebM representations).
     */
    data class Completed(
        override val taskId: String,
        val artifacts: List<String>,
        val totalBytes: Long,
        val sha256: String? = null,
        val container: String = "file",
    ) : EngineEvent

    data class Failed(override val taskId: String, val code: ErrorCode, val message: String) : EngineEvent

    /** 401/403/410 mid-transfer: completed bytes are kept, the task waits for [DownloadEngine.updateRequest]. */
    data class NeedsRefresh(override val taskId: String, val httpStatus: Int) : EngineEvent

    /** Size or name became known / changed after start (chunked responses, torrent metadata). */
    data class MetadataChanged(
        override val taskId: String,
        val totalBytes: Long,
        val fileName: String? = null,
        val torrentFiles: List<TorrentFileEntry> = emptyList(),
    ) : EngineEvent
}

data class EngineConfig(
    /** bytes/s, 0 = unlimited; shared by all tasks of the engine. */
    val maxDownloadBps: Long = 0,
    val maxUploadBps: Long = 0,
    val userAgent: String = "",
    /** `socks5://host:port` / `http://host:port`, empty = direct. */
    val proxy: String = "",
    /** Device is hot: halve connection counts and stretch flush intervals. */
    val thermalThrottle: Boolean = false,
    val torrentMaxConnections: Int = 60,
    val torrentDht: Boolean = true,
)

/** Optional capabilities of the torrent engine. */
interface TorrentExtras {
    /** `http://127.0.0.1:<port>/<taskId>/<fileIndex>` served with Range support, blocking on missing pieces. */
    fun streamUrl(taskId: String, fileIndex: Int): String?
    suspend fun peers(taskId: String): List<PeerInfo>

    /**
     * A player is reading one of the task's files through [streamUrl], or did so moments ago (players reconnect
     * for every seek). While true, the task must stay loaded and its files must stay where they are. Cheap.
     */
    fun hasActiveStreams(taskId: String): Boolean
}
