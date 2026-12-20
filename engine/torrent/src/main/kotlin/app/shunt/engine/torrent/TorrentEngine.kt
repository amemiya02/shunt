package app.shunt.engine.torrent

import android.content.Context
import android.util.Log
import app.shunt.engine.DownloadEngine
import app.shunt.engine.EngineConfig
import app.shunt.engine.EngineEvent
import app.shunt.engine.EngineTaskSpec
import app.shunt.engine.TorrentExtras
import app.shunt.model.ErrorCode
import app.shunt.model.PeerInfo
import app.shunt.model.PieceMap
import app.shunt.model.ProbeResult
import app.shunt.model.RefreshOutcome
import app.shunt.model.RequestContext
import app.shunt.model.ShuntException
import app.shunt.model.TaskKind
import app.shunt.model.TransferSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.add_torrent_params
import org.libtorrent4j.swig.address
import org.libtorrent4j.swig.alert
import org.libtorrent4j.swig.alert_ptr_vector
import org.libtorrent4j.swig.bdecode_node
import org.libtorrent4j.swig.byte_vector
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.file_error_alert
import org.libtorrent4j.swig.file_prio_alert
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.metadata_received_alert
import org.libtorrent4j.swig.peer_info
import org.libtorrent4j.swig.peer_info_vector
import org.libtorrent4j.swig.piece_finished_alert
import org.libtorrent4j.swig.port_filter
import org.libtorrent4j.swig.resume_data_flags_t
import org.libtorrent4j.swig.save_resume_data_alert
import org.libtorrent4j.swig.save_resume_data_failed_alert
import org.libtorrent4j.swig.session
import org.libtorrent4j.swig.session_handle
import org.libtorrent4j.swig.session_params
import org.libtorrent4j.swig.session_stats_alert
import org.libtorrent4j.swig.state_update_alert
import org.libtorrent4j.swig.string_vector
import org.libtorrent4j.swig.tcp_endpoint
import org.libtorrent4j.swig.tcp_endpoint_vector
import org.libtorrent4j.swig.torrent_delete_failed_alert
import org.libtorrent4j.swig.torrent_deleted_alert
import org.libtorrent4j.swig.torrent_error_alert
import org.libtorrent4j.swig.torrent_finished_alert
import org.libtorrent4j.swig.torrent_handle
import org.libtorrent4j.swig.torrent_status
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * BitTorrent engine on libtorrent (via libtorrent4j).
 *
 * One libtorrent session is started lazily on first use and stopped shortly after the last torrent and the last
 * metadata probe are gone, so DHT and port mapping do not keep the radio awake. A torrent is loaded from [start]
 * until [pause], [remove] or a fatal error; a finished torrent that is not seeding stays loaded but paused, so it
 * can still be streamed until the controller, seeing [hasActiveStreams] turn false, pauses (unloads) it.
 * Disk I/O uses libtorrent's POSIX back end: the default memory-mapped one gets apps
 * OOM-killed and misbehaves on FUSE-backed shared storage.
 *
 * All alerts are consumed by one dedicated thread that blocks in `wait_for_alert`.
 */
class TorrentEngine internal constructor(
    cacheRoot: File,
    private val listenInterfaces: String,
    private val idleStopDelayMs: Long,
) : DownloadEngine, TorrentExtras {

    constructor(context: Context) : this(
        File(context.applicationContext.cacheDir, "torrent"),
        SessionSettings.DEFAULT_LISTEN,
        IDLE_STOP_DELAY_MS,
    )

    override val kinds: Set<TaskKind> = setOf(TaskKind.TORRENT)

    private val _events = MutableSharedFlow<EngineEvent>(extraBufferCapacity = 256)
    override val events: SharedFlow<EngineEvent> = _events.asSharedFlow()

    @Volatile private var config = EngineConfig()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cache = TorrentCache(cacheRoot)

    /** Session start/stop and the count of its users (loaded torrents plus running probes). */
    private val lifecycle = Mutex()
    @Volatile private var core: Core? = null
    private var users = 0
    private var idleStop: Job? = null

    /** Held while calling into the session from outside the lifecycle (configure) and while deleting it. */
    private val sessionGuard = Any()

    private val tasks = ConcurrentHashMap<String, TaskEntry>()
    private val byId = ConcurrentHashMap<Long, TaskEntry>()
    private val snapshotCache = ConcurrentHashMap<String, TransferSnapshot>()
    private val taskLocks = Array(32) { Mutex() }

    /**
     * Guards probe slots and every change of which libtorrent torrent belongs to whom: adding to and removing from
     * the session and registering tasks. Without it a probe and a task of one torrent could end up sharing it.
     */
    private val registry = Any()
    private val probesByKey = HashMap<String, ProbeSlot>()
    private val probesById = HashMap<Long, ProbeSlot>()

    private val deletionWaiters = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    @Volatile private var statsWaiter: CompletableDeferred<Map<String, Long>>? = null

    private val streamServer = StreamServer(::openStream)
    private val streams = StreamActivity(STREAM_GRACE_MS) { System.nanoTime() / 1_000_000 }

    override fun accepts(url: String): Boolean = TorrentSources.classify(url) != null

    // region DownloadEngine

    override suspend fun probe(request: RequestContext): ProbeResult = withContext(Dispatchers.IO) {
        val kind = TorrentSources.classify(request.url)
            ?: throw ShuntException(ErrorCode.UNSUPPORTED, "Not a magnet link or .torrent file")
        Native.ensureLoaded()
        when (kind) {
            SourceKind.MAGNET -> probeMagnet(request)
            SourceKind.LOCAL_FILE -> {
                val file = TorrentSources.localFile(request.url)
                val params = Native.loadTorrentFile(file)
                bestEffort { cache.storeMetadata(Native.hashKeys(params.getInfo_hashes()), file.readBytes()) }
                probeResult(request, params)
            }
            SourceKind.REMOTE_FILE -> {
                val params = Native.loadTorrentFile(fetchRemote(request))
                // Tasks address torrents by magnet or local path; the cached metadata resolves this magnet offline.
                probeResult(RequestContext(libtorrent.make_magnet_uri(params), request.headers), params)
            }
        }
    }

    override suspend fun start(spec: EngineTaskSpec) {
        withContext(Dispatchers.IO) {
            Native.ensureLoaded()
            lockFor(spec.taskId).withLock {
                val loaded = tasks[spec.taskId]
                if (loaded != null && !loaded.unloaded) {
                    restartLoaded(loaded, spec)
                    return@withLock
                }
                val saveDir = File(spec.outputPath)
                if (!saveDir.isDirectory && !saveDir.mkdirs()) {
                    throw ShuntException(ErrorCode.PERMISSION, "Cannot create ${saveDir.path}")
                }
                File(spec.stateDir).mkdirs()
                val params = loadParams(spec)
                val c = acquire()
                var added = false
                try {
                    addToSession(c, spec, params)
                    added = true
                } finally {
                    if (!added) withContext(NonCancellable) { release() }
                }
            }
        }
    }

    override suspend fun pause(taskId: String) {
        withContext(Dispatchers.IO) {
            lockFor(taskId).withLock {
                val entry = tasks[taskId] ?: return@withLock
                unload(entry, PAUSE_SAVE_TIMEOUT_MS)
            }
        }
    }

    override suspend fun remove(spec: EngineTaskSpec, deleteFiles: Boolean) {
        withContext(Dispatchers.IO + NonCancellable) {
            lockFor(spec.taskId).withLock { removeLocked(spec, deleteFiles) }
        }
    }

    override suspend fun updateRequest(spec: EngineTaskSpec, request: RequestContext): RefreshOutcome =
        RefreshOutcome.Accepted

    override fun snapshots(): List<TransferSnapshot> =
        snapshotCache.values.filter { snap -> tasks[snap.taskId]?.unloaded == false }

    override fun configure(config: EngineConfig) {
        synchronized(sessionGuard) {
            this.config = config
            val c = core ?: return
            applyConfig(c, config)
        }
    }

    override suspend fun flush() {
        withContext(Dispatchers.IO) {
            val pending = tasks.values.filter { !it.unloaded }.map { requestResume(it, FLUSH_FLAGS) }
            if (pending.isNotEmpty()) withTimeoutOrNull(FLUSH_TIMEOUT_MS) { pending.awaitAll() }
        }
    }

    // endregion

    // region TorrentExtras

    override fun streamUrl(taskId: String, fileIndex: Int): String? {
        val entry = tasks[taskId]?.takeIf { !it.unloaded } ?: return null
        val meta = entry.meta ?: return null
        if (!meta.isSelected(fileIndex, entry.spec.selectedFiles)) return null
        val name = meta.files[fileIndex].path.substringAfterLast('/')
        return try {
            streamServer.url(taskId, fileIndex, name)
        } catch (e: IOException) {
            Log.w(TAG, "stream server unavailable", e)
            null
        }
    }

    override fun hasActiveStreams(taskId: String): Boolean = streams.isActive(taskId)

    override suspend fun peers(taskId: String): List<PeerInfo> = withContext(Dispatchers.IO) {
        val entry = tasks[taskId]?.takeIf { !it.unloaded } ?: return@withContext emptyList()
        val vector = peer_info_vector()
        try {
            entry.handle.get_peer_info(vector)
            val notConnected = peer_info.connecting.to_int() or peer_info.handshake.to_int()
            (0 until vector.size).map { vector[it] }
                .filter { it.get_flags() and notConnected == 0 }
                .map { p ->
                    PeerInfo(
                        address = endpoint(p.remote_endpoint()),
                        client = Vectors.byte_vector2utf8(p.get_client()).trim(),
                        downBps = p.getPayload_down_speed().toLong(),
                        upBps = p.getPayload_up_speed().toLong(),
                        progress = p.getProgress(),
                    )
                }
                .sortedByDescending { it.downBps + it.upBps }
        } catch (_: RuntimeException) {
            emptyList()
        } finally {
            vector.delete()
        }
    }

    // endregion

    // region Probing

    private class ProbeSlot(val keys: Set<String>) {
        val result = CompletableDeferred<File>()
        var refs = 0
        var handle: torrent_handle? = null
        var handleId = 0L
        var dir: File? = null
    }

    private suspend fun probeMagnet(request: RequestContext): ProbeResult {
        val magnet = Native.parseMagnet(request.url)
        val keys = Native.hashKeys(magnet.getInfo_hashes())
        cache.findMetadata(keys)?.let { cached ->
            val params = runCatching { Native.loadTorrentFile(cached) }.getOrNull()
            if (params != null) return probeResult(request, params)
            cached.delete()
        }
        val c = acquire()
        var joined: ProbeSlot? = null
        try {
            val slot = joinProbe(c, magnet, keys)
            joined = slot
            val file = withTimeoutOrNull(PROBE_TIMEOUT_MS) { slot.result.await() }
                ?: throw ShuntException(ErrorCode.NETWORK, "No peer sent the torrent metadata within 90 seconds")
            return probeResult(request, Native.loadTorrentFile(file))
        } finally {
            withContext(NonCancellable) {
                joined?.let { leaveProbe(c, it) }
                release()
            }
        }
    }

    /**
     * Shares one metadata fetch between concurrent probes of a torrent. The probe handle is added in upload mode
     * with every file unwanted, into a private scratch directory, so nothing is written to disk.
     */
    private fun joinProbe(c: Core, magnet: add_torrent_params, keys: Set<String>): ProbeSlot {
        synchronized(registry) {
            keys.firstNotNullOfOrNull { probesByKey[it] }?.let {
                it.refs++
                return it
            }
            val slot = ProbeSlot(keys).also { it.refs = 1 }
            keys.forEach { probesByKey[it] = slot }
            val owner = tasks.values.firstOrNull { e -> !e.unloaded && e.keys.any { it in keys } }
            if (owner != null) {
                // A task already holds this torrent: its metadata, now or once it arrives, completes the probe.
                if (owner.meta != null) requestResume(owner, SAVE_FLAGS)
                return slot
            }
            val dir = cache.probeDir(keys.first())
            magnet.setSave_path(dir.absolutePath)
            if (magnet.getName().isNullOrEmpty()) magnet.setName(keys.first())
            magnet.setFlags(
                Native.clear(magnet.getFlags(), Native.AUTO_MANAGED, Native.PAUSED, Native.UPDATE_SUBSCRIBE)
                    .or_(Native.UPLOAD_MODE)
                    .or_(Native.DEFAULT_DONT_DOWNLOAD)
                    .or_(Native.DUPLICATE_IS_ERROR),
            )
            val ec = error_code()
            val handle = c.session.add_torrent(magnet, ec)
            if (ec.failed() || !handle.is_valid()) {
                slot.result.completeExceptionally(
                    ShuntException(ErrorCode.UNSUPPORTED, "Cannot add magnet link: ${ec.message()}"),
                )
                return slot
            }
            val id = handle.id()
            slot.handle = handle
            slot.handleId = id
            slot.dir = dir
            probesById[id] = slot
            return slot
        }
    }

    private fun leaveProbe(c: Core, slot: ProbeSlot) {
        val dir = synchronized(registry) {
            if (--slot.refs > 0) return
            slot.keys.forEach { if (probesByKey[it] === slot) probesByKey.remove(it) }
            probesById.remove(slot.handleId, slot)
            slot.handle?.let { bestEffort { c.session.remove_torrent(it, session_handle.delete_files) } }
            slot.handle = null
            slot.dir
        }
        dir?.deleteRecursively()
    }

    /**
     * A task is about to own this torrent: probes drop their own torrent and wait for the task's metadata.
     * Called with [registry] held; libtorrent handles the removal before any later add of the same torrent.
     */
    private fun detachProbes(c: Core, keys: Set<String>): List<File> =
        keys.mapNotNull { probesByKey[it] }.distinct().mapNotNull { slot ->
            val handle = slot.handle ?: return@mapNotNull null
            probesById.remove(slot.handleId, slot)
            bestEffort { c.session.remove_torrent(handle, session_handle.delete_files) }
            slot.handle = null
            slot.dir
        }

    private fun probeResult(request: RequestContext, params: add_torrent_params): ProbeResult {
        val meta = Native.metaOf(params) ?: throw ShuntException(ErrorCode.UNSUPPORTED, "Torrent has no metadata")
        return ProbeResult(
            kind = TaskKind.TORRENT,
            request = request,
            fileName = meta.rootName,
            totalBytes = meta.payloadSize,
            resumable = true,
            torrentFiles = meta.entries(),
        )
    }

    /** Downloads a remote `.torrent`, validates it and caches it by info-hash; returns the cached file. */
    private fun fetchRemote(request: RequestContext): File {
        val temp = cache.downloadTemp()
        try {
            TorrentFetcher.fetch(request, config, temp)
            val params = Native.loadTorrentFile(temp)
            return cache.storeMetadata(Native.hashKeys(params.getInfo_hashes()), temp.readBytes())
        } finally {
            temp.delete()
        }
    }

    // endregion

    // region Loading and unloading

    private fun loadParams(spec: EngineTaskSpec): add_torrent_params {
        val resume = TaskState.resumeFile(spec.stateDir)
        if (resume.isFile) {
            val params = runCatching { Native.readResume(resume.readBytes()) }.getOrNull()
            if (params != null) return params
            Log.w(TAG, "discarding unreadable resume data of ${spec.taskId}")
        }
        val url = spec.request.url
        return when (TorrentSources.classify(url)) {
            SourceKind.MAGNET -> {
                val magnet = Native.parseMagnet(url)
                val cached = cache.findMetadata(Native.hashKeys(magnet.getInfo_hashes()))
                    ?.let { runCatching { Native.loadTorrentFile(it) }.getOrNull() }
                if (cached == null) magnet else mergeMagnet(cached, magnet)
            }
            SourceKind.LOCAL_FILE -> Native.loadTorrentFile(TorrentSources.localFile(url))
            SourceKind.REMOTE_FILE -> Native.loadTorrentFile(fetchRemote(spec.request))
            null -> throw ShuntException(ErrorCode.UNSUPPORTED, "Not a magnet link or .torrent file")
        }
    }

    /** Cached metadata plus the trackers and peers only the magnet link knows. */
    private fun mergeMagnet(params: add_torrent_params, magnet: add_torrent_params): add_torrent_params {
        val known = LinkedHashSet<String>()
        listOf(params.getTrackers(), magnet.getTrackers()).forEach { v -> (0 until v.size).forEach { known += v[it] } }
        val trackers = string_vector()
        known.forEach { trackers.add(it) }
        params.setTrackers(trackers)
        val magnetPeers = magnet.getPeers()
        if (magnetPeers.size > 0) {
            val peers = tcp_endpoint_vector()
            (0 until magnetPeers.size).forEach { peers.add(magnetPeers[it]) }
            params.setPeers(peers)
        }
        return params
    }

    private fun addToSession(c: Core, spec: EngineTaskSpec, params: add_torrent_params) {
        val meta = Native.metaOf(params)
        params.setSave_path(File(spec.outputPath).absolutePath)
        var flags = Native.clear(
            params.getFlags(),
            Native.AUTO_MANAGED, Native.PAUSED, Native.UPLOAD_MODE, Native.SEED_MODE, Native.STOP_WHEN_READY,
            Native.DEFAULT_DONT_DOWNLOAD, Native.SEQUENTIAL,
        ).or_(Native.UPDATE_SUBSCRIBE).or_(Native.NEED_SAVE_RESUME).or_(Native.DUPLICATE_IS_ERROR)
        if (spec.sequential) flags = flags.or_(Native.SEQUENTIAL)
        if (meta != null) {
            val priorities = Native.byteVector(meta.priorities(spec.selectedFiles))
            params.set_file_priorities(priorities)
            priorities.delete()
        } else if (spec.selectedFiles != null) {
            flags = flags.or_(Native.DEFAULT_DONT_DOWNLOAD)
        }
        params.setFlags(flags)
        params.setMax_connections(SessionSettings.perTorrentConnections(config))
        val keys = Native.hashKeys(params.getInfo_hashes())
        val ec = error_code()
        val (entry, probeDirs) = synchronized(registry) {
            val probeDirs = detachProbes(c, keys)
            val handle = c.session.add_torrent(params, ec)
            if (ec.failed() || !handle.is_valid()) {
                probeDirs.forEach { it.deleteRecursively() }
                val reason = if (Native.isDuplicate(ec)) "this torrent is already loaded by another task" else ec.message()
                throw ShuntException(ErrorCode.UNSUPPORTED, "libtorrent rejected the torrent: $reason")
            }
            val entry = TaskEntry(spec, handle, handle.id(), keys + Native.hashKeys(handle.info_hashes()), meta)
            tasks[spec.taskId] = entry
            byId[entry.id] = entry
            entry to probeDirs
        }
        probeDirs.forEach { it.deleteRecursively() }
        val handle = entry.handle
        try {
            if (meta != null) {
                if (spec.sequential) boostEdges(entry, meta, spec)
                requestResume(entry, SAVE_FLAGS)
                if (meta.selectedBytes(spec.selectedFiles) != spec.totalBytes) emitMetadata(entry, meta)
            } else if (handle.torrent_file_ptr()?.is_valid() == true) {
                // Metadata arrived before the entry was registered, so its alert found nobody.
                onMetadata(handle)
            }
            publishCurrentStatus(entry)
        } catch (e: RuntimeException) {
            Log.w(TAG, "post-add setup of ${spec.taskId} incomplete", e)
        }
    }

    private fun restartLoaded(entry: TaskEntry, spec: EngineTaskSpec) {
        val previous = entry.spec
        entry.spec = spec
        val meta = entry.meta
        val selectionChanged = previous.selectedFiles != spec.selectedFiles
        if (meta != null && (selectionChanged || previous.sequential != spec.sequential)) {
            applySelection(entry, meta, spec)
            if (selectionChanged) {
                entry.markIncomplete()
                emitMetadata(entry, meta)
            }
        } else if (previous.sequential != spec.sequential) {
            bestEffort {
                if (spec.sequential) entry.handle.set_flags(Native.SEQUENTIAL) else entry.handle.unset_flags(Native.SEQUENTIAL)
            }
        }
        bestEffort { entry.handle.set_max_connections(SessionSettings.perTorrentConnections(config)) }
        if (entry.failed) {
            entry.failed = false
            bestEffort { entry.handle.clear_error() }
        }
        if (entry.completed && !spec.seed) {
            // Already complete and not seeding: nothing to transfer, so confirm completion again.
            val total = meta?.selectedBytes(spec.selectedFiles) ?: 0L
            emit(EngineEvent.Completed(entry.taskId, listOf(spec.outputPath), total))
        } else {
            bestEffort { entry.handle.resume() }
        }
    }

    private fun applySelection(entry: TaskEntry, meta: TorrentMeta, spec: EngineTaskSpec) {
        val priorities = Native.byteVector(meta.priorities(spec.selectedFiles))
        try {
            entry.handle.prioritize_files_ex(priorities)
            if (spec.sequential) {
                entry.handle.set_flags(Native.SEQUENTIAL)
                boostEdges(entry, meta, spec)
            } else {
                entry.handle.unset_flags(Native.SEQUENTIAL)
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "cannot apply file selection of ${entry.taskId}", e)
        } finally {
            priorities.delete()
        }
    }

    /** Must follow any file-priority change: libtorrent recomputes piece priorities from file priorities. */
    private fun boostEdges(entry: TaskEntry, meta: TorrentMeta, spec: EngineTaskSpec) {
        bestEffort {
            meta.edgePieces(spec.selectedFiles).forEach { entry.handle.piece_priority_ex(it, TorrentMeta.PRIORITY_TOP) }
        }
    }

    private suspend fun unload(entry: TaskEntry, saveTimeoutMs: Long) = withContext(NonCancellable) {
        bestEffort { entry.handle.pause() }
        val saved = requestResume(entry, FLUSH_FLAGS)
        if (withTimeoutOrNull(saveTimeoutMs) { saved.await() } != true) {
            Log.w(TAG, "resume data of ${entry.taskId} not saved before unloading")
        }
        val c = core
        synchronized(registry) {
            detach(entry)
            bestEffort { c?.session?.remove_torrent(entry.handle) }
        }
        release()
    }

    private suspend fun removeLocked(spec: EngineTaskSpec, deleteFiles: Boolean) {
        val entry = tasks[spec.taskId]
        var meta: TorrentMeta? = entry?.meta
        var keys: Set<String> = entry?.keys.orEmpty()
        // Where this engine wrote the payload, when known. The task's directory may since have changed (a published
        // payload), and the same relative paths there can belong to another task or to the user, so payload files
        // are only deleted here; without a known save path the controller deletes the task's own root itself.
        var saveDir: File? = entry?.let { File(it.spec.outputPath) }
        if (entry != null) {
            val c = core
            val deleted = if (deleteFiles) CompletableDeferred<Unit>().also { d -> keys.forEach { deletionWaiters[it] = d } } else null
            val flags = if (deleteFiles) {
                session_handle.delete_files.or_(session_handle.delete_partfile)
            } else {
                session_handle.delete_partfile
            }
            synchronized(registry) {
                detach(entry)
                bestEffort { c?.session?.remove_torrent(entry.handle, flags) }
            }
            if (deleted != null) {
                withTimeoutOrNull(REMOVE_TIMEOUT_MS) { deleted.await() }
                keys.forEach { deletionWaiters.remove(it, deleted) }
            }
            release()
        } else {
            // Unloaded: the stored metadata names the payload and libtorrent's part file in the save directory.
            readStoredMeta(spec)?.let { stored ->
                meta = stored.meta
                keys = stored.keys
                stored.savePath?.let { saveDir = File(it) }
            }
        }
        // libtorrent deletes the payload itself when the torrent is loaded; this also covers unloaded tasks.
        val payloadDir = saveDir
        val payloadMeta = meta
        if (deleteFiles && payloadDir != null && payloadMeta != null) bestEffort { PayloadFiles.delete(payloadDir, payloadMeta, keys) }
        val partsDir = payloadDir ?: File(spec.outputPath)
        keys.forEach { File(partsDir, ".$it.parts").delete() }
        File(spec.stateDir).deleteRecursively()
    }

    /** Takes [entry] out of every index; alerts that arrive later find nothing to update. */
    private fun detach(entry: TaskEntry) {
        synchronized(entry.fileLock) { entry.unloaded = true }
        tasks.remove(entry.taskId, entry)
        byId.remove(entry.id, entry)
        snapshotCache.remove(entry.taskId)
        entry.abandonResumeWaiters()
        entry.signalPieces()
    }

    private class StoredTorrent(val meta: TorrentMeta, val keys: Set<String>, val savePath: String?)

    private fun readStoredMeta(spec: EngineTaskSpec): StoredTorrent? = try {
        Native.ensureLoaded()
        loadStoredParams(spec)?.let { params ->
            Native.metaOf(params)?.let { meta ->
                StoredTorrent(meta, Native.hashKeys(params.getInfo_hashes()), params.getSave_path()?.takeIf { it.isNotBlank() })
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "no metadata to delete the payload of ${spec.taskId}", e)
        null
    }

    private fun loadStoredParams(spec: EngineTaskSpec): add_torrent_params? {
        val resume = TaskState.resumeFile(spec.stateDir)
        if (resume.isFile) Native.readResume(resume.readBytes())?.takeIf { Native.metaOf(it) != null }?.let { return it }
        val url = spec.request.url
        return when (TorrentSources.classify(url)) {
            SourceKind.MAGNET ->
                cache.findMetadata(Native.hashKeys(Native.parseMagnet(url).getInfo_hashes()))?.let(Native::loadTorrentFile)
            SourceKind.LOCAL_FILE -> TorrentSources.localFile(url).takeIf { it.isFile }?.let(Native::loadTorrentFile)
            else -> null
        }
    }

    // endregion

    // region Session lifecycle

    private inner class Core(val session: session, @Volatile var appliedConfig: EngineConfig) {
        @Volatile var running = true
        val thread = Thread({ alertLoop(this) }, "shunt-torrent-alerts").apply { isDaemon = true }
    }

    private suspend fun acquire(): Core = lifecycle.withLock {
        idleStop?.cancel()
        idleStop = null
        val c = core ?: startCore().also { started ->
            synchronized(sessionGuard) {
                core = started
                if (started.appliedConfig != config) applyConfig(started, config)
            }
        }
        users++
        c
    }

    private suspend fun release() {
        lifecycle.withLock {
            users = (users - 1).coerceAtLeast(0)
            if (users > 0 || core == null) return@withLock
            idleStop?.cancel()
            idleStop = scope.launch {
                delay(idleStopDelayMs)
                lifecycle.withLock {
                    val c = core
                    if (users == 0 && c != null) stopCore(c)
                }
            }
        }
    }

    private fun startCore(): Core {
        Native.ensureLoaded()
        val used = config
        val params = loadSessionState() ?: session_params()
        val pack = SessionSettings.build(used, listenInterfaces)
        params.setSettings(pack)
        params.set_posix_disk_io_constructor()
        val s = session(params)
        pack.delete()
        params.delete()
        // Never dial privileged ports (web seeds on 80/443 excepted), so peers cannot aim us at local services.
        val filter = port_filter()
        filter.add_rule(0, 79, 1)
        filter.add_rule(81, 442, 1)
        filter.add_rule(444, 1023, 1)
        s.set_port_filter(filter)
        filter.delete()
        return Core(s, used).also { it.thread.start() }
    }

    private fun applyConfig(c: Core, config: EngineConfig) {
        try {
            val pack = SessionSettings.build(config, listenInterfaces)
            c.session.apply_settings(pack)
            pack.delete()
            c.appliedConfig = config
        } catch (e: RuntimeException) {
            Log.w(TAG, "apply_settings failed", e)
        }
        val perTorrent = SessionSettings.perTorrentConnections(config)
        tasks.values.forEach { bestEffort { it.handle.set_max_connections(perTorrent) } }
    }

    private fun stopCore(c: Core) {
        saveSessionState(c)
        synchronized(sessionGuard) { core = null }
        c.running = false
        bestEffort { c.session.post_session_stats() }
        bestEffort { c.thread.join(ALERT_THREAD_JOIN_MS) }
        streamServer.stop()
        snapshotCache.clear()
        if (c.thread.isAlive) {
            // Deleting the session under a thread still inside it would crash the process; leaking it does not.
            Log.e(TAG, "alert thread did not stop; leaving the libtorrent session undeleted")
            return
        }
        // Outside sessionGuard: libtorrent's shutdown can block for seconds and configure() must not wait on it.
        bestEffort { c.session.delete() }
    }

    private fun loadSessionState(): session_params? {
        val file = cache.sessionState
        if (!file.isFile) return null
        val buffer = runCatching { byte_vector(file.readBytes()) }.getOrNull() ?: return null
        val node = bdecode_node()
        val ec = error_code()
        return try {
            if (bdecode_node.bdecode(buffer, node, ec) != 0 || ec.failed()) {
                null
            } else {
                session_params.read_session_params(node, session_handle.save_dht_state)
            }
        } catch (_: RuntimeException) {
            null
        } finally {
            node.delete()
            buffer.delete()
        }
    }

    private fun saveSessionState(c: Core) {
        try {
            val state = c.session.session_state(session_handle.save_dht_state)
            val buffer = session_params.write_session_params_buf(state, session_handle.save_dht_state)
            val bytes = Vectors.byte_vector2bytes(buffer)
            buffer.delete()
            state.delete()
            AtomicFiles.write(cache.sessionState, bytes)
        } catch (e: Exception) {
            Log.w(TAG, "cannot save DHT state", e)
        }
    }

    // endregion

    // region Alerts

    private fun alertLoop(c: Core) {
        val alerts = alert_ptr_vector()
        var nextStatus = 0L
        var nextResume = nowMs() + SessionSettings.resumeIntervalMs(config)
        while (c.running) {
            val wait = (minOf(nextStatus, nextResume) - nowMs()).coerceIn(10L, MAX_ALERT_WAIT_MS)
            val pending = try {
                c.session.wait_for_alert_ms(wait)
            } catch (e: RuntimeException) {
                Log.w(TAG, "wait_for_alert failed", e)
                null
            }
            if (!c.running) break
            if (pending != null) {
                c.session.pop_alerts(alerts)
                for (i in 0 until alerts.size) {
                    try {
                        dispatch(alerts[i])
                    } catch (e: Exception) {
                        Log.w(TAG, "alert handling failed", e)
                    }
                }
                alerts.clear()
            }
            val now = nowMs()
            if (now >= nextStatus) {
                if (tasks.isNotEmpty()) bestEffort { c.session.post_torrent_updates(STATUS_FLAGS) }
                nextStatus = now + STATUS_INTERVAL_MS
            }
            if (now >= nextResume) {
                saveDueResumeData()
                nextResume = now + SessionSettings.resumeIntervalMs(config)
            }
        }
        alerts.delete()
    }

    private fun dispatch(a: alert) {
        when (a.type()) {
            state_update_alert.alert_type -> {
                val statuses = alert.cast_to_state_update_alert(a).getStatus()
                for (i in 0 until statuses.size) {
                    val status = statuses[i]
                    entryOf(status.getHandle())?.let { publishStatus(it, status) }
                }
            }
            piece_finished_alert.alert_type ->
                entryOf(alert.cast_to_piece_finished_alert(a).getHandle())?.signalPieces()
            metadata_received_alert.alert_type -> onMetadata(alert.cast_to_metadata_received_alert(a).getHandle())
            save_resume_data_alert.alert_type -> onResumeData(alert.cast_to_save_resume_data_alert(a))
            save_resume_data_failed_alert.alert_type ->
                entryOf(alert.cast_to_save_resume_data_failed_alert(a).getHandle())?.resumeAnswered(false)
            torrent_finished_alert.alert_type ->
                entryOf(alert.cast_to_torrent_finished_alert(a).getHandle())?.let(::publishCurrentStatus)
            file_prio_alert.alert_type -> entryOf(alert.cast_to_file_prio_alert(a).getHandle())?.let(::onFilePriorities)
            torrent_error_alert.alert_type -> {
                val err = alert.cast_to_torrent_error_alert(a)
                entryOf(err.getHandle())?.let { onTorrentError(it, err.getError(), err.filename(), fileError = false) }
            }
            file_error_alert.alert_type -> {
                val err = alert.cast_to_file_error_alert(a)
                entryOf(err.getHandle())?.let { onTorrentError(it, err.getError(), err.filename(), fileError = true) }
            }
            torrent_deleted_alert.alert_type ->
                completeDeletion(Native.hashKeys(alert.cast_to_torrent_deleted_alert(a).getInfo_hashes()))
            torrent_delete_failed_alert.alert_type ->
                completeDeletion(Native.hashKeys(alert.cast_to_torrent_delete_failed_alert(a).getInfo_hashes()))
            session_stats_alert.alert_type -> statsWaiter?.let { waiter ->
                val stats = alert.cast_to_session_stats_alert(a)
                val metrics = libtorrent.session_stats_metrics()
                val values = (0 until metrics.size).associate { i ->
                    val metric = metrics[i]
                    metric.get_name() to stats.get_value(metric.getValue_index())
                }
                metrics.delete()
                waiter.complete(values)
            }
        }
    }

    private fun entryOf(handle: torrent_handle?): TaskEntry? {
        if (handle == null || !handle.is_valid()) return null
        val entry = byId[handle.id()] ?: return null
        return entry.takeIf { !it.unloaded && it.handle.eq(handle) }
    }

    private fun onMetadata(handle: torrent_handle) {
        val entry = entryOf(handle)
        if (entry == null) {
            val ownedByProbe = synchronized(registry) { probesById[handle.id()]?.handle?.eq(handle) == true }
            if (ownedByProbe) bestEffort { handle.save_resume_data(SAVE_FLAGS) }
            return
        }
        // The metadata pointer is not owned: it dies with the torrent. detach() takes fileLock before any removal.
        val meta = synchronized(entry.fileLock) {
            if (entry.unloaded) return
            handle.torrent_file_ptr()?.takeIf { it.is_valid() }?.let(Native::readMeta)
        } ?: return
        entry.meta = meta
        entry.keys = entry.keys + Native.hashKeys(handle.info_hashes())
        applySelection(entry, meta, entry.spec)
        emitMetadata(entry, meta)
        requestResume(entry, SAVE_FLAGS)
    }

    private fun onResumeData(a: save_resume_data_alert) {
        val params = a.getParams()
        val entry = entryOf(a.getHandle())
        if (entry != null) {
            val ok = try {
                val bytes = Native.resumeBytes(params)
                synchronized(entry.fileLock) {
                    if (!entry.unloaded) AtomicFiles.write(TaskState.resumeFile(entry.spec.stateDir), bytes)
                }
                true
            } catch (e: Exception) {
                Log.w(TAG, "cannot write resume data of ${entry.taskId}", e)
                false
            }
            entry.resumeAnswered(ok)
        }
        val keys = Native.hashKeys(params.getInfo_hashes())
        val slot = synchronized(registry) { keys.firstNotNullOfOrNull { probesByKey[it] } } ?: return
        if (slot.result.isCompleted || params.ti_ptr()?.is_valid() != true) return
        try {
            // Last use of the alert's parameters: torrentBytes() strips their merkle trees.
            slot.result.complete(cache.storeMetadata(slot.keys + keys, Native.torrentBytes(params)))
        } catch (e: Exception) {
            Log.w(TAG, "cannot cache fetched metadata", e)
            slot.result.completeExceptionally(ShuntException(ErrorCode.IO, "Cannot store torrent metadata", e))
        }
    }

    private fun onTorrentError(entry: TaskEntry, error: error_code, fileName: String?, fileError: Boolean) {
        if (entry.failed) return
        entry.failed = true
        val code = TorrentErrors.classify(error.value(), error.message(), fileError)
        val message = buildString {
            append(error.message())
            if (!fileName.isNullOrBlank()) append(" (").append(fileName).append(')')
        }
        scope.launch {
            val unloaded = lockFor(entry.taskId).withLock {
                if (tasks[entry.taskId] !== entry || !entry.failed) return@withLock false
                unload(entry, FAILURE_SAVE_TIMEOUT_MS)
                true
            }
            if (unloaded) emit(EngineEvent.Failed(entry.taskId, code, message))
        }
    }

    /**
     * libtorrent re-derives every piece priority from file priorities once a file-priority change reaches the disk
     * thread, which drops the sequential edge boost and the pieces raised for streams.
     */
    private fun onFilePriorities(entry: TaskEntry) {
        val meta = entry.meta ?: return
        val spec = entry.spec
        if (spec.sequential) boostEdges(entry, meta, spec)
        entry.claims.reapply()
    }

    private fun publishCurrentStatus(entry: TaskEntry) {
        val status = entry.handle.status(STATUS_FLAGS) ?: return
        try {
            publishStatus(entry, status)
        } finally {
            status.delete()
        }
    }

    private fun publishStatus(entry: TaskEntry, status: torrent_status) {
        if (entry.unloaded) return
        snapshotCache[entry.taskId] = snapshotOf(entry, status)
        val state = status.getState()
        val checking = state == torrent_status.state_t.checking_files || state == torrent_status.state_t.checking_resume_data
        if (!status.getHas_metadata() || checking) return
        // total_wanted is 0 while a magnet's file priorities are still being applied; that is not completion.
        if (!status.getIs_finished() || status.getTotal_wanted() <= 0) {
            entry.markIncomplete()
            return
        }
        if (!entry.markCompleted()) return
        if (!entry.spec.seed) bestEffort { entry.handle.pause() }
        requestResume(entry, SAVE_FLAGS)
        val total = entry.meta?.selectedBytes(entry.spec.selectedFiles) ?: status.getTotal_wanted()
        emit(EngineEvent.Completed(entry.taskId, listOf(entry.spec.outputPath), total))
    }

    private fun snapshotOf(entry: TaskEntry, status: torrent_status): TransferSnapshot {
        val meta = entry.meta
        val hasMeta = status.getHas_metadata() && meta != null
        val wanted = status.getTotal_wanted()
        val wantedDone = status.getTotal_wanted_done()
        // libtorrent counts whole pieces, so pieces shared with unselected files inflate both numbers; scale them
        // onto the selected files' exact size, which is what MetadataChanged and Completed report.
        val total = if (hasMeta) meta.selectedBytes(entry.spec.selectedFiles) else -1L
        val done = when {
            !hasMeta || wanted <= 0 -> 0L
            wantedDone >= wanted -> total
            wanted == total -> wantedDone
            else -> (wantedDone.toDouble() / wanted * total).toLong()
        }
        val rate = status.getDownload_payload_rate().toLong()
        val eta = when {
            !hasMeta -> -1L
            done >= total -> 0L
            rate > 0 -> (wanted - wantedDone) / rate
            else -> -1L
        }
        return TransferSnapshot(
            taskId = entry.taskId,
            downloadedBytes = done,
            totalBytes = total,
            speedBps = rate,
            uploadBps = status.getUpload_payload_rate().toLong(),
            etaSeconds = eta,
            connections = status.getNum_connections(),
            pieces = if (hasMeta) pieceMapOf(entry, status) else null,
            peers = status.getNum_peers(),
            seeds = status.getNum_seeds(),
            uploadedBytes = status.getAll_time_upload(),
        )
    }

    private fun pieceMapOf(entry: TaskEntry, status: torrent_status): PieceMap? {
        val count = status.getNum_pieces()
        entry.pieceMap?.let { if (entry.pieceCount == count) return it }
        val bits = status.get_pieces()
        val have = try {
            val total = bits.size()
            if (total <= 0) return null
            when (count) {
                0 -> BooleanArray(total)
                total -> BooleanArray(total) { true }
                else -> BooleanArray(total) { bits.get_bit(it) }
            }
        } finally {
            bits.delete()
        }
        return PieceMap(PieceMath.downsample(have)).also {
            entry.pieceMap = it
            entry.pieceCount = count
        }
    }

    private fun saveDueResumeData() {
        for (entry in tasks.values) {
            if (entry.unloaded) continue
            if (runCatching { entry.handle.need_save_resume_data() }.getOrDefault(false)) requestResume(entry, SAVE_FLAGS)
        }
    }

    private fun requestResume(entry: TaskEntry, flags: resume_data_flags_t): CompletableDeferred<Boolean> =
        entry.requestResume { entry.handle.save_resume_data(flags) }

    private fun completeDeletion(keys: Set<String>) {
        keys.forEach { deletionWaiters.remove(it)?.complete(Unit) }
    }

    // endregion

    // region Streaming

    private fun openStream(taskId: String, fileIndex: Int): PieceStream? {
        val entry = tasks[taskId]?.takeIf { !it.unloaded } ?: return null
        val meta = entry.meta ?: return null
        if (!meta.isSelected(fileIndex, entry.spec.selectedFiles)) return null
        return TorrentStream(entry, meta, meta.files[fileIndex], streams)
    }

    private class TorrentStream(
        private val entry: TaskEntry,
        private val meta: TorrentMeta,
        private val metaFile: MetaFile,
        private val activity: StreamActivity,
    ) : PieceStream {
        private val owned = HashSet<Int>()
        private val closed = AtomicBoolean(false)

        init {
            activity.opened(entry.taskId)
        }
        override val file = File(entry.spec.outputPath, metaFile.path)
        override val fileName: String = metaFile.path.substringAfterLast('/')
        override val size = metaFile.size
        override val fileOffset = metaFile.offset
        override val pieceLength = meta.pieceLength

        // A file deselected mid-stream will never complete, so its response ends instead of waiting forever.
        override val isValid: Boolean
            get() = !entry.unloaded && meta.isSelected(metaFile.index, entry.spec.selectedFiles)

        override fun awaitPiece(piece: Int, timeoutMs: Long): Boolean =
            entry.awaitPiece(timeoutMs) { isValid && runCatching { entry.handle.have_piece(piece) }.getOrDefault(false) }

        override fun focus(window: IntRange) {
            if (isValid) bestEffort { entry.claims.focus(owned, window) }
        }

        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            bestEffort { entry.claims.releaseAll(owned) }
            activity.closed(entry.taskId)
        }
    }

    // endregion

    // region Helpers and test hooks

    private fun emitMetadata(entry: TaskEntry, meta: TorrentMeta) {
        emit(
            EngineEvent.MetadataChanged(
                taskId = entry.taskId,
                totalBytes = meta.selectedBytes(entry.spec.selectedFiles),
                fileName = meta.rootName,
                torrentFiles = meta.entries(),
            ),
        )
    }

    private fun emit(event: EngineEvent) {
        if (!_events.tryEmit(event)) scope.launch { _events.emit(event) }
    }

    private fun lockFor(taskId: String): Mutex = taskLocks[(taskId.hashCode() and Int.MAX_VALUE) % taskLocks.size]

    private fun endpoint(ep: tcp_endpoint): String {
        val addr = ep.address()
        val host = addr.to_string()
        return (if (addr.is_v6()) "[$host]" else host) + ":" + ep.port()
    }

    private fun nowMs(): Long = System.nanoTime() / 1_000_000

    internal val isSessionRunning: Boolean get() = core != null

    internal fun listenPort(): Int = synchronized(sessionGuard) { core?.session?.listen_port() ?: -1 }

    internal fun connectPeer(taskId: String, host: String, port: Int) {
        val entry = tasks[taskId] ?: return
        val ec = error_code()
        val ip = address.from_string(host, ec)
        if (!ec.failed()) entry.handle.connect_peer(tcp_endpoint(ip, port))
    }

    /** libtorrent's session counters by name (`disk.*`, `net.*`, …). */
    internal suspend fun sessionStats(): Map<String, Long> {
        val waiter = CompletableDeferred<Map<String, Long>>()
        statsWaiter = waiter
        synchronized(sessionGuard) { core?.session?.post_session_stats() ?: return emptyMap() }
        return withTimeoutOrNull(5_000) { waiter.await() }.orEmpty().also { statsWaiter = null }
    }

    // endregion

    private companion object {
        const val TAG = "ShuntTorrent"
        const val IDLE_STOP_DELAY_MS = 20_000L
        const val PROBE_TIMEOUT_MS = 90_000L
        const val PAUSE_SAVE_TIMEOUT_MS = 10_000L
        const val FAILURE_SAVE_TIMEOUT_MS = 3_000L
        const val FLUSH_TIMEOUT_MS = 2_000L
        const val REMOVE_TIMEOUT_MS = 10_000L
        const val STATUS_INTERVAL_MS = 1_000L
        const val MAX_ALERT_WAIT_MS = 1_000L
        const val ALERT_THREAD_JOIN_MS = 3_000L
        const val STREAM_GRACE_MS = 10_000L

        val STATUS_FLAGS get() = torrent_handle.query_pieces
        val SAVE_FLAGS get() = torrent_handle.save_info_dict
        val FLUSH_FLAGS get() = torrent_handle.save_info_dict.or_(torrent_handle.flush_disk_cache)
    }
}
