package app.shunt.engine.http

import app.shunt.engine.DownloadEngine
import app.shunt.engine.EngineConfig
import app.shunt.engine.EngineEvent
import app.shunt.engine.EngineTaskSpec
import app.shunt.engine.http.ffi.InternalException
import app.shunt.engine.http.ffi.NativeConfig
import app.shunt.engine.http.ffi.NativeErrorCode
import app.shunt.engine.http.ffi.NativeEvent
import app.shunt.engine.http.ffi.NativeException
import app.shunt.engine.http.ffi.NativeHttpEngine
import app.shunt.engine.http.ffi.NativeProbeResult
import app.shunt.engine.http.ffi.NativeRefreshOutcome
import app.shunt.engine.http.ffi.NativeRequest
import app.shunt.engine.http.ffi.NativeSnapshot
import app.shunt.engine.http.ffi.NativeTaskKind
import app.shunt.engine.http.ffi.NativeTaskSpec
import app.shunt.model.ErrorCode
import app.shunt.model.PieceMap
import app.shunt.model.ProbeResult
import app.shunt.model.RefreshOutcome
import app.shunt.model.RequestContext
import app.shunt.model.SegmentState
import app.shunt.model.ShuntException
import app.shunt.model.StreamVariant
import app.shunt.model.TaskKind
import app.shunt.model.TransferSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * HTTP / HLS / DASH engine backed by the Rust crate in `engine/http/rust` (libshunt_http.so, UniFFI over JNA).
 *
 * The native library is loaded on first use, off the caller's thread for suspend functions. Every task
 * failure after [start] returns is reported through [events]; the suspend functions themselves throw
 * [ShuntException] only for problems with the call itself.
 */
class RustHttpEngine() : DownloadEngine {

    override val kinds: Set<TaskKind> = setOf(TaskKind.HTTP, TaskKind.HLS, TaskKind.DASH)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineName("RustHttpEngine"))

    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 256)
    override val events: SharedFlow<EngineEvent> = _events.asSharedFlow()

    private val lock = Any()

    @Volatile private var nativeEngine: NativeHttpEngine? = null

    @Volatile private var pendingConfig: EngineConfig? = null

    override fun accepts(url: String): Boolean {
        val u = url.trim()
        return (u.startsWith("http://", ignoreCase = true) && u.length > "http://".length) ||
            (u.startsWith("https://", ignoreCase = true) && u.length > "https://".length)
    }

    override suspend fun probe(request: RequestContext): ProbeResult =
        call { engine().probe(request.toNative()) }.toModel(request)

    override suspend fun start(spec: EngineTaskSpec) {
        val native = spec.toNative()
        call { engine().start(native) }
    }

    override suspend fun pause(taskId: String) {
        val engine = nativeEngine ?: return
        call { engine.pause(taskId) }
    }

    override suspend fun remove(spec: EngineTaskSpec, deleteFiles: Boolean) {
        val native = spec.toNative()
        call { engine().remove(native, deleteFiles) }
    }

    override suspend fun updateRequest(spec: EngineTaskSpec, request: RequestContext): RefreshOutcome {
        val native = spec.toNative()
        return when (val outcome = call { engine().updateRequest(native, request.toNative()) }) {
            is NativeRefreshOutcome.Accepted -> RefreshOutcome.Accepted
            is NativeRefreshOutcome.Mismatch -> RefreshOutcome.Mismatch(outcome.reason)
        }
    }

    /** Before the first task the library may not be loaded yet; nothing can be running then. */
    override fun snapshots(): List<TransferSnapshot> {
        val engine = nativeEngine ?: return emptyList()
        return try {
            engine.snapshots().map { it.toModel() }
        } catch (e: InternalException) {
            emptyList()
        }
    }

    override fun configure(config: EngineConfig) {
        synchronized(lock) {
            val engine = nativeEngine
            if (engine == null) {
                pendingConfig = config
            } else {
                engine.configure(config.toNative())
            }
        }
    }

    override suspend fun flush() {
        val engine = nativeEngine ?: return
        call { engine.flush() }
    }

    private suspend fun engine(): NativeHttpEngine =
        nativeEngine ?: withContext(Dispatchers.IO) { createEngine() }

    private fun createEngine(): NativeHttpEngine = synchronized(lock) {
        nativeEngine ?: NativeHttpEngine().also { engine ->
            pendingConfig?.let { engine.configure(it.toNative()) }
            pendingConfig = null
            nativeEngine = engine
            scope.launch { pumpEvents(engine) }
        }
    }

    private suspend fun pumpEvents(engine: NativeHttpEngine) {
        while (scope.isActive) {
            val event = try {
                engine.nextEvent() ?: return
            } catch (e: CancellationException) {
                throw e
            } catch (e: InternalException) {
                delay(100)
                continue
            }
            _events.emit(event.toModel())
        }
    }

    private suspend inline fun <T> call(block: () -> T): T =
        try {
            block()
        } catch (e: NativeException.Failure) {
            throw ShuntException(e.code.toModel(), e.detail, e)
        } catch (e: InternalException) {
            throw ShuntException(ErrorCode.UNKNOWN, e.message ?: "native engine error", e)
        } catch (e: LinkageError) {
            throw ShuntException(ErrorCode.UNSUPPORTED, "native engine is not available on this device", e)
        }
}

private fun RequestContext.toNative() = NativeRequest(url = url, headers = headers)

private fun EngineTaskSpec.toNative(): NativeTaskSpec {
    val nativeKind = when (kind) {
        TaskKind.HTTP -> NativeTaskKind.HTTP
        TaskKind.HLS -> NativeTaskKind.HLS
        TaskKind.DASH -> NativeTaskKind.DASH
        TaskKind.TORRENT -> throw ShuntException(ErrorCode.UNSUPPORTED, "torrents are not handled by the HTTP engine")
    }
    return NativeTaskSpec(
        taskId = taskId,
        kind = nativeKind,
        request = request.toNative(),
        outputPath = outputPath,
        stateDir = stateDir,
        totalBytes = totalBytes,
        resumable = resumable,
        etag = etag,
        lastModified = lastModified,
        connections = connections.coerceIn(1, 32),
        variantId = variantId,
    )
}

private fun EngineConfig.toNative() = NativeConfig(
    maxDownloadBps = maxDownloadBps.coerceAtLeast(0),
    userAgent = userAgent,
    proxy = proxy,
    thermalThrottle = thermalThrottle,
)

private fun NativeTaskKind.toModel() = when (this) {
    NativeTaskKind.HTTP -> TaskKind.HTTP
    NativeTaskKind.HLS -> TaskKind.HLS
    NativeTaskKind.DASH -> TaskKind.DASH
}

/**
 * The task keeps the request exactly as the user supplied it, even when the probe was redirected: every
 * connection starts from it again, so the HTTP client re-scopes Cookie / Authorization on each hop and a
 * short-lived signed redirect target is never pinned.
 */
internal fun NativeProbeResult.toModel(original: RequestContext) = ProbeResult(
    kind = kind.toModel(),
    request = original,
    fileName = fileName,
    totalBytes = totalBytes,
    resumable = resumable,
    mimeType = mimeType,
    etag = etag,
    lastModified = lastModified,
    variants = variants.map { StreamVariant(it.id, it.label, it.bandwidth, it.width, it.height) },
)

private fun NativeSnapshot.toModel() = TransferSnapshot(
    taskId = taskId,
    downloadedBytes = downloadedBytes,
    totalBytes = totalBytes,
    speedBps = speedBps,
    etaSeconds = etaSeconds,
    connections = connections,
    segments = segments.map { SegmentState(it.start, it.end, it.downloaded, it.active) },
    pieces = pieces?.let { bytes -> PieceMap(BooleanArray(bytes.size) { bytes[it] != 0.toByte() }) },
)

private fun NativeEvent.toModel(): EngineEvent = when (this) {
    is NativeEvent.Completed -> EngineEvent.Completed(taskId, artifacts, totalBytes, sha256, container)
    is NativeEvent.Failed -> EngineEvent.Failed(taskId, code.toModel(), message)
    is NativeEvent.NeedsRefresh -> EngineEvent.NeedsRefresh(taskId, httpStatus)
    is NativeEvent.MetadataChanged -> EngineEvent.MetadataChanged(taskId, totalBytes, fileName)
}

internal fun NativeErrorCode.toModel(): ErrorCode = when (this) {
    NativeErrorCode.NETWORK -> ErrorCode.NETWORK
    NativeErrorCode.HTTP_STATUS -> ErrorCode.HTTP_STATUS
    NativeErrorCode.LINK_EXPIRED -> ErrorCode.LINK_EXPIRED
    NativeErrorCode.DISK_FULL -> ErrorCode.DISK_FULL
    NativeErrorCode.IO -> ErrorCode.IO
    NativeErrorCode.FILE_CHANGED -> ErrorCode.FILE_CHANGED
    NativeErrorCode.UNSUPPORTED -> ErrorCode.UNSUPPORTED
    NativeErrorCode.CANCELLED -> ErrorCode.CANCELLED
    NativeErrorCode.CHECKSUM_MISMATCH -> ErrorCode.CHECKSUM_MISMATCH
    NativeErrorCode.PERMISSION -> ErrorCode.PERMISSION
    NativeErrorCode.UNKNOWN -> ErrorCode.UNKNOWN
}
