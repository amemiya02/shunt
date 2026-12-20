package app.shunt.engine.torrent

import app.shunt.engine.EngineConfig
import app.shunt.engine.EngineEvent
import app.shunt.engine.EngineTaskSpec
import app.shunt.model.RequestContext
import app.shunt.model.TaskKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.libtorrent4j.TorrentBuilder
import org.libtorrent4j.swig.add_torrent_params
import org.libtorrent4j.swig.error_code
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/**
 * Two real libtorrent sessions on 127.0.0.1, one seeding generated files to the other, using libtorrent4j's
 * desktop native library. Skipped on hosts libtorrent4j ships no desktop library for.
 */
class TorrentEngineIntegrationTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val engines = mutableListOf<TorrentEngine>()

    private lateinit var seedRoot: File
    private lateinit var torrentFile: File
    private lateinit var fileA: ByteArray
    private lateinit var fileB: ByteArray

    @Before
    fun setUp() {
        val lib = System.getProperty("libtorrent4j.jni.path")
        assumeTrue("no libtorrent4j desktop library for this host", lib != null && File(lib).isFile)
        seedRoot = tmp.newFolder("seed")
        val pack = File(seedRoot, "pack").apply { mkdirs() }
        val random = Random(42)
        fileA = random.nextBytes(8 * 1024 * 1024)
        fileB = random.nextBytes(1024 * 1024 + 123)
        File(pack, "a.bin").writeBytes(fileA)
        File(pack, "b.bin").writeBytes(fileB)
        val bencoded = TorrentBuilder().path(pack).pieceSize(64 * 1024).generate().entry().bencode()
        torrentFile = File(tmp.root, "pack.torrent").apply { writeBytes(bencoded) }
    }

    @After
    fun tearDown() = runBlocking {
        scope.cancel()
        // Unload everything so each session stops and its native resources are released.
        engines.forEach { engine -> engine.snapshots().forEach { engine.pause(it.taskId) } }
        withTimeout(15_000) { while (engines.any { it.isSessionRunning }) delay(50) }
    }

    private class Recorder {
        val events = CopyOnWriteArrayList<EngineEvent>()

        fun find(type: Class<out EngineEvent>, taskId: String, after: Int): EngineEvent? =
            events.drop(after).firstOrNull { type.isInstance(it) && it.taskId == taskId }

        suspend inline fun <reified T : EngineEvent> await(taskId: String, after: Int = 0, timeoutMs: Long = 60_000): T =
            withTimeout(timeoutMs) {
                var found = find(T::class.java, taskId, after)
                while (found == null) {
                    delay(20)
                    found = find(T::class.java, taskId, after)
                }
                found as T
            }
    }

    private fun engine(name: String): Pair<TorrentEngine, Recorder> {
        val engine = TorrentEngine(File(tmp.root, "$name-cache"), "127.0.0.1:0", idleStopDelayMs = 300)
        engine.configure(EngineConfig(torrentDht = false))
        val recorder = Recorder()
        scope.launch { engine.events.collect { recorder.events += it } }
        engines += engine
        return engine to recorder
    }

    private fun spec(
        id: String,
        url: String,
        output: File,
        selected: List<Int>? = null,
        sequential: Boolean = false,
        seed: Boolean = false,
    ) = EngineTaskSpec(
        taskId = id,
        kind = TaskKind.TORRENT,
        request = RequestContext(url),
        outputPath = output.path,
        stateDir = File(tmp.root, "state-$id").path,
        selectedFiles = selected,
        sequential = sequential,
        seed = seed,
    )

    private suspend fun startSeeder(): Pair<TorrentEngine, Int> {
        val (seeder, events) = engine("seeder")
        seeder.start(spec("seed", torrentFile.path, seedRoot, seed = true))
        val done = events.await<EngineEvent.Completed>("seed")
        assertEquals((fileA.size + fileB.size).toLong(), done.totalBytes)
        val port = seeder.listenPort()
        assertTrue(port > 0)
        return seeder to port
    }

    @Test
    fun downloadsSelectedFileWhileStreamingThenPausesResumesAndRemoves() = runBlocking {
        val (_, seedPort) = startSeeder()
        val (leecher, events) = engine("leecher")

        val probe = leecher.probe(RequestContext(torrentFile.path))
        assertEquals(TaskKind.TORRENT, probe.kind)
        assertEquals("pack", probe.fileName)
        assertEquals((fileA.size + fileB.size).toLong(), probe.totalBytes)
        val entryA = probe.torrentFiles.single { it.path == "pack/a.bin" }
        val entryB = probe.torrentFiles.single { it.path == "pack/b.bin" }
        assertEquals(fileA.size.toLong(), entryA.size)
        assertEquals(fileB.size.toLong(), entryB.size)

        val downloads = tmp.newFolder("downloads")
        val dl = spec("dl", torrentFile.path, downloads, selected = listOf(entryA.index), sequential = true)
        leecher.start(dl)
        val metadata = events.await<EngineEvent.MetadataChanged>("dl")
        assertEquals(fileA.size.toLong(), metadata.totalBytes)
        assertEquals("pack", metadata.fileName)
        assertNull("unselected files are not streamable", leecher.streamUrl("dl", entryB.index))

        // The player asks for bytes before any peer is connected: the read must block, then complete.
        val streamUrl = leecher.streamUrl("dl", entryA.index)
        assertNotNull(streamUrl)
        val rangeStart = 3_000_000
        val rangeEnd = 5_500_000
        val streamed = scope.async(Dispatchers.IO) {
            val connection = URL(streamUrl).openConnection() as HttpURLConnection
            connection.setRequestProperty("Range", "bytes=$rangeStart-$rangeEnd")
            connection.readTimeout = 60_000
            Triple(connection.responseCode, connection.getHeaderField("Content-Range"), connection.inputStream.use { it.readBytes() })
        }
        delay(500)
        assertFalse("read must wait for pieces", streamed.isCompleted)

        leecher.connectPeer("dl", "127.0.0.1", seedPort)
        var sawPeer = false
        val completed = withTimeout(60_000) {
            var done = events.find(EngineEvent.Completed::class.java, "dl", 0)
            while (done == null) {
                if (!sawPeer) sawPeer = leecher.peers("dl").any { it.address == "127.0.0.1:$seedPort" }
                delay(5)
                done = events.find(EngineEvent.Completed::class.java, "dl", 0)
            }
            done as EngineEvent.Completed
        }
        assertEquals(listOf(downloads.path), completed.artifacts)
        assertEquals(fileA.size.toLong(), completed.totalBytes)
        assertTrue("peer list showed the seeder while downloading", sawPeer)

        val (status, contentRange, body) = streamed.await()
        assertEquals(206, status)
        assertEquals("bytes $rangeStart-$rangeEnd/${fileA.size}", contentRange)
        assertArrayEquals(fileA.copyOfRange(rangeStart, rangeEnd + 1), body)

        assertArrayEquals(fileA, File(downloads, "pack/a.bin").readBytes())
        assertFalse("unselected file must not be created", File(downloads, "pack/b.bin").exists())

        withTimeout(10_000) {
            while (leecher.snapshots().none { it.taskId == "dl" && it.downloadedBytes == fileA.size.toLong() }) delay(50)
        }
        val snapshot = leecher.snapshots().single { it.taskId == "dl" }
        assertEquals(fileA.size.toLong(), snapshot.totalBytes)
        assertEquals(0L, snapshot.etaSeconds)
        val pieces = snapshot.pieces
        assertNotNull(pieces)
        assertTrue(pieces!!.total in 1..PieceMath.MAX_BITMAP)
        assertTrue("file B's pieces stay missing", pieces.done in 1 until pieces.total)

        // The POSIX back end runs no disk thread pool; the mmap one reports its threads here.
        val stats = leecher.sessionStats()
        assertTrue(stats.containsKey("disk.num_running_threads"))
        assertEquals(0L, stats["disk.num_running_threads"])

        leecher.pause("dl")
        assertTrue(TaskState.resumeFile(dl.stateDir).isFile)
        assertTrue(leecher.snapshots().none { it.taskId == "dl" })
        assertNull(leecher.streamUrl("dl", entryA.index))

        // Resuming from fast-resume data needs no peer: the file is already complete.
        val before = events.events.size
        leecher.start(dl)
        events.await<EngineEvent.Completed>("dl", after = before, timeoutMs = 20_000)
        leecher.start(dl)
        events.await<EngineEvent.Completed>("dl", after = before + 1, timeoutMs = 5_000)

        leecher.remove(dl, deleteFiles = true)
        assertFalse(File(downloads, "pack").exists())
        assertFalse(File(dl.stateDir).exists())
        assertTrue(downloads.isDirectory)
        withTimeout(10_000) { while (leecher.isSessionRunning) delay(50) }
    }

    @Test
    fun magnetProbeFetchesMetadataFromPeersAndCachesIt() = runBlocking {
        val (_, seedPort) = startSeeder()
        val (leecher, events) = engine("magnet")
        val ec = error_code()
        val params = add_torrent_params.load_torrent_file(torrentFile.path, ec)
        val v1 = params.getInfo_hashes().getV1().to_hex()
        val magnet = "magnet:?xt=urn:btih:$v1&dn=pack&x.pe=127.0.0.1:$seedPort"

        val probe = leecher.probe(RequestContext(magnet))
        assertEquals("pack", probe.fileName)
        assertEquals(magnet, probe.request.url)
        assertEquals(setOf("pack/a.bin", "pack/b.bin"), probe.torrentFiles.map { it.path }.toSet())
        assertTrue(File(tmp.root, "magnet-cache/meta/$v1.torrent").isFile)
        assertFalse("probe must not write payload", File(tmp.root, "magnet-cache/probe/$v1").exists())

        // A second probe is answered from the cache.
        assertEquals(probe.torrentFiles, leecher.probe(RequestContext(magnet)).torrentFiles)

        val downloads = tmp.newFolder("magnet-downloads")
        val indexB = probe.torrentFiles.single { it.path == "pack/b.bin" }.index
        val task = spec("m", magnet, downloads, selected = listOf(indexB))
        leecher.start(task)
        val done = events.await<EngineEvent.Completed>("m")
        assertEquals(fileB.size.toLong(), done.totalBytes)
        assertArrayEquals(fileB, File(downloads, "pack/b.bin").readBytes())
        assertFalse(File(downloads, "pack/a.bin").exists())

        leecher.remove(task, deleteFiles = false)
        assertTrue("payload is kept when not deleting files", File(downloads, "pack/b.bin").isFile)
        assertFalse(File(task.stateDir).exists())
    }

    @Test
    fun unwritableSaveDirectoryFailsTheTask() = runBlocking {
        val (_, seedPort) = startSeeder()
        val (leecher, events) = engine("readonly")
        val locked = tmp.newFolder("locked")
        assertTrue(locked.setWritable(false, false))
        try {
            leecher.start(spec("ro", torrentFile.path, locked))
            leecher.connectPeer("ro", "127.0.0.1", seedPort)
            val failed = events.await<EngineEvent.Failed>("ro", timeoutMs = 30_000)
            assertEquals(app.shunt.model.ErrorCode.PERMISSION, failed.code)
            assertTrue(leecher.snapshots().none { it.taskId == "ro" })
            assertTrue("failure saves resume data for a later retry", TaskState.resumeFile(File(tmp.root, "state-ro").path).isFile)
        } finally {
            locked.setWritable(true, false)
        }
    }

    @Test
    fun acceptsTorrentSourcesOnly() {
        val (engine, _) = engine("accepts")
        assertTrue(engine.accepts("magnet:?xt=urn:btih:dd8255ecdc7ca55fb0bbf81323d87062db1f6d1c"))
        assertTrue(engine.accepts(torrentFile.path))
        assertTrue(engine.accepts("https://example.org/a.torrent"))
        assertFalse(engine.accepts("https://example.org/a.mp4"))
        assertEquals(setOf(TaskKind.TORRENT), engine.kinds)
        assertFalse("no session until there is work", engine.isSessionRunning)
    }
}
