package app.shunt.system.core

import app.shunt.data.TaskStore
import app.shunt.engine.DownloadEngine
import app.shunt.engine.EngineConfig
import app.shunt.engine.EngineEvent
import app.shunt.engine.EngineTaskSpec
import app.shunt.engine.TorrentExtras
import app.shunt.model.DownloadTask
import app.shunt.model.PeerInfo
import app.shunt.model.ProbeResult
import app.shunt.model.RefreshOutcome
import app.shunt.model.RequestContext
import app.shunt.model.ShuntSettings
import app.shunt.model.TaskKind
import app.shunt.model.TransferSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import java.io.File
import java.util.concurrent.ConcurrentHashMap

open class FakeEngine(override val kinds: Set<TaskKind> = setOf(TaskKind.HTTP)) : DownloadEngine {
    val started = mutableListOf<EngineTaskSpec>()
    val paused = mutableListOf<String>()
    val removed = mutableListOf<Pair<String, Boolean>>()
    val updated = mutableListOf<Pair<String, RequestContext>>()
    val configs = mutableListOf<EngineConfig>()
    val loaded = linkedSetOf<String>()
    val reported = ConcurrentHashMap<String, TransferSnapshot>()
    var flushes = 0
    var refreshOutcome: RefreshOutcome = RefreshOutcome.Accepted
    /** When set, updateRequest suspends until it completes. */
    var refreshGate: CompletableDeferred<Unit>? = null
    /** Each start pops one failure (if any) after waiting for [startGate]. */
    val startFailures = ArrayDeque<Exception>()
    var startGate: CompletableDeferred<Unit>? = null
    var probeResult: (RequestContext) -> ProbeResult = { request ->
        ProbeResult(TaskKind.HTTP, request, fileName = "file.bin", totalBytes = 1_000, resumable = true)
    }
    val probed = mutableListOf<RequestContext>()

    override val events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 64)

    override fun accepts(url: String): Boolean = url.startsWith("http", ignoreCase = true)

    override suspend fun probe(request: RequestContext): ProbeResult {
        probed += request
        return probeResult(request)
    }

    override suspend fun start(spec: EngineTaskSpec) {
        startGate?.await()
        startFailures.removeFirstOrNull()?.let { throw it }
        started += spec
        loaded += spec.taskId
    }

    override suspend fun pause(taskId: String) {
        paused += taskId
        loaded -= taskId
    }

    override suspend fun remove(spec: EngineTaskSpec, deleteFiles: Boolean) {
        removed += spec.taskId to deleteFiles
        loaded -= spec.taskId
    }

    override suspend fun updateRequest(spec: EngineTaskSpec, request: RequestContext): RefreshOutcome {
        updated += spec.taskId to request
        refreshGate?.await()
        return refreshOutcome
    }

    override fun snapshots(): List<TransferSnapshot> = loaded.mapNotNull { reported[it] }

    override fun configure(config: EngineConfig) {
        configs += config
    }

    override suspend fun flush() {
        flushes++
    }

    fun startedIds(): List<String> = started.map { it.taskId }
}

class FakeTorrentEngine : FakeEngine(setOf(TaskKind.HTTP, TaskKind.TORRENT)), TorrentExtras {
    /** Tasks a player is streaming. */
    val streaming = ConcurrentHashMap.newKeySet<String>()

    override fun streamUrl(taskId: String, fileIndex: Int): String? = null
    override suspend fun peers(taskId: String): List<PeerInfo> = emptyList()
    override fun hasActiveStreams(taskId: String): Boolean = taskId in streaming
}

class FakeStore(initial: List<DownloadTask> = emptyList()) : TaskStore {
    val rows = LinkedHashMap<String, DownloadTask>().apply { initial.forEach { put(it.id, it) } }
    val progressWrites = mutableListOf<Triple<String, Long, Long>>()
    var loadFailure: Exception? = null

    override suspend fun loadAll(): List<DownloadTask> {
        loadFailure?.let { throw it }
        return rows.values.toList()
    }
    override suspend fun upsert(task: DownloadTask) {
        rows[task.id] = task
    }

    override suspend fun upsertAll(tasks: List<DownloadTask>) = tasks.forEach { rows[it.id] = it }
    override suspend fun updateProgress(id: String, downloadedBytes: Long, totalBytes: Long) {
        progressWrites += Triple(id, downloadedBytes, totalBytes)
        rows[id]?.let { rows[id] = it.copy(downloadedBytes = downloadedBytes, totalBytes = totalBytes) }
    }

    override suspend fun delete(id: String) {
        rows.remove(id)
    }
}

class FakePlatform(private val root: File) : ControllerPlatform {
    val completed = mutableListOf<DownloadTask>()
    val finalized = mutableListOf<String>()
    val remuxed = mutableListOf<List<String>>()
    val deleted = mutableListOf<String>()
    val emptied = mutableListOf<String>()
    val errors = mutableListOf<Pair<String, Throwable>>()
    val prunes = mutableListOf<Set<String>>()
    var freeBytes = Long.MAX_VALUE / 4
    /** When set, remux reports half progress and then suspends until it completes. */
    var remuxGate: CompletableDeferred<Unit>? = null
    /**
     * When [publishDir] is set, finalizeLocation copies the payload there, reports the move, runs [afterMoved],
     * deletes the private copy and then suspends on [publishGate] (when set), like the MediaStore publisher.
     */
    var publishGate: CompletableDeferred<Unit>? = null
    var publishDir: File? = null
    var afterMoved: (() -> Unit)? = null

    override val messages = object : ControllerMessages {
        override fun linkExpired(httpStatus: Int) = "expired $httpStatus"
        override fun diskFull(neededBytes: Long, availableBytes: Long) = "disk full $neededBytes/$availableBytes"
        override fun checksumMismatch(expected: String, actual: String) = "mismatch $expected $actual"
        override fun invalidChecksum(value: String) = "invalid $value"
        override fun unsupportedLink(url: String) = "unsupported $url"
        override fun noEngine(kind: TaskKind) = "no engine $kind"
        override fun taskNotFound() = "not found"
    }

    override fun downloadRoot(settings: ShuntSettings): String = root.path
    override fun stateDir(taskId: String): String = File(root, ".state/$taskId").path
    override fun exists(path: String): Boolean = File(path).exists()
    override fun isFile(path: String): Boolean = File(path).isFile
    override fun isWritableDirectory(path: String): Boolean = File(path).let { it.isDirectory || it.mkdirs() }
    override fun freeBytes(directory: String): Long = freeBytes
    override fun canSeedInPlace(task: DownloadTask): Boolean = true
    override suspend fun importContent(uri: String): String = File(root, "imported.torrent").path

    /** Like the Android platform: a "webm" container is muxed into a `.webm` file named through [names]. */
    override suspend fun remux(
        task: DownloadTask,
        artifacts: List<String>,
        container: String,
        names: PayloadNames,
        onProgress: (done: Long, total: Long) -> Unit,
    ): RemuxOutcome {
        remuxed += artifacts
        remuxGate?.let {
            onProgress(50, 100)
            it.await()
        }
        val name = if (container == "webm") names.claim(FileNames.withExtension(task.fileName, "webm")) else task.fileName
        val output = File(task.directory, name)
        output.writeText("remuxed:" + artifacts.joinToString())
        onProgress(1, 1)
        return RemuxOutcome(output.path)
    }

    override suspend fun finalizeLocation(
        task: DownloadTask,
        path: String,
        extraFiles: List<String>,
        onProgress: (done: Long, total: Long) -> Unit,
        onMoved: suspend (FinalLocation) -> Unit,
    ): FinalLocation {
        finalized += path
        val file = File(path)
        val target = publishDir ?: return FinalLocation(file.parent!!, file.name)
        target.mkdirs()
        val moved = File(target, file.name)
        file.copyRecursively(moved, overwrite = true)
        val location = FinalLocation(target.path, moved.name)
        onMoved(location)
        afterMoved?.invoke()
        file.deleteRecursively()
        publishGate?.await()
        return location
    }

    override fun sizeOf(path: String): Long = File(path).let { if (it.exists()) it.length() else -1 }
    override suspend fun deletePayload(task: DownloadTask) {
        deleted += task.finalPath
        File(task.finalPath).deleteRecursively()
    }

    override fun removeIfEmpty(directory: String) {
        val dir = File(directory)
        if (dir.isDirectory && dir.list()?.isEmpty() == true && dir.delete()) emptied += directory
    }

    override fun cleanupTask(task: DownloadTask) = Unit
    override fun pruneImports(referencedUrls: Set<String>) {
        prunes += referencedUrls
    }
    override fun onCompleted(task: DownloadTask) {
        completed += task
    }

    override fun reportError(where: String, error: Throwable) {
        errors += where to error
    }
}
