package app.shunt.system.core

import app.shunt.model.DownloadTask
import app.shunt.model.ErrorCode
import app.shunt.model.TaskKind
import app.shunt.model.TaskStatus

enum class EngineOp { NONE, START, START_SEEDING, PAUSE }

data class Transition(
    val taskId: String,
    val to: TaskStatus,
    val op: EngineOp,
    val errorCode: ErrorCode? = null,
    val message: String? = null,
)

data class QueueInput(
    val tasks: Collection<DownloadTask>,
    val maxConcurrent: Int,
    val network: NetworkState,
    val pauseOnMetered: Boolean,
    /** A background-execution host is up, or the app is visible. */
    val executionAllowed: Boolean,
    /** Tasks the engines currently have loaded (started and not paused since). */
    val loaded: Set<String>,
    /** Error message when the task cannot fit on disk, null when it can (or the size is unknown). */
    val spaceShortfall: (DownloadTask) -> String? = { null },
)

/**
 * Pure queue planner. Given the current tasks and environment it returns the status changes and engine
 * operations that bring the queue into a consistent state. RUNNING tasks occupy slots; SEEDING and
 * POSTPROCESSING do not. Ordering is by [DownloadTask.queueOrder].
 */
object QueuePolicy {
    val order: Comparator<DownloadTask> = compareBy<DownloadTask>({ it.queueOrder }, { it.createdAt }, { it.id })

    fun networkAllows(task: DownloadTask, network: NetworkState, pauseOnMetered: Boolean): Boolean =
        network.connected && !(network.metered && (task.wifiOnly || pauseOnMetered))

    private fun isFinishedTorrent(task: DownloadTask) = task.kind == TaskKind.TORRENT && task.completedAt != null

    fun plan(input: QueueInput): List<Transition> {
        val out = ArrayList<Transition>()
        val max = input.maxConcurrent.coerceAtLeast(1)
        val keptRunning = ArrayList<DownloadTask>()
        val candidates = ArrayList<DownloadTask>()

        for (task in input.tasks.sortedWith(order)) {
            val allowed = networkAllows(task, input.network, input.pauseOnMetered)
            when (task.status) {
                TaskStatus.RUNNING -> when {
                    !allowed -> out += Transition(task.id, TaskStatus.WAITING_NETWORK, EngineOp.PAUSE)
                    !input.executionAllowed -> out += Transition(task.id, TaskStatus.QUEUED, EngineOp.PAUSE)
                    else -> keptRunning += task
                }
                TaskStatus.SEEDING -> when {
                    !allowed -> out += Transition(task.id, TaskStatus.WAITING_NETWORK, EngineOp.PAUSE)
                    !input.executionAllowed ->
                        if (task.id in input.loaded) out += Transition(task.id, TaskStatus.SEEDING, EngineOp.PAUSE)
                    task.id !in input.loaded -> out += Transition(task.id, TaskStatus.SEEDING, EngineOp.START_SEEDING)
                }
                TaskStatus.WAITING_NETWORK -> when {
                    !allowed -> Unit
                    isFinishedTorrent(task) -> out += Transition(
                        task.id,
                        TaskStatus.SEEDING,
                        if (input.executionAllowed) EngineOp.START_SEEDING else EngineOp.NONE,
                    )
                    else -> candidates += task
                }
                TaskStatus.QUEUED ->
                    if (allowed) candidates += task else out += Transition(task.id, TaskStatus.WAITING_NETWORK, EngineOp.NONE)
                else -> Unit
            }
        }

        if (keptRunning.size > max) {
            keptRunning.subList(max, keptRunning.size).forEach { out += Transition(it.id, TaskStatus.QUEUED, EngineOp.PAUSE) }
        }
        var free = max - keptRunning.size.coerceAtMost(max)
        for (task in candidates) {
            val canStart = input.executionAllowed && free > 0
            if (canStart) {
                val shortfall = input.spaceShortfall(task)
                if (shortfall != null) {
                    out += Transition(task.id, TaskStatus.FAILED, EngineOp.NONE, ErrorCode.DISK_FULL, shortfall)
                    continue
                }
                out += Transition(task.id, TaskStatus.RUNNING, EngineOp.START)
                free--
            } else if (task.status == TaskStatus.WAITING_NETWORK) {
                out += Transition(task.id, TaskStatus.QUEUED, EngineOp.NONE)
            }
        }
        return out
    }
}
