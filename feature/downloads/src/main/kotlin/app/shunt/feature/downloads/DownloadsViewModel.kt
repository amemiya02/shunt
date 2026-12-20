package app.shunt.feature.downloads

import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.shunt.model.DownloadTask
import app.shunt.model.ShuntController
import app.shunt.model.TaskStatus
import app.shunt.model.TransferSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * Splits controller state into a slow structural stream ([lists], task-list changes only) and a fast
 * telemetry stream ([live], every engine tick), so the list re-lays out only when tasks change while each
 * visible row subscribes to its own slice of [live].
 */
internal class DownloadsViewModel(
    private val controller: ShuntController,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val compute: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    val lists: StateFlow<TaskLists> = controller.tasks
        .map(TaskLists::of)
        .distinctUntilChanged()
        .flowOn(compute)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), TaskLists.of(controller.tasks.value))

    val live: StateFlow<Map<String, LiveUi>> = controller.snapshots
        .map(::liveOf)
        .distinctUntilChanged()
        .flowOn(compute)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS), liveOf(controller.snapshots.value))

    val aggregate: StateFlow<Aggregate> = combine(controller.snapshots, controller.tasks, ::aggregateOf)
        .distinctUntilChanged()
        .flowOn(compute)
        .stateIn(
            viewModelScope,
            SharingStarted.WhileSubscribed(STOP_TIMEOUT_MS),
            aggregateOf(controller.snapshots.value, controller.tasks.value),
        )

    private val historyLock = Any()
    private val histories = HashMap<String, SpeedHistory>()
    private val historyChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    init {
        // Recorded for the ViewModel's whole life, not just while a detail is open, so opening a task shows
        // the minute that led up to it.
        viewModelScope.launch(compute) {
            controller.snapshots.collect { snapshots -> record(snapshots) }
        }
    }

    private fun record(snapshots: Map<String, TransferSnapshot>) {
        val now = clock()
        val known = controller.tasks.value.mapTo(HashSet()) { it.id }
        synchronized(historyLock) {
            histories.keys.retainAll(known)
            for ((id, snapshot) in snapshots) {
                if (id in known) histories.getOrPut(id) { SpeedHistory() }.record(now, snapshot.speedBps)
            }
            for ((id, history) in histories) if (id !in snapshots) history.record(now, 0)
        }
        historyChanged.tryEmit(Unit)
    }

    /** Sparkline data for one task; also re-evaluated once a second so a stalled task decays to zero. */
    fun speedSeries(id: String): Flow<SpeedSeries> =
        merge(historyChanged, ticker(1_000))
            .onStart { emit(Unit) }
            .map { synchronized(historyLock) { histories[id]?.series(clock()) } ?: SpeedSeries.Empty }
            .distinctUntilChanged()
            .flowOn(compute)

    /** Polls the swarm only while collected, i.e. while the detail screen is on screen and started. */
    fun peers(id: String): Flow<PeersState> = flow {
        while (true) {
            val state = try {
                PeersState.Loaded(controller.peers(id).map(PeerUi::of).sortedByDescending { it.downBps })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                PeersState.Failed(e.message)
            }
            emit(state)
            delay(PEER_POLL_MS)
        }
    }

    fun streamUrl(id: String, fileIndex: Int): String? = controller.streamUrl(id, fileIndex)

    fun pause(id: String) = controller.pause(id)
    fun resume(id: String) = controller.resume(id)
    fun pauseAll() = controller.pauseAll()
    fun resumeAll() = controller.resumeAll()

    fun pause(ids: Collection<String>) = forEachTask(ids) { if (it.status.canPause) controller.pause(it.id) }
    fun resume(ids: Collection<String>) = forEachTask(ids) { if (it.status.canResume) controller.resume(it.id) }
    fun remove(ids: Collection<String>, deleteFiles: Boolean) = forEachTask(ids) { controller.remove(it.id, deleteFiles) }

    private inline fun forEachTask(ids: Collection<String>, action: (DownloadTask) -> Unit) {
        val wanted = ids.toHashSet()
        controller.tasks.value.forEach { if (it.id in wanted) action(it) }
    }

    private fun ticker(periodMs: Long): Flow<Unit> = flow {
        while (true) {
            delay(periodMs)
            emit(Unit)
        }
    }

    private companion object {
        const val STOP_TIMEOUT_MS = 5_000L
        const val PEER_POLL_MS = 2_000L

        fun liveOf(snapshots: Map<String, TransferSnapshot>): Map<String, LiveUi> =
            snapshots.mapValues { LiveUi.of(it.value) }

        fun aggregateOf(snapshots: Map<String, TransferSnapshot>, tasks: List<DownloadTask>): Aggregate {
            var down = 0L
            var up = 0L
            for (s in snapshots.values) {
                down += s.speedBps
                up += s.uploadBps
            }
            return Aggregate(down, up, tasks.count { it.status == TaskStatus.RUNNING || it.status == TaskStatus.POSTPROCESSING })
        }
    }
}
