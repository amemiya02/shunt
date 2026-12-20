package app.shunt.system.core

import app.shunt.model.DownloadTask
import app.shunt.model.ErrorCode
import app.shunt.model.RequestContext
import app.shunt.model.TaskKind
import app.shunt.model.TaskStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class QueuePolicyTest {
    private fun task(
        id: String,
        status: TaskStatus,
        order: Long,
        kind: TaskKind = TaskKind.HTTP,
        wifiOnly: Boolean = false,
        completedAt: Long? = null,
    ) = DownloadTask(
        id = id, kind = kind, request = RequestContext("https://example.com/$id"), fileName = "$id.bin", directory = "/dl",
        status = status, wifiOnly = wifiOnly, queueOrder = order, completedAt = completedAt,
    )

    private fun plan(
        vararg tasks: DownloadTask,
        max: Int = 2,
        network: NetworkState = NetworkState.Unmetered,
        pauseOnMetered: Boolean = false,
        allowed: Boolean = true,
        loaded: Set<String> = tasks.filter { it.status == TaskStatus.RUNNING || it.status == TaskStatus.SEEDING }.map { it.id }.toSet(),
        shortfall: (DownloadTask) -> String? = { null },
    ) = QueuePolicy.plan(QueueInput(tasks.toList(), max, network, pauseOnMetered, allowed, loaded, shortfall))

    private fun List<Transition>.of(id: String) = single { it.taskId == id }

    @Test
    fun startsQueuedTasksInQueueOrderUpToTheLimit() {
        val result = plan(
            task("c", TaskStatus.QUEUED, 3),
            task("a", TaskStatus.QUEUED, 1),
            task("b", TaskStatus.QUEUED, 2),
        )
        assertEquals(listOf("a", "b"), result.filter { it.op == EngineOp.START }.map { it.taskId })
        assertTrue(result.none { it.taskId == "c" })
    }

    @Test
    fun runningTasksKeepTheirSlots() {
        val result = plan(
            task("r", TaskStatus.RUNNING, 5),
            task("q1", TaskStatus.QUEUED, 1),
            task("q2", TaskStatus.QUEUED, 2),
        )
        assertEquals(listOf(Transition("q1", TaskStatus.RUNNING, EngineOp.START)), result)
    }

    @Test
    fun loweringTheLimitDemotesTheLastRunningTasks() {
        val result = plan(
            task("a", TaskStatus.RUNNING, 1),
            task("b", TaskStatus.RUNNING, 2),
            task("c", TaskStatus.RUNNING, 3),
            max = 1,
        )
        assertEquals(
            listOf(Transition("b", TaskStatus.QUEUED, EngineOp.PAUSE), Transition("c", TaskStatus.QUEUED, EngineOp.PAUSE)),
            result,
        )
    }

    @Test
    fun seedingAndPostprocessingDoNotOccupySlots() {
        val result = plan(
            task("s", TaskStatus.SEEDING, 1, kind = TaskKind.TORRENT, completedAt = 1),
            task("p", TaskStatus.POSTPROCESSING, 2),
            task("q", TaskStatus.QUEUED, 3),
            max = 1,
        )
        assertEquals(listOf(Transition("q", TaskStatus.RUNNING, EngineOp.START)), result)
    }

    @Test
    fun losingTheNetworkHoldsRunningAndQueuedTasks() {
        val result = plan(
            task("r", TaskStatus.RUNNING, 1),
            task("q", TaskStatus.QUEUED, 2),
            network = NetworkState.Offline,
        )
        assertEquals(Transition("r", TaskStatus.WAITING_NETWORK, EngineOp.PAUSE), result.of("r"))
        assertEquals(Transition("q", TaskStatus.WAITING_NETWORK, EngineOp.NONE), result.of("q"))
    }

    @Test
    fun meteredNetworkHoldsOnlyWifiOnlyTasksUnlessPauseOnMetered() {
        val metered = NetworkState(connected = true, metered = true)
        val tasks = arrayOf(task("wifi", TaskStatus.RUNNING, 1, wifiOnly = true), task("any", TaskStatus.RUNNING, 2))
        val lenient = plan(*tasks, network = metered, pauseOnMetered = false)
        assertEquals(listOf(Transition("wifi", TaskStatus.WAITING_NETWORK, EngineOp.PAUSE)), lenient)
        val strict = plan(*tasks, network = metered, pauseOnMetered = true)
        assertEquals(setOf("wifi", "any"), strict.filter { it.to == TaskStatus.WAITING_NETWORK }.map { it.taskId }.toSet())
    }

    @Test
    fun networkReturnRestartsWaitingTasksWithinTheLimit() {
        val result = plan(
            task("w1", TaskStatus.WAITING_NETWORK, 1),
            task("w2", TaskStatus.WAITING_NETWORK, 2),
            task("w3", TaskStatus.WAITING_NETWORK, 3),
        )
        assertEquals(Transition("w1", TaskStatus.RUNNING, EngineOp.START), result.of("w1"))
        assertEquals(Transition("w2", TaskStatus.RUNNING, EngineOp.START), result.of("w2"))
        assertEquals(Transition("w3", TaskStatus.QUEUED, EngineOp.NONE), result.of("w3"))
    }

    @Test
    fun withoutExecutionHostRunningTasksAreRequeuedAndNothingStarts() {
        val result = plan(
            task("r", TaskStatus.RUNNING, 1),
            task("q", TaskStatus.QUEUED, 2),
            allowed = false,
        )
        assertEquals(listOf(Transition("r", TaskStatus.QUEUED, EngineOp.PAUSE)), result)
    }

    @Test
    fun diskShortfallFailsTheTaskAndTheNextOneTakesTheSlot() {
        val result = plan(
            task("big", TaskStatus.QUEUED, 1),
            task("small", TaskStatus.QUEUED, 2),
            max = 1,
            shortfall = { if (it.id == "big") "no space" else null },
        )
        assertEquals(Transition("big", TaskStatus.FAILED, EngineOp.NONE, ErrorCode.DISK_FULL, "no space"), result.of("big"))
        assertEquals(Transition("small", TaskStatus.RUNNING, EngineOp.START), result.of("small"))
    }

    @Test
    fun seedingTorrentsAreRestartedOnlyWhenNotLoaded() {
        val seeding = task("s", TaskStatus.SEEDING, 1, kind = TaskKind.TORRENT, completedAt = 1)
        assertEquals(
            listOf(Transition("s", TaskStatus.SEEDING, EngineOp.START_SEEDING)),
            plan(seeding, loaded = emptySet()),
        )
        assertTrue(plan(seeding, loaded = setOf("s")).isEmpty())
        assertEquals(
            listOf(Transition("s", TaskStatus.SEEDING, EngineOp.PAUSE)),
            plan(seeding, loaded = setOf("s"), allowed = false),
        )
    }

    @Test
    fun finishedTorrentWaitingForNetworkGoesBackToSeeding() {
        val result = plan(task("t", TaskStatus.WAITING_NETWORK, 1, kind = TaskKind.TORRENT, completedAt = 5))
        assertEquals(listOf(Transition("t", TaskStatus.SEEDING, EngineOp.START_SEEDING)), result)
    }

    @Test
    fun pausedFailedAndCompletedTasksAreLeftAlone() {
        val result = plan(
            task("p", TaskStatus.PAUSED, 1),
            task("f", TaskStatus.FAILED, 2),
            task("c", TaskStatus.COMPLETED, 3),
            task("n", TaskStatus.NEEDS_REFRESH, 4),
        )
        assertTrue(result.isEmpty())
    }
}
