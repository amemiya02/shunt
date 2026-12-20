package app.shunt.system.core

import app.shunt.data.TaskStore
import app.shunt.engine.DownloadEngine
import app.shunt.engine.EngineConfig
import app.shunt.engine.EngineEvent
import app.shunt.engine.EngineTaskSpec
import app.shunt.engine.TorrentExtras
import app.shunt.model.DownloadTask
import app.shunt.model.ErrorCode
import app.shunt.model.IntakeRequest
import app.shunt.model.Links
import app.shunt.model.NewTaskSpec
import app.shunt.model.PeerInfo
import app.shunt.model.ProbeResult
import app.shunt.model.RefreshOutcome
import app.shunt.model.RequestContext
import app.shunt.model.ShuntController
import app.shunt.model.ShuntException
import app.shunt.model.ShuntSettings
import app.shunt.model.TaskKind
import app.shunt.model.TaskStatus
import app.shunt.model.TransferSnapshot
import app.shunt.system.core.TaskTransitions.isStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * The control plane. State lives in memory (loaded from [store] once, written through on every change);
 * engines are driven through a per-task operation chain so that start / pause / remove for one task always
 * reach the engine in the order they were decided, without serialising unrelated tasks.
 *
 * Locking rule: [mutex] guards [byId] and [loaded]. Engine calls never run under it, and nothing joins an
 * engine operation while holding it.
 */
class DefaultShuntController(
    private val engines: List<DownloadEngine>,
    private val store: TaskStore,
    private val settings: StateFlow<ShuntSettings>,
    private val network: StateFlow<NetworkState>,
    private val executionAllowed: StateFlow<Boolean>,
    private val thermalThrottle: StateFlow<Boolean>,
    private val platform: ControllerPlatform,
    private val scope: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val clock: () -> Long = System::currentTimeMillis,
    private val timing: Timing = Timing(),
) : ShuntController {

    data class Timing(
        val pollMs: Long = 300,
        /** Progress is written to the store every this many polls (~3 s). */
        val persistEveryPolls: Int = 10,
        /** Engines may notice a dead socket before the connectivity callback; give the callback this long. */
        val networkFailureGraceMs: Long = 1_500,
        val flushTimeoutMs: Long = 2_000,
        /** How often a finished torrent that a player still streams is checked for the stream having ended. */
        val streamPollMs: Long = 3_000,
    )

    private val router = EngineRouter(engines)
    private val mutex = Mutex()
    private val byId = HashMap<String, DownloadTask>()
    private val loaded = HashSet<String>()
    private val opChains = ConcurrentHashMap<String, Job>()
    private val pipelines = ConcurrentHashMap<String, Job>()
    private val postProgress = ConcurrentHashMap<String, TransferSnapshot>()
    /** Where post-processing moved a payload, recorded before the pipeline can be cancelled by [remove]. */
    private val relocations = ConcurrentHashMap<String, FinalLocation>()
    /**
     * Finished torrents whose unload and publish wait for a player to stop streaming them, with the time they
     * finished. They are shown as COMPLETED (see [publishLocked]) while their rows stay POSTPROCESSING.
     */
    private val awaitingStreams = ConcurrentHashMap<String, Long>()
    private val streaming = MutableStateFlow(0)
    /** Tasks with an [refreshLink] in flight (count per task); the queue leaves them alone meanwhile. */
    private val refreshing = HashMap<String, Int>()
    /** Bumped on every engine start / pause of a task so that late failures of an older run can be told apart. */
    private val runs = HashMap<String, Long>()
    private var runCounter = 0L
    private val ready = CompletableDeferred<Unit>()

    private val _restored = MutableStateFlow(false)
    /** True once persisted tasks are loaded; before that [activity] does not reflect real work. */
    val restored: StateFlow<Boolean> = _restored.asStateFlow()

    private val _tasks = MutableStateFlow<List<DownloadTask>>(emptyList())
    override val tasks: StateFlow<List<DownloadTask>> = _tasks.asStateFlow()

    private val _snapshots = MutableStateFlow<Map<String, TransferSnapshot>>(emptyMap())
    override val snapshots: StateFlow<Map<String, TransferSnapshot>> = _snapshots.asStateFlow()

    val activity: StateFlow<TransferActivity> =
        combine(_tasks, _snapshots, streaming) { list, snaps, streams -> TransferActivity.of(list, snaps, streams) }
            .stateIn(scope, SharingStarted.Eagerly, TransferActivity())

    /**
     * Subscribes to engine events, pushes the initial [EngineConfig], then (after [prerequisites], e.g. the
     * settings having been read) restores persisted tasks and starts reacting to policy changes.
     */
    fun start(prerequisites: suspend () -> Unit = {}) {
        pushConfig(engineConfig(settings.value, thermalThrottle.value))
        for (engine in engines) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                engine.events.collect { event ->
                    try {
                        onEvent(event)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        platform.reportError("event ${event::class.simpleName}", e)
                    }
                }
            }
        }
        scope.launch {
            combine(settings, thermalThrottle) { s, hot -> engineConfig(s, hot) }
                .distinctUntilChanged()
                .collect { pushConfig(it) }
        }
        scope.launch {
            prerequisites()
            restore()
            combine(
                settings.map { it.maxConcurrentTasks to it.pauseOnMetered }.distinctUntilChanged(),
                network,
                executionAllowed,
            ) { _, _, _ -> }.collect { schedule() }
        }
        scope.launch {
            _tasks.map { list -> list.any { it.status.isTransferring } }
                .distinctUntilChanged()
                .collectLatest { transferring -> if (transferring) pollLoop() else _snapshots.value = emptyMap() }
        }
    }

    /** fsync every engine, bounded by [Timing.flushTimeoutMs]. */
    suspend fun flushAll() {
        coroutineScope {
            engines.map { engine ->
                async {
                    withTimeoutOrNull(timing.flushTimeoutMs) {
                        try {
                            engine.flush()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            platform.reportError("flush", e)
                        }
                    }
                }
            }.awaitAll()
        }
    }

    // region ShuntController

    override suspend fun probe(intake: IntakeRequest): ProbeResult {
        val raw = intake.request.url.trim()
        val url = when {
            raw.startsWith("content://", ignoreCase = true) -> platform.importContent(raw)
            raw.startsWith("file://", ignoreCase = true) -> raw.removePrefix("file://").let { java.net.URLDecoder.decode(it, "UTF-8") }
            else -> raw
        }
        val request = applyUserAgent(intake.request.copy(url = url))
        val engine = router.forUrl(url) ?: throw ShuntException(ErrorCode.UNSUPPORTED, platform.messages.unsupportedLink(url))
        val result = try {
            engine.probe(request)
        } catch (e: ShuntException) {
            throw e
        } catch (e: CancellationException) {
            throw e
        } catch (e: IOException) {
            throw ShuntException(ErrorCode.NETWORK, e.message ?: e.javaClass.simpleName, e)
        } catch (e: Exception) {
            throw ShuntException(ErrorCode.UNKNOWN, e.message ?: e.javaClass.simpleName, e)
        }
        // A torrent's name is the root its engine writes; a browser's "x.torrent" suggestion names the metadata file.
        if (result.kind == TaskKind.TORRENT) return result
        return result.copy(fileName = chooseName(result.fileName, intake.suggestedFileName))
    }

    override suspend fun enqueue(spec: NewTaskSpec): String {
        ready.await()
        val probe = spec.probe
        val kind = probe.kind
        if (router.forKind(kind, probe.request.url) == null) {
            throw ShuntException(ErrorCode.UNSUPPORTED, platform.messages.noEngine(kind))
        }
        val expected = spec.expectedChecksum?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            Checksums.parse(raw)?.toString() ?: throw ShuntException(ErrorCode.UNSUPPORTED, platform.messages.invalidChecksum(raw))
        }
        val torrent = kind == TaskKind.TORRENT
        // The torrent engine writes the torrent's own root name, so that name cannot be chosen or cleaned up here.
        var name = if (torrent) {
            TaskTransitions.torrentRoot(probe.fileName) ?: Links.sanitizeFileName(probe.fileName)
        } else {
            Links.sanitizeFileName(spec.fileName.ifBlank { probe.fileName })
        }
        if (kind.isStream) name = FileNames.withExtension(name, "mp4")
        val requested = spec.directory.trim().trimEnd('/')
        val base = withContext(io) {
            if (requested.isNotEmpty() && platform.isWritableDirectory(requested)) requested
            else directoryFor(name).also { platform.isWritableDirectory(it) }
        }
        val id = UUID.randomUUID().toString()
        return mutex.withLock {
            var directory = base
            val finalName = if (torrent) {
                // A same-named root that exists or is reserved would be written into and deleted with this one:
                // give the torrent a wrapper folder of its own instead (see wrapperOf).
                if (isTaken(base, name)) directory = "$base/" + FileNames.dedupeFolder(name) { isTaken(base, it) }
                name
            } else {
                FileNames.dedupe(name) { isTaken(base, it) }
            }
            val task = DownloadTask(
                id = id,
                kind = kind,
                request = applyUserAgent(probe.request),
                pageUrl = spec.pageUrl,
                fileName = finalName,
                directory = directory,
                totalBytes = probe.totalBytes,
                downloadedBytes = 0,
                status = if (spec.startNow) TaskStatus.QUEUED else TaskStatus.PAUSED,
                resumable = probe.resumable,
                connections = spec.connections.coerceIn(1, 32),
                wifiOnly = spec.wifiOnly,
                mimeType = probe.mimeType,
                etag = probe.etag,
                lastModified = probe.lastModified,
                expectedChecksum = expected,
                variantId = spec.variantId,
                selectedFiles = spec.selectedFiles,
                sequential = spec.sequential,
                createdAt = clock(),
                queueOrder = (byId.values.maxOfOrNull { it.queueOrder } ?: 0L) + 1,
            )
            byId[id] = task
            publishLocked()
            persist("enqueue") { store.upsert(task) }
            scheduleLocked()
            id
        }
    }

    override fun pause(id: String) = launchWhenReady("pause") {
        mutex.withLock {
            val task = byId[id] ?: return@withLock
            pauseLocked(task)?.let { persist("pause") { store.upsert(it) } }
            publishLocked()
            scheduleLocked()
        }
    }

    override fun resume(id: String) = launchWhenReady("resume") {
        mutex.withLock {
            val task = byId[id] ?: return@withLock
            resumeLocked(task)?.let { persist("resume") { store.upsert(it) } }
            publishLocked()
            scheduleLocked()
        }
    }

    override fun pauseAll() = launchWhenReady("pauseAll") {
        mutex.withLock {
            val changed = byId.values.sortedWith(QueuePolicy.order).mapNotNull { pauseLocked(it) }
            publishLocked()
            persist("pauseAll") { store.upsertAll(changed) }
        }
    }

    override fun resumeAll() = launchWhenReady("resumeAll") {
        mutex.withLock {
            val changed = byId.values.sortedWith(QueuePolicy.order)
                .filter(TaskTransitions::resumableByResumeAll)
                .mapNotNull { resumeLocked(it) }
            publishLocked()
            persist("resumeAll") { store.upsertAll(changed) }
            scheduleLocked()
        }
    }

    override fun remove(id: String, deleteFiles: Boolean) = launchWhenReady("remove") {
        val removal = mutex.withLock {
            val task = byId.remove(id) ?: return@withLock null
            loaded -= id
            runs -= id
            postProgress.remove(id)
            publishLocked()
            persist("remove") { store.delete(id) }
            val pipeline = pipelines[id]
            val engine = router.forTask(task)
            val spec = specFor(task, seed = false)
            val wrapper = wrapperOf(task)?.takeIf { folder -> byId.values.none { it.isInside(folder) } }
            val job = enqueueOp(id) {
                pipeline?.cancelAndJoin()
                val payload = relocations.remove(id)?.let { task.copy(directory = it.directory, fileName = it.fileName) } ?: task
                attempt("engine remove") { engine?.remove(spec, deleteFiles) }
                if (deleteFiles) attempt("delete payload") { platform.deletePayload(payload) }
                if (wrapper != null) attempt("remove wrapper") { platform.removeIfEmpty(wrapper) }
                attempt("cleanup") { platform.cleanupTask(task) }
            }
            scheduleLocked()
            job
        }
        removal?.join()
    }

    override suspend fun refreshLink(id: String, newRequest: RequestContext): RefreshOutcome {
        ready.await()
        val request = applyUserAgent(newRequest)
        val outcome = CompletableDeferred<RefreshOutcome>()
        // The engine must not (re)start this task with the old request while updateRequest is in flight, so the
        // task is parked: paused if it was transferring (freeing its slot) and skipped by the queue until done.
        val interrupted = mutex.withLock {
            val task = byId[id] ?: throw ShuntException(ErrorCode.UNKNOWN, platform.messages.taskNotFound())
            val engine = router.forTask(task) ?: throw ShuntException(ErrorCode.UNSUPPORTED, platform.messages.noEngine(task.kind))
            val interrupted = task.id in loaded || task.status == TaskStatus.RUNNING
            if (interrupted) pauseLocked(task)?.let { persist("refresh pause") { store.upsert(it) } }
            refreshing.merge(id, 1, Int::plus)
            publishLocked()
            scheduleLocked()
            val spec = specFor(byId.getValue(id), seed = false)
            enqueueOp(id) {
                try {
                    outcome.complete(engine.updateRequest(spec, request))
                } catch (e: CancellationException) {
                    outcome.cancel(e)
                    throw e
                } catch (e: Throwable) {
                    outcome.completeExceptionally(e)
                }
            }
            interrupted
        }
        var result: RefreshOutcome? = null
        try {
            result = try {
                outcome.await()
            } catch (e: ShuntException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw ShuntException(if (e is IOException) ErrorCode.NETWORK else ErrorCode.UNKNOWN, e.message ?: e.javaClass.simpleName, e)
            }
            return result
        } finally {
            withContext(NonCancellable) {
                mutex.withLock { endRefreshLocked(id, request, result, interrupted) }
            }
        }
    }

    private suspend fun endRefreshLocked(id: String, request: RequestContext, result: RefreshOutcome?, interrupted: Boolean) {
        refreshing.computeIfPresent(id) { _, n -> (n - 1).takeIf { it > 0 } }
        val current = byId[id]
        val next = when {
            current == null -> null
            result is RefreshOutcome.Accepted -> {
                val resumes = current.status.canResume || current.status == TaskStatus.QUEUED || current.status == TaskStatus.WAITING_NETWORK
                current.copy(
                    request = request,
                    status = if (resumes) TaskStatus.QUEUED else current.status,
                    errorCode = if (resumes) null else current.errorCode,
                    errorMessage = if (resumes) null else current.errorMessage,
                )
            }
            // Refused or failed: a transfer this call interrupted goes back into the queue with its old request.
            interrupted && current.status == TaskStatus.PAUSED -> current.copy(status = TaskStatus.QUEUED)
            else -> null
        }
        if (next != null) {
            byId[id] = next
            publishLocked()
            persist("refresh") { store.upsert(next) }
        }
        scheduleLocked()
    }

    override fun streamUrl(id: String, fileIndex: Int): String? {
        val task = _tasks.value.firstOrNull { it.id == id } ?: return null
        if (task.kind != TaskKind.TORRENT) return null
        return (router.forTask(task) as? TorrentExtras)?.streamUrl(id, fileIndex)
    }

    override suspend fun peers(id: String): List<PeerInfo> {
        val task = _tasks.value.firstOrNull { it.id == id } ?: return emptyList()
        if (task.kind != TaskKind.TORRENT) return emptyList()
        return (router.forTask(task) as? TorrentExtras)?.peers(id).orEmpty()
    }

    override fun directoryFor(fileName: String): String {
        val current = settings.value
        val root = platform.downloadRoot(current).trimEnd('/')
        return if (current.categorize) "$root/${Links.categoryOf(fileName)}" else root
    }

    // endregion

    // region queue

    private suspend fun restore() {
        val stored = try {
            store.loadAll()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            platform.reportError("restore", e)
            null
        }
        val finished = withContext(io) { stored.orEmpty().filter(::finishedBeforeRestart).mapTo(HashSet()) { it.id } }
        val referenced = HashSet<String>()
        val finishing = mutex.withLock {
            val changed = ArrayList<DownloadTask>()
            val resumed = ArrayList<Job>()
            for (task in stored.orEmpty()) {
                val fixed = when {
                    task.id in finished -> task.copy(status = TaskStatus.POSTPROCESSING, errorCode = null, errorMessage = null)
                    task.status == TaskStatus.RUNNING || task.status == TaskStatus.POSTPROCESSING -> task.copy(status = TaskStatus.QUEUED)
                    else -> task
                }
                if (fixed !== task) changed += fixed
                byId[fixed.id] = fixed
                referenced += fixed.request.url
                if (task.id in finished) {
                    resumed += pipelineLocked(fixed, EngineEvent.Completed(fixed.id, listOf(fixed.finalPath), fixed.totalBytes), restored = true)
                }
            }
            persist("restore") { store.upsertAll(changed) }
            publishLocked()
            resumed
        }
        finishing.forEach { it.start() }
        ready.complete(Unit)
        _restored.value = true
        // Without the rows we cannot tell which imported torrents are still referenced.
        if (stored != null) attempt("prune imports") { platform.pruneImports(referenced) }
    }

    /**
     * Whether [task] was interrupted with its payload already complete on disk. Restarting the engine would then
     * download it again from zero (engines drop their resume state once done, and a single-use link fails), so
     * the completion pipeline is re-run instead. File names are reserved per task at enqueue, so an existing final
     * path without a partial file is this task's payload; torrents only count once they reported completion.
     */
    private fun finishedBeforeRestart(task: DownloadTask): Boolean {
        val interrupted = when (task.status) {
            TaskStatus.RUNNING, TaskStatus.POSTPROCESSING -> true
            TaskStatus.QUEUED, TaskStatus.WAITING_NETWORK -> task.downloadedBytes > 0
            else -> false
        }
        if (!interrupted || task.completedAt != null || task.fileName.isBlank()) return false
        val path = task.finalPath
        return when {
            task.kind == TaskKind.TORRENT -> task.status == TaskStatus.POSTPROCESSING && platform.exists(path)
            !platform.isFile(path) || platform.exists("$path.shunt.part") -> false
            // The remuxer renames its output into place only once complete.
            task.kind.isStream -> true
            else -> task.totalBytes <= 0 || platform.sizeOf(path) == task.totalBytes
        }
    }

    private suspend fun schedule() = mutex.withLock { scheduleLocked() }

    private suspend fun scheduleLocked() {
        val current = settings.value
        val plan = QueuePolicy.plan(
            QueueInput(
                tasks = if (refreshing.isEmpty()) byId.values else byId.values.filter { it.id !in refreshing },
                maxConcurrent = current.maxConcurrentTasks,
                network = network.value,
                pauseOnMetered = current.pauseOnMetered,
                executionAllowed = executionAllowed.value,
                loaded = loaded.toSet(),
                spaceShortfall = ::spaceShortfall,
            ),
        )
        if (plan.isEmpty()) return
        val changed = plan.mapNotNull(::applyLocked)
        publishLocked()
        persist("schedule") { store.upsertAll(changed) }
    }

    private fun applyLocked(transition: Transition): DownloadTask? {
        val task = byId[transition.taskId] ?: return null
        var next = task.copy(status = transition.to)
        when (transition.op) {
            EngineOp.START -> {
                next = next.copy(errorCode = null, errorMessage = null)
                startLocked(next, seed = seedsAfterDownload(next))
            }
            EngineOp.START_SEEDING -> startLocked(next, seed = true)
            EngineOp.PAUSE -> {
                next = withLiveProgress(next)
                pauseEngineLocked(next)
            }
            EngineOp.NONE -> Unit
        }
        if (transition.to == TaskStatus.FAILED) {
            next = next.copy(errorCode = transition.errorCode, errorMessage = transition.message)
        }
        byId[next.id] = next
        return next
    }

    private fun pauseLocked(task: DownloadTask): DownloadTask? {
        if (TaskTransitions.pauseTarget(task) == null) return null
        if (task.id in loaded || task.status == TaskStatus.RUNNING || task.status == TaskStatus.SEEDING) pauseEngineLocked(task)
        val next = withLiveProgress(task).copy(status = TaskStatus.PAUSED)
        byId[next.id] = next
        return next
    }

    private fun resumeLocked(task: DownloadTask): DownloadTask? {
        val target = TaskTransitions.resumeTarget(task) ?: return null
        var next = task.copy(status = target, errorCode = null, errorMessage = null)
        if (TaskTransitions.restartsFromScratch(task)) {
            next = next.copy(downloadedBytes = 0, actualChecksum = null)
            val engine = router.forTask(task)
            val spec = specFor(task, seed = false)
            enqueueOp(task.id) { engine?.remove(spec, true) }
        }
        byId[next.id] = next
        return next
    }

    private fun startLocked(task: DownloadTask, seed: Boolean) {
        loaded += task.id
        val run = newRunLocked(task.id)
        val engine = router.forTask(task)
        val spec = specFor(task, seed)
        enqueueOp(task.id) {
            try {
                if (engine == null) throw ShuntException(ErrorCode.UNSUPPORTED, platform.messages.noEngine(task.kind))
                engine.start(spec)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                onStartFailed(task.id, run, e)
            }
        }
    }

    private fun pauseEngineLocked(task: DownloadTask) {
        loaded -= task.id
        newRunLocked(task.id)
        val engine = router.forTask(task) ?: return
        enqueueOp(task.id) { engine.pause(task.id) }
    }

    private fun newRunLocked(id: String): Long = (++runCounter).also { runs[id] = it }

    private suspend fun onStartFailed(id: String, run: Long, error: Throwable) {
        mutex.withLock {
            // A pause or a newer start was decided after this one; that run owns the task now.
            if (runs[id] != run) return
            loaded -= id
            val task = byId[id] ?: return
            if (task.status != TaskStatus.RUNNING && task.status != TaskStatus.SEEDING) return
            val next = task.copy(status = TaskStatus.FAILED, errorCode = errorCodeOf(error), errorMessage = messageOf(error))
            byId[id] = next
            publishLocked()
            persist("start failed") { store.upsert(next) }
            scheduleLocked()
        }
    }

    /** Runs [op] after every operation previously enqueued for the same task. Call with [mutex] held. */
    private fun enqueueOp(id: String, op: suspend () -> Unit): Job {
        val previous = opChains[id]
        val job = scope.launch(start = CoroutineStart.LAZY) {
            previous?.join()
            try {
                op()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                platform.reportError("engine op $id", e)
            }
        }
        opChains[id] = job
        job.invokeOnCompletion { opChains.remove(id, job) }
        job.start()
        return job
    }

    private fun spaceShortfall(task: DownloadTask): String? {
        if (task.totalBytes <= 0 || task.selectedFiles != null) return null
        val needed = task.totalBytes - task.downloadedBytes
        if (needed <= 0) return null
        val free = platform.freeBytes(task.directory)
        if (free < 0 || free >= needed + SPACE_RESERVE) return null
        return platform.messages.diskFull(needed, free)
    }

    // endregion

    // region events

    private suspend fun onEvent(event: EngineEvent) {
        ready.await()
        when (event) {
            is EngineEvent.Completed -> onCompleted(event)
            is EngineEvent.Failed ->
                if (event.code == ErrorCode.NETWORK) {
                    val run = mutex.withLock { runs[event.taskId] }
                    scope.launch {
                        delay(timing.networkFailureGraceMs)
                        onFailed(event, run)
                    }
                } else {
                    onFailed(event, expectedRun = null)
                }
            is EngineEvent.NeedsRefresh -> mutex.withLock {
                val task = byId[event.taskId] ?: return
                val next = TaskTransitions.onNeedsRefresh(withLiveProgress(task), platform.messages.linkExpired(event.httpStatus)) ?: return
                pauseEngineLocked(task)
                byId[next.id] = next
                publishLocked()
                persist("needs refresh") { store.upsert(next) }
                scheduleLocked()
            }
            is EngineEvent.MetadataChanged -> mutex.withLock {
                val task = byId[event.taskId] ?: return
                val next = TaskTransitions.onMetadata(task, event.totalBytes, event.fileName) ?: return
                byId[next.id] = next
                publishLocked()
                persist("metadata") { store.upsert(next) }
            }
        }
    }

    /** [expectedRun]: when set, the failure is dropped if the task was paused or restarted since it was reported. */
    private suspend fun onFailed(event: EngineEvent.Failed, expectedRun: Long?) {
        mutex.withLock {
            if (expectedRun != null && runs[event.taskId] != expectedRun) return
            val task = byId[event.taskId] ?: return
            val allows = QueuePolicy.networkAllows(task, network.value, settings.value.pauseOnMetered)
            val next = TaskTransitions.onFailed(withLiveProgress(task), event.code, event.message, allows) ?: return
            loaded -= task.id
            byId[next.id] = next
            publishLocked()
            persist("failed") { store.upsert(next) }
            scheduleLocked()
        }
    }

    private suspend fun onCompleted(event: EngineEvent.Completed) {
        val job = mutex.withLock {
            val task = byId[event.taskId] ?: return
            if (!TaskTransitions.acceptsCompletion(task)) return
            if (task.kind != TaskKind.TORRENT) loaded -= task.id
            val next = task.copy(
                status = TaskStatus.POSTPROCESSING,
                totalBytes = if (event.totalBytes > 0) event.totalBytes else task.totalBytes,
                downloadedBytes = if (event.totalBytes > 0) event.totalBytes else task.downloadedBytes,
                errorCode = null,
                errorMessage = null,
            )
            byId[next.id] = next
            publishLocked()
            persist("completed") { store.upsert(next) }
            scheduleLocked()
            pipelineLocked(next, event, restored = false)
        }
        job.start()
    }

    /**
     * Creates the post-processing job of [task]; the caller starts it after releasing the lock. Registered under
     * the lock so that a concurrent remove() always sees (and cancels) it.
     */
    private fun pipelineLocked(task: DownloadTask, event: EngineEvent.Completed, restored: Boolean): Job {
        val job = scope.launch(start = CoroutineStart.LAZY) { finish(task, event, restored) }
        pipelines[task.id] = job
        job.invokeOnCompletion { pipelines.remove(task.id, job) }
        return job
    }

    /**
     * Remux → checksum → seed or publish → COMPLETED / SEEDING. [restored]: re-run after a restart for a payload
     * that was already complete on disk (a stream's output already remuxed, a file possibly already published).
     */
    private suspend fun finish(initial: DownloadTask, event: EngineEvent.Completed, restored: Boolean) {
        val id = initial.id
        try {
            val notes = ArrayList<String>()
            val extras = ArrayList<String>()
            val path: String
            if (initial.kind.isStream && restored) {
                path = initial.finalPath
            } else if (initial.kind.isStream) {
                val outcome = platform.remux(initial, event.artifacts, event.container, namesFor(id, initial.directory)) { done, total ->
                    reportPostProgress(id, done, total)
                }
                path = outcome.path
                extras += outcome.extraFiles
                outcome.note?.let(notes::add)
            } else if (initial.kind == TaskKind.TORRENT) {
                // The engine reports its save directory, which is the category folder shared with other tasks.
                // The payload is the torrent's own root inside it; never treat the shared folder as the payload.
                path = initial.finalPath
            } else {
                path = event.artifacts.firstOrNull() ?: initial.finalPath
            }
            val task = updateLocation(id, relocated(initial, path)) ?: return

            val expected = Checksums.parse(task.expectedChecksum)
            var actual = if (task.kind.isStream) null else Checksums.normalizeSha256(event.sha256)
            if (expected != null) {
                val file = File(path)
                if (file.isFile) {
                    val hex = if (expected.algorithm == ChecksumAlgorithm.SHA256 && actual != null) {
                        actual.substringAfter(':')
                    } else {
                        withContext(io) { Checksums.compute(file, expected.algorithm) { done, total -> reportPostProgress(id, done, total) } }
                    }
                    val computed = "${expected.algorithm.label}:$hex"
                    if (!expected.matches(hex)) {
                        failChecksum(id, expected.toString(), computed)
                        return
                    }
                    if (actual == null) actual = computed
                }
            }

            val seed = seedsAfterDownload(task)
            var finishedAt: Long? = null
            if (task.kind == TaskKind.TORRENT) {
                if (!seed) finishedAt = awaitStreamsEnd(task)
                val op = mutex.withLock {
                    if (byId[id] == null) return
                    if (seed) {
                        startLocked(task, seed = true)
                        null
                    } else {
                        pauseEngineLocked(task)
                        opChains[id]
                    }
                }
                op?.join()
            }

            val location = if (seed || (task.kind == TaskKind.TORRENT && !platform.exists(path))) {
                FinalLocation(task.directory, task.fileName)
            } else {
                platform.finalizeLocation(
                    task,
                    path,
                    extras,
                    onProgress = { done, total -> reportPostProgress(id, done, total) },
                    onMoved = { recordMove(id, it) },
                )
            }
            val wrapper = wrapperOf(task)
            if (wrapper != null && location.directory.trimEnd('/') != wrapper) attempt("remove wrapper") { platform.removeIfEmpty(wrapper) }
            location.note?.let(notes::add)
            val finalPath = "${location.directory}/${location.fileName}"
            val size = if (task.kind == TaskKind.TORRENT && event.totalBytes > 0) event.totalBytes else withContext(io) { platform.sizeOf(finalPath) }
            val final = mutex.withLock {
                val current = byId[id] ?: return
                val next = current.copy(
                    status = TaskTransitions.completedStatus(current, seed),
                    directory = location.directory,
                    fileName = location.fileName,
                    totalBytes = if (size > 0) size else current.totalBytes,
                    downloadedBytes = if (size > 0) size else current.downloadedBytes,
                    completedAt = finishedAt ?: clock(),
                    actualChecksum = actual ?: current.actualChecksum,
                    errorCode = null,
                    errorMessage = notes.joinToString("\n").ifEmpty { null },
                )
                byId[id] = next
                postProgress.remove(id)
                relocations.remove(id)
                publishLocked()
                persist("finish") { store.upsert(next) }
                scheduleLocked()
                next
            }
            attempt("completion notice") { platform.onCompleted(final) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            platform.reportError("post-processing $id", e)
            mutex.withLock {
                val current = byId[id] ?: return
                val moved = relocations.remove(id)
                val next = current.copy(
                    status = TaskStatus.FAILED,
                    directory = moved?.directory ?: current.directory,
                    fileName = moved?.fileName ?: current.fileName,
                    errorCode = errorCodeOf(e, ErrorCode.IO),
                    errorMessage = messageOf(e),
                )
                byId[id] = next
                publishLocked()
                persist("finish failed") { store.upsert(next) }
                scheduleLocked()
            }
        } finally {
            postProgress.remove(id)
        }
    }

    private fun relocated(task: DownloadTask, path: String): DownloadTask {
        if (path == task.finalPath) return task
        if (task.kind == TaskKind.TORRENT && path.trimEnd('/') == task.directory.trimEnd('/')) return task
        val file = File(path)
        return task.copy(directory = file.parent ?: task.directory, fileName = file.name)
    }

    private suspend fun updateLocation(id: String, located: DownloadTask): DownloadTask? {
        mutex.withLock {
            val current = byId[id] ?: return null
            if (current.directory == located.directory && current.fileName == located.fileName) return current
            val next = current.copy(directory = located.directory, fileName = located.fileName)
            byId[id] = next
            publishLocked()
            persist("relocate") { store.upsert(next) }
            return next
        }
    }

    /**
     * Makes a moved payload's new location durable. The platform awaits this before deleting the old copy, so a
     * crash in between leaves a row that points at a file that exists. A task removed meanwhile is not written
     * back; [remove] finds the location in [relocations].
     */
    private suspend fun recordMove(id: String, moved: FinalLocation) {
        relocations[id] = moved
        withContext(NonCancellable) {
            mutex.withLock {
                val current = byId[id] ?: return@withLock
                if (current.directory == moved.directory && current.fileName == moved.fileName) return@withLock
                val next = current.copy(directory = moved.directory, fileName = moved.fileName)
                byId[id] = next
                publishLocked()
                persist("moved") { store.upsert(next) }
            }
        }
    }

    /**
     * Unloading and publishing a finished torrent that will not seed would cut off a player still reading it
     * through the stream server. While it streams, the task stays loaded and shows as COMPLETED; its row stays
     * POSTPROCESSING, so a restart in the meantime finishes the job. Cancelled by [remove] through the pipeline.
     * Returns when the torrent finished, or null when nothing was streaming.
     */
    private suspend fun awaitStreamsEnd(task: DownloadTask): Long? {
        val extras = router.forTask(task) as? TorrentExtras ?: return null
        if (!extras.hasActiveStreams(task.id)) return null
        val since = clock()
        mutex.withLock {
            if (byId[task.id] == null) return null
            awaitingStreams[task.id] = since
            streaming.value = awaitingStreams.size
            publishLocked()
        }
        try {
            do delay(timing.streamPollMs) while (extras.hasActiveStreams(task.id))
        } finally {
            withContext(NonCancellable) {
                mutex.withLock {
                    awaitingStreams.remove(task.id)
                    streaming.value = awaitingStreams.size
                    publishLocked()
                }
            }
        }
        return since
    }

    /** Post-processing picks names under the same rules as [enqueue]; see [PayloadNames]. */
    private fun namesFor(id: String, directory: String) = object : PayloadNames {
        override suspend fun free(desired: String, own: Set<String>): String =
            mutex.withLock { freeNameLocked(id, directory, desired, own) }

        override suspend fun claim(desired: String, own: Set<String>): String = mutex.withLock {
            val name = freeNameLocked(id, directory, desired, own)
            val current = byId[id]
            if (current != null && (current.directory != directory || current.fileName != name)) {
                val next = current.copy(directory = directory, fileName = name)
                byId[id] = next
                publishLocked()
                persist("claim name") { store.upsert(next) }
            }
            name
        }
    }

    private fun freeNameLocked(id: String, directory: String, desired: String, own: Set<String>): String {
        val current = byId[id]
        if (current != null && current.directory == directory && current.fileName == desired) return desired
        return FileNames.dedupe(desired) { name -> "${directory.trimEnd('/')}/$name" !in own && isTaken(directory, name, exceptId = id) }
    }

    private suspend fun failChecksum(id: String, expected: String, actual: String) {
        mutex.withLock { failChecksumLocked(id, expected, actual) }
    }

    private suspend fun failChecksumLocked(id: String, expected: String, actual: String) {
        val current = byId[id] ?: return
        val next = current.copy(
            status = TaskStatus.FAILED,
            errorCode = ErrorCode.CHECKSUM_MISMATCH,
            errorMessage = platform.messages.checksumMismatch(expected, actual),
            actualChecksum = actual,
        )
        byId[id] = next
        postProgress.remove(id)
        publishLocked()
        persist("checksum") { store.upsert(next) }
        scheduleLocked()
    }

    private fun reportPostProgress(id: String, done: Long, total: Long) {
        postProgress[id] = TransferSnapshot(taskId = id, downloadedBytes = done, totalBytes = total, speedBps = 0)
    }

    // endregion

    // region telemetry

    private suspend fun pollLoop() {
        var polls = 0
        while (true) {
            val known = _tasks.value.mapTo(HashSet()) { it.id }
            val map = HashMap<String, TransferSnapshot>()
            for (engine in engines) {
                val reported = try {
                    engine.snapshots()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    emptyList()
                }
                for (snapshot in reported) if (snapshot.taskId in known) map[snapshot.taskId] = snapshot
            }
            for ((id, snapshot) in postProgress) if (id in known) map[id] = snapshot
            _snapshots.value = Collections.unmodifiableMap(map)
            if (++polls % timing.persistEveryPolls == 0) persistProgress(map)
            delay(timing.pollMs)
        }
    }

    private suspend fun persistProgress(map: Map<String, TransferSnapshot>) {
        mutex.withLock { persistProgressLocked(map) }
    }

    private suspend fun persistProgressLocked(map: Map<String, TransferSnapshot>) {
        val changed = ArrayList<DownloadTask>()
        for ((id, snapshot) in map) {
            val task = byId[id] ?: continue
            // POSTPROCESSING snapshots count remux / hash / copy progress, not downloaded bytes.
            if (!task.status.isTransferring || task.status == TaskStatus.POSTPROCESSING) continue
            val total = if (snapshot.totalBytes > 0) snapshot.totalBytes else task.totalBytes
            if (snapshot.downloadedBytes == task.downloadedBytes && total == task.totalBytes) continue
            val next = task.copy(downloadedBytes = snapshot.downloadedBytes, totalBytes = total)
            byId[id] = next
            changed += next
        }
        if (changed.isEmpty()) return
        publishLocked()
        persist("progress") { for (task in changed) store.updateProgress(task.id, task.downloadedBytes, task.totalBytes) }
    }

    // endregion

    // region helpers

    private fun publishLocked() {
        val list = byId.values.sortedWith(QueuePolicy.order)
        _tasks.value = if (awaitingStreams.isEmpty()) {
            list
        } else {
            list.map { task -> awaitingStreams[task.id]?.let { at -> task.copy(status = TaskStatus.COMPLETED, completedAt = at) } ?: task }
        }
    }

    private fun withLiveProgress(task: DownloadTask): DownloadTask {
        val snapshot = _snapshots.value[task.id] ?: return task
        if (task.status == TaskStatus.POSTPROCESSING) return task
        return task.copy(
            downloadedBytes = snapshot.downloadedBytes,
            totalBytes = if (snapshot.totalBytes > 0) snapshot.totalBytes else task.totalBytes,
        )
    }

    /**
     * Whether `directory/name` is in use: by a file or partial download on disk, as another task's payload, or as
     * (or above) another task's directory, such as a torrent's wrapper folder.
     */
    private fun isTaken(directory: String, name: String, exceptId: String? = null): Boolean {
        val path = "${directory.trimEnd('/')}/$name"
        if (platform.exists(path) || platform.exists("$path.shunt.part")) return true
        return byId.values.any { other ->
            other.id != exceptId && ("${other.directory.trimEnd('/')}/${other.fileName}".equals(path, ignoreCase = true) || other.isInside(path))
        }
    }

    private fun DownloadTask.isInside(folder: String): Boolean {
        val dir = directory.trimEnd('/')
        return dir.equals(folder, ignoreCase = true) || dir.startsWith("$folder/", ignoreCase = true)
    }

    /**
     * The folder [enqueue] made to keep this torrent's root apart from a same-named one, if it has one: a
     * directory named `root (n)` after the torrent's own root. Callers only ever remove it when it is empty, so a
     * user folder that happens to have that shape loses nothing.
     */
    private fun wrapperOf(task: DownloadTask): String? {
        if (task.kind != TaskKind.TORRENT) return null
        val dir = task.directory.trimEnd('/')
        return dir.takeIf { FileNames.isCounterFolder(it.substringAfterLast('/'), task.fileName) }
    }

    private fun seedsAfterDownload(task: DownloadTask): Boolean =
        task.kind == TaskKind.TORRENT && settings.value.seedAfterDownload && platform.canSeedInPlace(task)

    private fun specFor(task: DownloadTask, seed: Boolean) = EngineTaskSpec(
        taskId = task.id,
        kind = task.kind,
        request = task.request,
        outputPath = if (task.kind == TaskKind.TORRENT) task.directory else task.finalPath,
        stateDir = platform.stateDir(task.id),
        totalBytes = task.totalBytes,
        resumable = task.resumable,
        etag = task.etag,
        lastModified = task.lastModified,
        connections = task.connections,
        variantId = task.variantId,
        selectedFiles = task.selectedFiles,
        sequential = task.sequential,
        seed = seed,
    )

    private fun applyUserAgent(request: RequestContext): RequestContext {
        val agent = settings.value.userAgent
        if (agent.isBlank() || request.header("User-Agent") != null) return request
        if (!request.url.startsWith("http://", true) && !request.url.startsWith("https://", true)) return request
        return request.withHeader("User-Agent", agent)
    }

    /** The intake's own name (browser download intents) beats the probe's guess, keeping the probe's extension. */
    private fun chooseName(probed: String, suggested: String?): String {
        val wanted = suggested?.trim()?.takeIf { it.isNotEmpty() } ?: return probed
        val clean = Links.sanitizeFileName(wanted)
        val (_, suggestedExt) = FileNames.split(clean)
        val (_, probedExt) = FileNames.split(probed)
        // "Ubuntu 24.04" has no real extension even though it contains a dot.
        val suggestedHasExtension = suggestedExt.isNotEmpty() && !suggestedExt.drop(1).all { it.isDigit() }
        return if (!suggestedHasExtension && probedExt.isNotEmpty()) clean + probedExt else clean
    }

    private fun engineConfig(current: ShuntSettings, hot: Boolean) = EngineConfig(
        maxDownloadBps = current.maxDownloadKbps.toLong() * 1024,
        maxUploadBps = current.maxUploadKbps.toLong() * 1024,
        userAgent = current.userAgent,
        proxy = current.proxy,
        thermalThrottle = hot,
        torrentMaxConnections = current.torrentMaxConnections,
        torrentDht = current.torrentDht,
    )

    private fun pushConfig(config: EngineConfig) {
        for (engine in engines) {
            try {
                engine.configure(config)
            } catch (e: Exception) {
                platform.reportError("configure", e)
            }
        }
    }

    private fun launchWhenReady(what: String, block: suspend () -> Unit) {
        scope.launch {
            ready.await()
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                platform.reportError(what, e)
            }
        }
    }

    private inline fun persist(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            platform.reportError("persist $what", e)
        }
    }

    private inline fun attempt(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            platform.reportError(what, e)
        }
    }

    private fun errorCodeOf(error: Throwable, fallback: ErrorCode = ErrorCode.UNKNOWN): ErrorCode = when (error) {
        is ShuntException -> error.code
        is IOException -> ErrorCode.IO
        is SecurityException -> ErrorCode.PERMISSION
        else -> fallback
    }

    private fun messageOf(error: Throwable): String = error.message ?: error.javaClass.simpleName

    // endregion

    private companion object {
        const val SPACE_RESERVE = 16L * 1024 * 1024
    }
}
