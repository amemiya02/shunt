package app.shunt.feature.downloads

import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.shunt.model.DownloadTask
import app.shunt.model.IntakeRequest
import app.shunt.model.NewTaskSpec
import app.shunt.model.PeerInfo
import app.shunt.model.ProbeResult
import app.shunt.model.RefreshOutcome
import app.shunt.model.RequestContext
import app.shunt.model.ShuntController
import app.shunt.model.ShuntException
import app.shunt.model.ErrorCode
import app.shunt.model.TaskStatus
import app.shunt.model.TransferSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class FakeController(initial: List<DownloadTask>) : ShuntController {
    override val tasks = MutableStateFlow(initial)
    override val snapshots = MutableStateFlow<Map<String, TransferSnapshot>>(emptyMap())
    val calls = mutableListOf<String>()
    var peerCalls = 0
    var peersResult: () -> List<PeerInfo> = { emptyList() }

    override suspend fun probe(intake: IntakeRequest): ProbeResult = error("unused")
    override suspend fun enqueue(spec: NewTaskSpec): String = error("unused")
    override fun pause(id: String) { calls += "pause:$id" }
    override fun resume(id: String) { calls += "resume:$id" }
    override fun pauseAll() { calls += "pauseAll" }
    override fun resumeAll() { calls += "resumeAll" }
    override fun remove(id: String, deleteFiles: Boolean) { calls += "remove:$id:$deleteFiles" }
    override suspend fun refreshLink(id: String, newRequest: RequestContext): RefreshOutcome = RefreshOutcome.Accepted
    override fun streamUrl(id: String, fileIndex: Int): String? = "http://127.0.0.1:1/$id/$fileIndex"
    override suspend fun peers(id: String): List<PeerInfo> {
        peerCalls++
        return peersResult()
    }
    override fun directoryFor(fileName: String): String = "/tmp"
}

@OptIn(ExperimentalCoroutinesApi::class)
class DownloadsViewModelTest {
    private val dispatcher: TestDispatcher = StandardTestDispatcher()
    private val store = ViewModelStore()
    private var now = 0L

    @Before
    fun setUp() = Dispatchers.setMain(dispatcher)

    @After
    fun tearDown() {
        store.clear()
        Dispatchers.resetMain()
    }

    private fun viewModel(controller: ShuntController): DownloadsViewModel =
        ViewModelProvider.create(store, viewModelFactory { initializer { DownloadsViewModel(controller, { now }, dispatcher) } })[DownloadsViewModel::class]

    @Test
    fun `telemetry ticks do not touch the structural lists`() = runTest(dispatcher) {
        val fake = FakeController(listOf(task("a", TaskStatus.RUNNING), task("b", TaskStatus.COMPLETED, completedAt = 5)))
        val vm = viewModel(fake)
        backgroundScope.launch { vm.lists.collect {} }
        backgroundScope.launch { vm.live.collect {} }
        advanceUntilIdle()
        val before = vm.lists.value
        assertEquals(listOf("a"), before.active.map { it.id })
        assertEquals(listOf("b"), before.completed.map { it.id })

        fake.snapshots.value = mapOf("a" to TransferSnapshot("a", 300, 1_000, 2_000))
        advanceUntilIdle()
        assertSame(before, vm.lists.value)
        assertEquals(300, vm.live.value.getValue("a").downloaded)

        fake.tasks.value = fake.tasks.value.map { if (it.id == "a") it.copy(status = TaskStatus.PAUSED) else it }
        advanceUntilIdle()
        assertEquals(TaskStatus.PAUSED, vm.lists.value.byId.getValue("a").status)
    }

    @Test
    fun `aggregate sums every transfer and counts running tasks`() = runTest(dispatcher) {
        val fake = FakeController(listOf(task("a", TaskStatus.RUNNING), task("b", TaskStatus.SEEDING), task("c", TaskStatus.PAUSED)))
        val vm = viewModel(fake)
        backgroundScope.launch { vm.aggregate.collect {} }
        fake.snapshots.value = mapOf(
            "a" to TransferSnapshot("a", 0, 10, speedBps = 1_000),
            "b" to TransferSnapshot("b", 10, 10, speedBps = 0, uploadBps = 400),
        )
        advanceUntilIdle()
        assertEquals(Aggregate(downBps = 1_000, upBps = 400, running = 1), vm.aggregate.value)
    }

    @Test
    fun `speed history records per task and decays once the task stops`() = runTest(dispatcher) {
        val fake = FakeController(listOf(task("a", TaskStatus.RUNNING), task("b", TaskStatus.RUNNING)))
        val vm = viewModel(fake)
        advanceUntilIdle()
        for (i in 0 until 10) {
            now = i * 300L
            fake.snapshots.value = mapOf(
                "a" to TransferSnapshot("a", i.toLong(), 1_000, speedBps = 1_000 + i.toLong()),
                "b" to TransferSnapshot("b", i.toLong(), 1_000, speedBps = 50),
            )
            advanceUntilIdle()
        }
        val running = vm.speedSeries("a").first()
        assertTrue(running.values.isNotEmpty())
        assertEquals(1_009, running.currentBps)
        assertEquals(1_009, running.peakBps)

        // "a" stops reporting while "b" keeps the stream alive: "a" is recorded as zero.
        now = 4_000
        fake.snapshots.value = mapOf("b" to TransferSnapshot("b", 99, 1_000, speedBps = 50))
        advanceUntilIdle()
        val stopped = vm.speedSeries("a").first()
        assertEquals(0f, stopped.values.last(), 0f)
        assertEquals(0, stopped.currentBps)

        // Removing a task drops its history.
        fake.tasks.value = listOf(task("b", TaskStatus.RUNNING))
        now = 4_300
        fake.snapshots.value = mapOf("b" to TransferSnapshot("b", 100, 1_000, speedBps = 60))
        advanceUntilIdle()
        assertTrue(vm.speedSeries("a").first().isEmpty)
    }

    @Test
    fun `peers poll repeatedly while collected and surface failures`() = runTest(dispatcher) {
        val fake = FakeController(listOf(task("t", TaskStatus.RUNNING)))
        fake.peersResult = { listOf(PeerInfo("1.2.3.4:5", "x", 10, 1, 0.5f), PeerInfo("5.6.7.8:9", "y", 99, 0, 1f)) }
        val vm = viewModel(fake)
        val states = vm.peers("t").take(2).toList()
        assertEquals(2, fake.peerCalls)
        val loaded = states.first() as PeersState.Loaded
        assertEquals(listOf("5.6.7.8:9", "1.2.3.4:5"), loaded.peers.map { it.address })

        fake.peersResult = { throw ShuntException(ErrorCode.NETWORK, "gone") }
        assertEquals(PeersState.Failed("gone"), vm.peers("t").first())
    }

    @Test
    fun `bulk actions only touch tasks in a compatible state`() = runTest(dispatcher) {
        val fake = FakeController(listOf(task("r", TaskStatus.RUNNING), task("p", TaskStatus.PAUSED), task("c", TaskStatus.COMPLETED)))
        val vm = viewModel(fake)
        vm.pause(listOf("r", "p", "c"))
        vm.resume(listOf("r", "p", "c"))
        vm.remove(listOf("p", "gone"), deleteFiles = true)
        assertEquals(listOf("pause:r", "resume:p", "remove:p:true"), fake.calls)
    }
}
