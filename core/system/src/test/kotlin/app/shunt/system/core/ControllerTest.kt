package app.shunt.system.core

import app.shunt.engine.EngineEvent
import app.shunt.model.DownloadTask
import app.shunt.model.ErrorCode
import app.shunt.model.IntakeRequest
import app.shunt.model.NewTaskSpec
import app.shunt.model.ProbeResult
import app.shunt.model.RefreshOutcome
import app.shunt.model.RequestContext
import app.shunt.model.ShuntException
import app.shunt.model.ShuntSettings
import app.shunt.model.TaskKind
import app.shunt.model.TaskStatus
import app.shunt.model.TransferSnapshot
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
class ControllerTest {
    @get:Rule
    val temp = TemporaryFolder()

    private var active: Harness? = null

    @After
    fun noSwallowedErrors() {
        val errors = active?.platform?.errors.orEmpty()
        assertTrue("controller reported errors: ${errors.map { "${it.first}: ${it.second}" }}", errors.isEmpty())
    }

    private class Harness(
        val controller: DefaultShuntController,
        val engine: FakeEngine,
        val store: FakeStore,
        val platform: FakePlatform,
        val settings: MutableStateFlow<ShuntSettings>,
        val network: MutableStateFlow<NetworkState>,
        val allowed: MutableStateFlow<Boolean>,
        val root: File,
    ) {
        fun task(id: String): DownloadTask = controller.tasks.value.single { it.id == id }
        fun status(id: String): TaskStatus = task(id).status
    }

    private fun TestScope.harness(
        stored: List<DownloadTask> = emptyList(),
        settings: ShuntSettings = ShuntSettings(maxConcurrentTasks = 2, categorize = false, pauseOnMetered = false),
        allowed: Boolean = true,
        engine: FakeEngine = FakeEngine(setOf(TaskKind.HTTP)),
        loadFailure: Exception? = null,
    ): Harness {
        val root = temp.newFolder()
        val store = FakeStore(stored).apply { this.loadFailure = loadFailure }
        val platform = FakePlatform(root)
        val settingsFlow = MutableStateFlow(settings)
        val network = MutableStateFlow(NetworkState.Unmetered)
        val allowedFlow = MutableStateFlow(allowed)
        val controller = DefaultShuntController(
            engines = listOf(engine),
            store = store,
            settings = settingsFlow,
            network = network,
            executionAllowed = allowedFlow,
            thermalThrottle = MutableStateFlow(false),
            platform = platform,
            scope = backgroundScope,
            io = StandardTestDispatcher(testScheduler),
            clock = { testScheduler.currentTime + 1 },
        )
        controller.start()
        runCurrent()
        return Harness(controller, engine, store, platform, settingsFlow, network, allowedFlow, root).also { active = it }
    }

    private suspend fun Harness.add(
        name: String,
        totalBytes: Long = 1_000,
        startNow: Boolean = true,
        checksum: String? = null,
        kind: TaskKind = TaskKind.HTTP,
        url: String = "https://example.com/$name",
    ): String = controller.enqueue(
        NewTaskSpec(
            probe = ProbeResult(kind, RequestContext(url), name, totalBytes, resumable = true),
            fileName = name,
            directory = root.path,
            connections = 4,
            startNow = startNow,
            expectedChecksum = checksum,
        ),
    )

    @Test
    fun queueRunsAtMostTheConfiguredNumberAndCompletionFreesTheSlot() = runTest {
        val h = harness()
        val a = h.add("a.bin")
        val b = h.add("b.bin")
        val c = h.add("c.bin")
        runCurrent()
        assertEquals(listOf(a, b), h.engine.startedIds())
        assertEquals(listOf(TaskStatus.RUNNING, TaskStatus.RUNNING, TaskStatus.QUEUED), listOf(a, b, c).map(h::status))

        File(h.task(a).finalPath).writeText("payload")
        h.engine.events.emit(EngineEvent.Completed(a, listOf(h.task(a).finalPath), totalBytes = 7))
        runCurrent()

        assertEquals(TaskStatus.COMPLETED, h.status(a))
        assertEquals(7, h.task(a).downloadedBytes)
        assertTrue(h.task(a).completedAt != null)
        assertEquals(listOf(a), h.platform.completed.map { it.id })
        assertEquals(listOf(a, b, c), h.engine.startedIds())
        assertEquals(TaskStatus.RUNNING, h.status(c))
        assertEquals(TaskStatus.COMPLETED, h.store.rows.getValue(a).status)
    }

    @Test
    fun pauseAndResumeReachTheEngineInOrder() = runTest {
        val h = harness()
        val a = h.add("a.bin")
        runCurrent()
        h.controller.pause(a)
        runCurrent()
        assertEquals(TaskStatus.PAUSED, h.status(a))
        assertEquals(listOf(a), h.engine.paused)
        assertEquals(TaskStatus.PAUSED, h.store.rows.getValue(a).status)

        h.controller.resume(a)
        runCurrent()
        assertEquals(TaskStatus.RUNNING, h.status(a))
        assertEquals(listOf(a, a), h.engine.startedIds())
    }

    @Test
    fun addingPausedDoesNotStart() = runTest {
        val h = harness()
        val a = h.add("a.bin", startNow = false)
        runCurrent()
        assertEquals(TaskStatus.PAUSED, h.status(a))
        assertTrue(h.engine.started.isEmpty())
    }

    @Test
    fun restoreRequeuesInterruptedTasksAndWaitsUntilExecutionIsAllowed() = runTest {
        fun stored(id: String, status: TaskStatus, order: Long) = DownloadTask(
            id = id, kind = TaskKind.HTTP, request = RequestContext("https://example.com/$id"), fileName = "$id.bin",
            directory = "/tmp", status = status, queueOrder = order,
        )
        val h = harness(
            stored = listOf(stored("r", TaskStatus.RUNNING, 1), stored("p", TaskStatus.POSTPROCESSING, 2), stored("x", TaskStatus.PAUSED, 3)),
            allowed = false,
        )
        runCurrent()
        assertEquals(TaskStatus.QUEUED, h.status("r"))
        assertEquals(TaskStatus.QUEUED, h.status("p"))
        assertEquals(TaskStatus.PAUSED, h.status("x"))
        assertEquals(TaskStatus.QUEUED, h.store.rows.getValue("r").status)
        assertTrue(h.engine.started.isEmpty())

        h.allowed.value = true
        runCurrent()
        assertEquals(listOf("r", "p"), h.engine.startedIds())
        assertEquals(TaskStatus.RUNNING, h.status("r"))
    }

    @Test
    fun losingExecutionAllowanceRequeuesAndPausesRunningTasks() = runTest {
        val h = harness()
        val a = h.add("a.bin")
        runCurrent()
        h.allowed.value = false
        runCurrent()
        assertEquals(TaskStatus.QUEUED, h.status(a))
        assertEquals(listOf(a), h.engine.paused)
    }

    @Test
    fun networkLossHoldsTasksAndTheirReturnResumesThem() = runTest {
        val h = harness()
        val a = h.add("a.bin")
        val b = h.add("b.bin", startNow = true)
        runCurrent()
        h.network.value = NetworkState.Offline
        runCurrent()
        assertEquals(TaskStatus.WAITING_NETWORK, h.status(a))
        assertEquals(TaskStatus.WAITING_NETWORK, h.status(b))
        assertEquals(listOf(a, b), h.engine.paused)

        h.network.value = NetworkState.Unmetered
        runCurrent()
        assertEquals(TaskStatus.RUNNING, h.status(a))
        assertEquals(TaskStatus.RUNNING, h.status(b))
    }

    @Test
    fun wifiOnlyTaskWaitsOnMeteredNetwork() = runTest {
        val h = harness()
        val id = h.controller.enqueue(
            NewTaskSpec(
                probe = ProbeResult(TaskKind.HTTP, RequestContext("https://example.com/w"), "w.bin", 10, true),
                fileName = "w.bin", directory = h.root.path, connections = 2, wifiOnly = true,
            ),
        )
        runCurrent()
        h.network.value = NetworkState(connected = true, metered = true)
        runCurrent()
        assertEquals(TaskStatus.WAITING_NETWORK, h.status(id))
    }

    @Test
    fun networkFailureWithConnectivityGoneBecomesAWait() = runTest {
        val h = harness()
        val a = h.add("a.bin")
        runCurrent()
        h.engine.events.emit(EngineEvent.Failed(a, ErrorCode.NETWORK, "connection reset"))
        h.network.value = NetworkState.Offline
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(TaskStatus.WAITING_NETWORK, h.status(a))
        assertNull(h.task(a).errorCode)
    }

    @Test
    fun httpFailureIsRecordedAndFreesTheSlot() = runTest {
        val h = harness(settings = ShuntSettings(maxConcurrentTasks = 1, categorize = false, pauseOnMetered = false))
        val a = h.add("a.bin")
        val b = h.add("b.bin")
        runCurrent()
        h.engine.events.emit(EngineEvent.Failed(a, ErrorCode.HTTP_STATUS, "HTTP 500"))
        runCurrent()
        assertEquals(TaskStatus.FAILED, h.status(a))
        assertEquals(ErrorCode.HTTP_STATUS, h.task(a).errorCode)
        assertEquals(TaskStatus.RUNNING, h.status(b))
    }

    @Test
    fun startFailureMarksTheTaskFailed() = runTest {
        val engine = FakeEngine().apply { startFailures += ShuntException(ErrorCode.PERMISSION, "denied") }
        val h = harness(engine = engine)
        val a = h.add("a.bin")
        runCurrent()
        assertEquals(TaskStatus.FAILED, h.status(a))
        assertEquals(ErrorCode.PERMISSION, h.task(a).errorCode)
    }

    @Test
    fun expiredLinkCanBeRefreshedAndResumes() = runTest {
        val h = harness()
        val a = h.add("a.bin")
        runCurrent()
        h.engine.events.emit(EngineEvent.NeedsRefresh(a, 403))
        runCurrent()
        assertEquals(TaskStatus.NEEDS_REFRESH, h.status(a))
        assertEquals(ErrorCode.LINK_EXPIRED, h.task(a).errorCode)

        val fresh = RequestContext("https://cdn.example.com/a.bin?token=2", mapOf("Cookie" to "s=2"))
        val outcome = h.controller.refreshLink(a, fresh)
        runCurrent()
        assertEquals(RefreshOutcome.Accepted, outcome)
        assertEquals(fresh.url, h.task(a).request.url)
        assertEquals("s=2", h.store.rows.getValue(a).request.header("cookie"))
        assertEquals(TaskStatus.RUNNING, h.status(a))
        assertEquals(fresh.url, h.engine.started.last().request.url)
    }

    @Test
    fun refreshMismatchLeavesTheTaskAlone() = runTest {
        val h = harness()
        val a = h.add("a.bin")
        runCurrent()
        h.engine.events.emit(EngineEvent.NeedsRefresh(a, 410))
        runCurrent()
        h.engine.refreshOutcome = RefreshOutcome.Mismatch("size differs")
        val outcome = h.controller.refreshLink(a, RequestContext("https://other.example.com/x"))
        runCurrent()
        assertTrue(outcome is RefreshOutcome.Mismatch)
        assertEquals(TaskStatus.NEEDS_REFRESH, h.status(a))
        assertEquals("https://example.com/a.bin", h.task(a).request.url)
    }

    @Test
    fun checksumMismatchFailsAndMatchCompletes() = runTest {
        val h = harness()
        val md5OfAbc = "900150983cd24fb0d6963f7d28e17f72"
        val good = h.add("good.txt", checksum = "md5:$md5OfAbc")
        val bad = h.add("bad.txt", checksum = "md5:" + "0".repeat(32))
        runCurrent()
        for (id in listOf(good, bad)) {
            File(h.task(id).finalPath).writeText("abc")
            h.engine.events.emit(EngineEvent.Completed(id, listOf(h.task(id).finalPath), 3))
        }
        runCurrent()
        assertEquals(TaskStatus.COMPLETED, h.status(good))
        assertEquals("md5:$md5OfAbc", h.task(good).actualChecksum)
        assertEquals(TaskStatus.FAILED, h.status(bad))
        assertEquals(ErrorCode.CHECKSUM_MISMATCH, h.task(bad).errorCode)
        assertEquals(listOf(good), h.platform.completed.map { it.id })
    }

    @Test
    fun invalidChecksumIsRejectedAtEnqueue() = runTest {
        val h = harness()
        try {
            h.add("x.bin", checksum = "sha256:nothex")
            fail("expected ShuntException")
        } catch (e: ShuntException) {
            assertEquals(ErrorCode.UNSUPPORTED, e.code)
        }
    }

    @Test
    fun engineSha256IsTrustedForSha256Expectations() = runTest {
        val h = harness()
        val sha = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        val a = h.add("a.txt", checksum = sha.uppercase())
        runCurrent()
        assertEquals("sha256:$sha", h.task(a).expectedChecksum)
        File(h.task(a).finalPath).writeText("not abc")
        h.engine.events.emit(EngineEvent.Completed(a, listOf(h.task(a).finalPath), 7, sha256 = sha))
        runCurrent()
        assertEquals(TaskStatus.COMPLETED, h.status(a))
    }

    @Test
    fun enqueueDeduplicatesAgainstFilesAndOtherTasks() = runTest {
        val h = harness()
        File(h.root, "setup.zip").writeText("existing")
        val first = h.add("setup.zip")
        val second = h.add("setup.zip")
        File(h.root, "notes.txt.shunt.part").writeText("partial")
        val third = h.add("notes.txt")
        assertEquals("setup (1).zip", h.task(first).fileName)
        assertEquals("setup (2).zip", h.task(second).fileName)
        assertEquals("notes (1).txt", h.task(third).fileName)
    }

    @Test
    fun streamTasksAreNamedMp4AndRemuxed() = runTest {
        val engine = FakeEngine(setOf(TaskKind.HTTP, TaskKind.HLS))
        val h = harness(engine = engine)
        val id = h.add("show.m3u8", kind = TaskKind.HLS, url = "https://example.com/show.m3u8", totalBytes = -1)
        runCurrent()
        assertEquals("show.mp4", h.task(id).fileName)
        assertEquals(h.task(id).finalPath, engine.started.single().outputPath)

        val video = File(h.root, "v.ts").apply { writeText("v") }.path
        val audio = File(h.root, "a.ts").apply { writeText("a") }.path
        engine.events.emit(EngineEvent.Completed(id, listOf(video, audio), totalBytes = 2, container = "ts"))
        runCurrent()
        assertEquals(listOf(listOf(video, audio)), h.platform.remuxed)
        assertEquals(TaskStatus.COMPLETED, h.status(id))
        assertEquals(File(h.task(id).finalPath).length(), h.task(id).totalBytes)
    }

    @Test
    fun userAgentIsAddedOnlyWhenMissing() = runTest {
        val h = harness(settings = ShuntSettings(userAgent = "ShuntTest/1", categorize = false))
        h.controller.probe(IntakeRequest(RequestContext("https://example.com/a")))
        h.controller.probe(IntakeRequest(RequestContext("https://example.com/b", mapOf("user-agent" to "Browser/9"))))
        assertEquals("ShuntTest/1", h.engine.probed[0].header("User-Agent"))
        assertEquals("Browser/9", h.engine.probed[1].header("User-Agent"))
        val id = h.add("c.bin")
        assertEquals("ShuntTest/1", h.task(id).request.header("User-Agent"))
    }

    @Test
    fun suggestedNameKeepsTheProbedExtension() = runTest {
        val h = harness()
        h.engine.probeResult = { ProbeResult(TaskKind.HTTP, it, "download.iso", 10, true) }
        val result = h.controller.probe(IntakeRequest(RequestContext("https://example.com/get?id=1"), suggestedFileName = "Ubuntu 24.04"))
        assertEquals("Ubuntu 24.04.iso", result.fileName)
    }

    @Test
    fun unsupportedLinkIsRejected() = runTest {
        val h = harness()
        try {
            h.controller.probe(IntakeRequest(RequestContext("ftp://example.com/a")))
            fail("expected ShuntException")
        } catch (e: ShuntException) {
            assertEquals(ErrorCode.UNSUPPORTED, e.code)
        }
    }

    @Test
    fun progressIsPersistedEveryFewSecondsNotEveryPoll() = runTest {
        val h = harness()
        val a = h.add("a.bin")
        runCurrent()
        h.engine.reported[a] = TransferSnapshot(a, downloadedBytes = 400, totalBytes = 1_000, speedBps = 100)
        advanceTimeBy(1_000)
        assertEquals(400, h.controller.snapshots.value.getValue(a).downloadedBytes)
        assertTrue(h.store.progressWrites.isEmpty())
        advanceTimeBy(2_500)
        assertEquals(Triple(a, 400L, 1_000L), h.store.progressWrites.single())
        assertEquals(400, h.task(a).downloadedBytes)
    }

    @Test
    fun pauseKeepsTheLastReportedProgress() = runTest {
        val h = harness()
        val a = h.add("a.bin")
        runCurrent()
        h.engine.reported[a] = TransferSnapshot(a, downloadedBytes = 640, totalBytes = 1_000, speedBps = 10)
        advanceTimeBy(400)
        h.controller.pause(a)
        runCurrent()
        assertEquals(640, h.store.rows.getValue(a).downloadedBytes)
    }

    @Test
    fun diskFullIsReportedBeforeStarting() = runTest {
        val h = harness()
        h.platform.freeBytes = 10
        val a = h.add("big.iso", totalBytes = 5_000_000_000)
        runCurrent()
        assertEquals(TaskStatus.FAILED, h.status(a))
        assertEquals(ErrorCode.DISK_FULL, h.task(a).errorCode)
        assertTrue(h.engine.started.isEmpty())
    }

    @Test
    fun removeForgetsTheTaskAndAsksTheEngineToDeleteFiles() = runTest {
        val h = harness()
        val a = h.add("a.bin")
        runCurrent()
        h.controller.remove(a, deleteFiles = true)
        runCurrent()
        assertTrue(h.controller.tasks.value.none { it.id == a })
        assertFalse(h.store.rows.containsKey(a))
        assertEquals(listOf(a to true), h.engine.removed)
        assertEquals(1, h.platform.deleted.size)
    }

    @Test
    fun loweringTheLimitRequeuesTheNewestRunningTask() = runTest {
        val h = harness()
        val a = h.add("a.bin")
        val b = h.add("b.bin")
        runCurrent()
        h.settings.value = h.settings.value.copy(maxConcurrentTasks = 1)
        runCurrent()
        assertEquals(TaskStatus.RUNNING, h.status(a))
        assertEquals(TaskStatus.QUEUED, h.status(b))
        assertEquals(listOf(b), h.engine.paused)
    }

    @Test
    fun settingsAndThermalStateArePushedToEngines() = runTest {
        val h = harness(settings = ShuntSettings(maxDownloadKbps = 100, proxy = "socks5://127.0.0.1:1080", categorize = false))
        val config = h.engine.configs.last()
        assertEquals(100L * 1024, config.maxDownloadBps)
        assertEquals("socks5://127.0.0.1:1080", config.proxy)
        h.settings.value = h.settings.value.copy(maxDownloadKbps = 0)
        runCurrent()
        assertEquals(0L, h.engine.configs.last().maxDownloadBps)
    }

    @Test
    fun pauseAllAndResumeAll() = runTest {
        val h = harness()
        val a = h.add("a.bin")
        val b = h.add("b.bin")
        val c = h.add("c.bin")
        runCurrent()
        h.controller.pauseAll()
        runCurrent()
        assertTrue(listOf(a, b, c).all { h.status(it) == TaskStatus.PAUSED })
        assertTrue(h.controller.activity.value.paused == 3 && !h.controller.activity.value.needsHost)
        h.controller.resumeAll()
        runCurrent()
        assertEquals(listOf(TaskStatus.RUNNING, TaskStatus.RUNNING, TaskStatus.QUEUED), listOf(a, b, c).map(h::status))
        assertTrue(h.controller.activity.value.needsHost)
    }

    @Test
    fun torrentSeedsAfterDownloadWhenEnabled() = runTest {
        val engine = FakeEngine(setOf(TaskKind.HTTP, TaskKind.TORRENT))
        val h = harness(
            engine = engine,
            settings = ShuntSettings(maxConcurrentTasks = 1, categorize = false, seedAfterDownload = true),
        )
        val id = h.add("Linux ISO", kind = TaskKind.TORRENT, url = "https://example.com/linux.torrent")
        runCurrent()
        assertEquals(h.root.path, engine.started.single().outputPath)
        assertTrue(engine.started.single().seed)
        val folder = File(h.root, "Linux ISO").apply { mkdirs(); File(this, "a.iso").writeText("iso") }
        engine.events.emit(EngineEvent.Completed(id, listOf(folder.path), totalBytes = 3))
        runCurrent()
        assertEquals(TaskStatus.SEEDING, h.status(id))
        assertTrue(h.task(id).completedAt != null)

        engine.events.emit(EngineEvent.Completed(id, listOf(folder.path), totalBytes = 3))
        runCurrent()
        assertEquals(1, h.platform.completed.size)

        h.controller.pause(id)
        runCurrent()
        assertEquals(TaskStatus.PAUSED, h.status(id))
        h.controller.resume(id)
        runCurrent()
        assertEquals(TaskStatus.SEEDING, h.status(id))
        assertTrue(engine.started.last().seed)
    }

    @Test
    fun finishedTorrentPublishesItsOwnRootNotTheSharedSaveDirectory() = runTest {
        val engine = FakeEngine(setOf(TaskKind.HTTP, TaskKind.TORRENT))
        val h = harness(engine = engine, settings = ShuntSettings(maxConcurrentTasks = 1, categorize = false))
        val id = h.add("Linux ISO", kind = TaskKind.TORRENT, url = "https://example.com/linux.torrent")
        runCurrent()
        val neighbour = File(h.root, "other.bin.shunt.part").apply { writeText("partial") }
        val folder = File(h.root, "Linux ISO").apply { mkdirs(); File(this, "a.iso").writeText("iso") }
        // The real engine reports its save directory, which other tasks share.
        engine.events.emit(EngineEvent.Completed(id, listOf(h.root.path), totalBytes = 3))
        runCurrent()
        assertEquals(TaskStatus.COMPLETED, h.status(id))
        assertEquals(listOf(folder.path), h.platform.finalized)
        assertEquals("Linux ISO", h.task(id).fileName)
        assertEquals(h.root.path, h.task(id).directory)
        assertTrue(neighbour.exists())
    }

    @Test
    fun refreshParksTheTaskFreesItsSlotAndRestoresItWhenRefused() = runTest {
        val h = harness(settings = ShuntSettings(maxConcurrentTasks = 1, categorize = false, pauseOnMetered = false))
        val a = h.add("a.bin")
        val b = h.add("b.bin")
        runCurrent()
        assertEquals(TaskStatus.RUNNING, h.status(a))
        val gate = CompletableDeferred<Unit>()
        h.engine.refreshGate = gate
        h.engine.refreshOutcome = RefreshOutcome.Mismatch("different file")
        val outcome = backgroundScope.async { h.controller.refreshLink(a, RequestContext("https://mirror.example.com/a.bin")) }
        runCurrent()
        assertEquals(TaskStatus.PAUSED, h.status(a))
        assertEquals(TaskStatus.RUNNING, h.status(b))

        gate.complete(Unit)
        runCurrent()
        assertTrue(outcome.await() is RefreshOutcome.Mismatch)
        assertEquals(TaskStatus.QUEUED, h.status(a))
        assertEquals("https://example.com/a.bin", h.task(a).request.url)
    }

    @Test
    fun queueDoesNotStartATaskWhileItsLinkIsBeingRefreshed() = runTest {
        val h = harness()
        val a = h.add("a.bin")
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        h.engine.refreshGate = gate
        val fresh = RequestContext("https://cdn.example.com/a.bin?sig=new")
        val outcome = backgroundScope.async { h.controller.refreshLink(a, fresh) }
        runCurrent()
        h.controller.resume(a)
        runCurrent()
        assertEquals(1, h.engine.started.size)

        gate.complete(Unit)
        runCurrent()
        assertEquals(RefreshOutcome.Accepted, outcome.await())
        assertEquals(TaskStatus.RUNNING, h.status(a))
        assertEquals(fresh.url, h.engine.started.last().request.url)
        assertEquals(2, h.engine.started.size)
    }

    @Test
    fun lateNetworkFailureOfAnEarlierRunIsIgnored() = runTest {
        val h = harness()
        val a = h.add("a.bin")
        runCurrent()
        h.engine.events.emit(EngineEvent.Failed(a, ErrorCode.NETWORK, "socket closed"))
        runCurrent()
        h.network.value = NetworkState.Offline
        runCurrent()
        h.network.value = NetworkState.Unmetered
        runCurrent()
        assertEquals(TaskStatus.RUNNING, h.status(a))
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(TaskStatus.RUNNING, h.status(a))
        assertNull(h.task(a).errorCode)
    }

    @Test
    fun startFailureOfASupersededRunIsIgnored() = runTest {
        val engine = FakeEngine()
        val h = harness(engine = engine)
        val gate = CompletableDeferred<Unit>()
        engine.startGate = gate
        engine.startFailures += ShuntException(ErrorCode.IO, "stale")
        val a = h.add("a.bin")
        runCurrent()
        h.controller.pause(a)
        h.controller.resume(a)
        runCurrent()
        gate.complete(Unit)
        runCurrent()
        assertEquals(TaskStatus.RUNNING, h.status(a))
        assertNull(h.task(a).errorCode)
        assertEquals(listOf(a), engine.startedIds())
    }

    @Test
    fun postProcessingProgressIsNotPersistedAsDownloadedBytes() = runTest {
        val engine = FakeEngine(setOf(TaskKind.HTTP, TaskKind.HLS))
        val h = harness(engine = engine)
        val gate = CompletableDeferred<Unit>()
        h.platform.remuxGate = gate
        val id = h.add("show.m3u8", kind = TaskKind.HLS, url = "https://example.com/show.m3u8", totalBytes = -1)
        runCurrent()
        val video = File(h.root, "v.ts").apply { writeText("video") }.path
        engine.events.emit(EngineEvent.Completed(id, listOf(video), totalBytes = 5_000, container = "ts"))
        runCurrent()
        assertEquals(TaskStatus.POSTPROCESSING, h.status(id))
        advanceTimeBy(4_000)
        assertEquals(50, h.controller.snapshots.value.getValue(id).downloadedBytes)
        assertTrue(h.store.progressWrites.none { it.first == id })
        assertEquals(5_000, h.store.rows.getValue(id).downloadedBytes)
        gate.complete(Unit)
        runCurrent()
        assertEquals(TaskStatus.COMPLETED, h.status(id))
    }

    @Test
    fun removingDuringPublishDeletesThePublishedCopy() = runTest {
        val h = harness()
        val publicDir = File(h.root, "public")
        h.platform.publishDir = publicDir
        h.platform.publishGate = CompletableDeferred()
        val a = h.add("a.bin")
        runCurrent()
        File(h.task(a).finalPath).writeText("payload")
        h.engine.events.emit(EngineEvent.Completed(a, listOf(h.task(a).finalPath), 7))
        runCurrent()
        assertTrue(File(publicDir, "a.bin").exists())

        h.controller.remove(a, deleteFiles = true)
        runCurrent()
        assertEquals(listOf(File(publicDir, "a.bin").path), h.platform.deleted)
        assertFalse(File(publicDir, "a.bin").exists())
        assertTrue(h.platform.completed.isEmpty())
    }

    @Test
    fun importsAreNotPrunedWhenTasksCouldNotBeLoaded() = runTest {
        val h = harness(loadFailure = IllegalStateException("database locked"))
        runCurrent()
        assertTrue(h.platform.prunes.isEmpty())
        assertTrue(h.controller.restored.value)
        assertEquals("restore", h.platform.errors.single().first)
        h.platform.errors.clear()
    }

    @Test
    fun sameNamedTorrentRootsGetWrapperFoldersOfTheirOwn() = runTest {
        val engine = FakeTorrentEngine()
        val h = harness(engine = engine, settings = ShuntSettings(maxConcurrentTasks = 4, categorize = false))
        File(h.root, "Docs Pack").mkdirs()
        val existing = h.add("Docs Pack", kind = TaskKind.TORRENT, url = "https://example.com/docs.torrent")
        val first = h.add("Linux ISO", kind = TaskKind.TORRENT, url = "https://example.com/a.torrent")
        val second = h.add("Linux ISO", kind = TaskKind.TORRENT, url = "https://example.com/b.torrent")
        val third = h.add("Linux ISO", kind = TaskKind.TORRENT, url = "https://example.com/c.torrent")
        runCurrent()
        assertEquals(File(h.root, "Docs Pack (1)").path, h.task(existing).directory)
        assertEquals(h.root.path, h.task(first).directory)
        assertEquals(File(h.root, "Linux ISO (1)").path, h.task(second).directory)
        assertEquals(File(h.root, "Linux ISO (2)").path, h.task(third).directory)
        assertEquals(listOf("Docs Pack", "Linux ISO", "Linux ISO", "Linux ISO"), listOf(existing, first, second, third).map { h.task(it).fileName })
        assertEquals(listOf(existing, first, second, third).map { h.task(it).directory }, engine.started.map { it.outputPath })
        // A plain file may not take a name that is another task's wrapper folder either.
        assertEquals("Linux ISO (3)", h.task(h.add("Linux ISO (1)")).fileName)
    }

    @Test
    fun removingATorrentDeletesOnlyItsOwnRootAndItsEmptyWrapper() = runTest {
        val engine = FakeTorrentEngine()
        val h = harness(engine = engine, settings = ShuntSettings(maxConcurrentTasks = 4, categorize = false))
        val first = h.add("Linux ISO", kind = TaskKind.TORRENT, url = "https://example.com/a.torrent")
        val second = h.add("Linux ISO", kind = TaskKind.TORRENT, url = "https://example.com/b.torrent")
        runCurrent()
        val firstFile = File(h.root, "Linux ISO/a.iso").apply { parentFile!!.mkdirs(); writeText("a") }
        val userFile = File(h.root, "notes.txt").apply { writeText("mine") }
        val wrapper = File(h.task(second).directory)
        File(wrapper, "Linux ISO/b.iso").apply { parentFile!!.mkdirs(); writeText("b") }

        h.controller.remove(second, deleteFiles = true)
        runCurrent()
        assertEquals(listOf(File(wrapper, "Linux ISO").path), h.platform.deleted)
        assertFalse(wrapper.exists())
        assertTrue(firstFile.exists())
        assertTrue(userFile.exists())

        h.controller.remove(first, deleteFiles = true)
        runCurrent()
        assertFalse(File(h.root, "Linux ISO").exists())
        assertTrue(userFile.exists())
        assertTrue(h.root.isDirectory)
        assertEquals(listOf(wrapper.path), h.platform.emptied)
    }

    @Test
    fun removingATorrentButKeepingFilesKeepsItsWrapper() = runTest {
        val engine = FakeTorrentEngine()
        val h = harness(engine = engine, settings = ShuntSettings(maxConcurrentTasks = 4, categorize = false))
        File(h.root, "Linux ISO").mkdirs()
        val id = h.add("Linux ISO", kind = TaskKind.TORRENT, url = "https://example.com/a.torrent")
        runCurrent()
        val payload = File(h.task(id).finalPath, "a.iso").apply { parentFile!!.mkdirs(); writeText("a") }
        h.controller.remove(id, deleteFiles = false)
        runCurrent()
        assertTrue(payload.exists())
        assertTrue(h.platform.deleted.isEmpty())
        assertTrue(h.platform.emptied.isEmpty())
    }

    @Test
    fun torrentNameIsTheEnginesRootVerbatim() = runTest {
        val engine = FakeTorrentEngine()
        val h = harness(engine = engine, settings = ShuntSettings(maxConcurrentTasks = 2, categorize = true))
        val root = "Show: S01 <1080p>"
        engine.probeResult = { ProbeResult(TaskKind.TORRENT, it, root, 10, true) }
        val probed = h.controller.probe(
            IntakeRequest(RequestContext("https://example.com/get/show.torrent"), suggestedFileName = "show.torrent"),
        )
        assertEquals(root, probed.fileName)
        val id = h.controller.enqueue(NewTaskSpec(probe = probed, fileName = "edited.torrent", directory = "", connections = 1))
        runCurrent()
        assertEquals(root, h.task(id).fileName)
        assertEquals(File(h.root, "Other").path, h.task(id).directory)

        engine.events.emit(EngineEvent.MetadataChanged(id, 10, fileName = "$root v2"))
        runCurrent()
        assertEquals("$root v2", h.task(id).fileName)
        val folder = File(h.task(id).finalPath).apply { mkdirs(); File(this, "e01.mkv").writeText("x") }
        engine.events.emit(EngineEvent.Completed(id, listOf(h.task(id).directory), totalBytes = 1))
        runCurrent()
        assertEquals(TaskStatus.COMPLETED, h.status(id))
        assertEquals(listOf(folder.path), h.platform.finalized)
    }

    @Test
    fun restoreFinishesPayloadsThatWereAlreadyCompleteInsteadOfDownloadingAgain() = runTest {
        val dir = temp.newFolder()
        File(dir, "done.bin").writeText("abc")
        File(dir, "partial.bin.shunt.part").writeText("ab")
        File(dir, "short.bin").writeText("ab")
        File(dir, "requeued.bin").writeText("abc")
        fun stored(id: String, status: TaskStatus, order: Long, checksum: String? = null) = DownloadTask(
            id = id, kind = TaskKind.HTTP, request = RequestContext("https://example.com/$id"), fileName = "$id.bin",
            directory = dir.path, status = status, totalBytes = 3, downloadedBytes = 2, expectedChecksum = checksum,
            queueOrder = order,
        )
        val md5OfAbc = "md5:900150983cd24fb0d6963f7d28e17f72"
        val h = harness(
            stored = listOf(
                stored("done", TaskStatus.RUNNING, 1, md5OfAbc),
                stored("partial", TaskStatus.RUNNING, 2),
                stored("short", TaskStatus.POSTPROCESSING, 3),
                stored("requeued", TaskStatus.QUEUED, 4),
            ),
            settings = ShuntSettings(maxConcurrentTasks = 4, categorize = false, pauseOnMetered = false),
        )
        runCurrent()
        assertEquals(TaskStatus.COMPLETED, h.status("done"))
        assertEquals(md5OfAbc, h.task("done").actualChecksum)
        assertEquals(TaskStatus.COMPLETED, h.store.rows.getValue("done").status)
        assertEquals(TaskStatus.COMPLETED, h.status("requeued"))
        assertEquals(setOf("done", "requeued"), h.platform.completed.map { it.id }.toSet())
        // A partial file, or a size that does not match, means the engine still has work to do.
        assertEquals(listOf("partial", "short"), h.engine.startedIds())
    }

    @Test
    fun restoreFinishesAStreamWhoseOutputWasAlreadyRemuxed() = runTest {
        val engine = FakeEngine(setOf(TaskKind.HTTP, TaskKind.HLS))
        val dir = temp.newFolder()
        File(dir, "show.mp4").writeText("remuxed")
        val task = DownloadTask(
            id = "s", kind = TaskKind.HLS, request = RequestContext("https://example.com/show.m3u8"), fileName = "show.mp4",
            directory = dir.path, status = TaskStatus.POSTPROCESSING, totalBytes = 5_000, downloadedBytes = 5_000,
        )
        val h = harness(stored = listOf(task), engine = engine)
        runCurrent()
        assertEquals(TaskStatus.COMPLETED, h.status("s"))
        assertTrue(h.platform.remuxed.isEmpty())
        assertTrue(engine.started.isEmpty())
        assertEquals(7, h.task("s").totalBytes)
    }

    @Test
    fun movedPayloadIsPersistedBeforeThePrivateCopyGoesAndARestartFinishesThere() = runTest {
        val h = harness()
        val publicDir = File(h.root, "public")
        h.platform.publishDir = publicDir
        val a = h.add("a.bin")
        runCurrent()
        val privateFile = File(h.task(a).finalPath).apply { writeText("payload") }
        var rowAtMove: DownloadTask? = null
        var privateKeptAtMove = false
        h.platform.afterMoved = {
            rowAtMove = h.store.rows.getValue(a)
            privateKeptAtMove = privateFile.exists()
        }
        h.engine.events.emit(EngineEvent.Completed(a, listOf(privateFile.path), 7))
        runCurrent()
        val row = rowAtMove!!
        assertTrue(privateKeptAtMove)
        assertEquals(publicDir.path, row.directory)
        assertEquals(TaskStatus.POSTPROCESSING, row.status)
        assertEquals(TaskStatus.COMPLETED, h.status(a))

        // The process dies right after the private copy was deleted: the row points at the public file.
        val restarted = harness(stored = listOf(row))
        runCurrent()
        assertEquals(TaskStatus.COMPLETED, restarted.status(a))
        assertEquals(File(publicDir, "a.bin").path, restarted.task(a).finalPath)
        assertTrue(restarted.engine.started.isEmpty())
    }

    @Test
    fun webmStreamIsRenamedUnderTheNamingRules() = runTest {
        val engine = FakeEngine(setOf(TaskKind.HTTP, TaskKind.DASH))
        val h = harness(engine = engine)
        File(h.root, "clip.webm").writeText("someone else's")
        h.add("clip (1).webm")
        val id = h.add("clip.mpd", kind = TaskKind.DASH, url = "https://example.com/clip.mpd", totalBytes = -1)
        runCurrent()
        assertEquals("clip.mp4", h.task(id).fileName)
        val video = File(h.root, "v.webm").apply { writeText("v") }.path
        engine.events.emit(EngineEvent.Completed(id, listOf(video), totalBytes = 1, container = "webm"))
        runCurrent()
        assertEquals(TaskStatus.COMPLETED, h.status(id))
        assertEquals("clip (2).webm", h.task(id).fileName)
        assertEquals("clip (2).webm", h.store.rows.getValue(id).fileName)
        assertEquals("someone else's", File(h.root, "clip.webm").readText())
    }

    @Test
    fun finishedTorrentStaysLoadedAndUnpublishedWhileAPlayerStreamsIt() = runTest {
        val engine = FakeTorrentEngine()
        val h = harness(engine = engine, settings = ShuntSettings(maxConcurrentTasks = 1, categorize = false))
        val publicDir = File(h.root, "public")
        h.platform.publishDir = publicDir
        val id = h.add("Movie", kind = TaskKind.TORRENT, url = "https://example.com/movie.torrent")
        runCurrent()
        File(h.root, "Movie/movie.mkv").apply { parentFile!!.mkdirs(); writeText("film") }
        engine.streaming += id
        engine.events.emit(EngineEvent.Completed(id, listOf(h.root.path), totalBytes = 4))
        runCurrent()
        assertEquals(TaskStatus.COMPLETED, h.status(id))
        val finishedAt = h.task(id).completedAt
        assertTrue(finishedAt != null)
        assertEquals(TaskStatus.POSTPROCESSING, h.store.rows.getValue(id).status)
        assertTrue(engine.paused.isEmpty())
        assertTrue(h.platform.finalized.isEmpty())
        assertTrue(h.controller.activity.value.needsHost)
        assertEquals(1, h.controller.activity.value.streaming)

        advanceTimeBy(10_000)
        assertTrue(engine.paused.isEmpty())
        engine.streaming -= id
        advanceTimeBy(3_500)
        runCurrent()
        assertEquals(listOf(id), engine.paused)
        assertEquals(listOf(File(h.root, "Movie").path), h.platform.finalized)
        assertEquals(TaskStatus.COMPLETED, h.store.rows.getValue(id).status)
        assertEquals(publicDir.path, h.task(id).directory)
        assertEquals(finishedAt, h.task(id).completedAt)
        assertFalse(h.controller.activity.value.needsHost)
    }

    @Test
    fun removingATorrentThatIsStillStreamedEndsTheWait() = runTest {
        val engine = FakeTorrentEngine()
        val h = harness(engine = engine, settings = ShuntSettings(maxConcurrentTasks = 1, categorize = false))
        val id = h.add("Movie", kind = TaskKind.TORRENT, url = "https://example.com/movie.torrent")
        runCurrent()
        File(h.root, "Movie/movie.mkv").apply { parentFile!!.mkdirs(); writeText("film") }
        engine.streaming += id
        engine.events.emit(EngineEvent.Completed(id, listOf(h.root.path), totalBytes = 4))
        runCurrent()
        h.controller.remove(id, deleteFiles = false)
        runCurrent()
        assertTrue(h.controller.tasks.value.none { it.id == id })
        assertEquals(0, h.controller.activity.value.streaming)
        advanceTimeBy(10_000)
        assertTrue(h.platform.finalized.isEmpty())
        assertEquals(listOf(id to false), engine.removed)
    }

    @Test
    fun importsArePrunedAgainstStoredTasksAfterRestore() = runTest {
        val stored = DownloadTask(
            id = "t", kind = TaskKind.TORRENT, request = RequestContext("/data/imports/x.torrent"), fileName = "x",
            directory = "/tmp", status = TaskStatus.PAUSED,
        )
        val h = harness(stored = listOf(stored))
        runCurrent()
        assertEquals(listOf(setOf("/data/imports/x.torrent")), h.platform.prunes)
    }
}
