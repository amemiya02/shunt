package app.shunt.engine.torrent

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

class StreamServerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val pieceLength = 1024
    private val fileOffset = 700L
    private lateinit var payload: ByteArray
    private lateinit var file: File
    private val present = ConcurrentHashMap.newKeySet<Int>()
    private val focused = CopyOnWriteArrayList<IntRange>()
    private val closed = AtomicInteger()
    private lateinit var server: StreamServer

    private inner class FakeStream : PieceStream {
        override val file get() = this@StreamServerTest.file
        override val fileName = "clip.mp4"
        override val size get() = payload.size.toLong()
        override val fileOffset = this@StreamServerTest.fileOffset
        override val pieceLength = this@StreamServerTest.pieceLength
        override val isValid = true

        override fun awaitPiece(piece: Int, timeoutMs: Long): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            while (piece !in present) {
                if (System.nanoTime() > deadline) return false
                Thread.sleep(5)
            }
            return true
        }

        override fun focus(window: IntRange) {
            focused += window
        }

        override fun close() {
            closed.incrementAndGet()
        }
    }

    @Before
    fun setUp() {
        payload = Random(7).nextBytes(10_000)
        file = tmp.newFile("clip.mp4").apply { writeBytes(payload) }
        server = StreamServer({ taskId, index -> if (taskId == "t1" && index == 0) FakeStream() else null })
    }

    @After
    fun tearDown() {
        server.stop()
    }

    private class Response(val status: Int, val headers: Map<String, String>, val body: ByteArray)

    private fun request(path: String, method: String = "GET", vararg extra: String): Response {
        Socket("127.0.0.1", server.port()).use { socket ->
            socket.soTimeout = 10_000
            val head = buildString {
                append("$method $path HTTP/1.1\r\nHost: 127.0.0.1\r\n")
                extra.forEach { append(it).append("\r\n") }
                append("\r\n")
            }
            socket.getOutputStream().apply { write(head.toByteArray()); flush() }
            return parse(socket.getInputStream())
        }
    }

    private fun parse(input: InputStream): Response {
        val raw = ByteArrayOutputStream()
        input.copyTo(raw)
        val bytes = raw.toByteArray()
        val split = (0 until bytes.size - 3).first {
            bytes[it] == '\r'.code.toByte() && bytes[it + 1] == '\n'.code.toByte() &&
                bytes[it + 2] == '\r'.code.toByte() && bytes[it + 3] == '\n'.code.toByte()
        }
        val lines = String(bytes, 0, split, Charsets.ISO_8859_1).split("\r\n")
        val status = lines.first().split(' ')[1].toInt()
        val headers = lines.drop(1).associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        return Response(status, headers, bytes.copyOfRange(split + 4, bytes.size))
    }

    private fun url(index: Int = 0, task: String = "t1") =
        StreamPaths.build(server.port(), server.token, task, index, "clip.mp4").substringAfter(server.port().toString())

    private fun allPieces() = PieceMath.pieceSpan(fileOffset, 0, payload.size - 1L, pieceLength)

    @Test
    fun fullGetReturnsWholeFile() {
        present += allPieces()
        val response = request(url())
        assertEquals(200, response.status)
        assertEquals("video/mp4", response.headers["content-type"])
        assertEquals("bytes", response.headers["accept-ranges"])
        assertEquals(payload.size.toString(), response.headers["content-length"])
        assertArrayEquals(payload, response.body)
        assertEquals(1, closed.get())
    }

    @Test
    fun rangeRequestReturnsPartialContent() {
        present += allPieces()
        val response = request(url(), "GET", "Range: bytes=1000-2999")
        assertEquals(206, response.status)
        assertEquals("bytes 1000-2999/${payload.size}", response.headers["content-range"])
        assertEquals("2000", response.headers["content-length"])
        assertArrayEquals(payload.copyOfRange(1000, 3000), response.body)
    }

    @Test
    fun suffixRangeAndHead() {
        present += allPieces()
        val tail = request(url(), "GET", "Range: bytes=-10")
        assertArrayEquals(payload.copyOfRange(payload.size - 10, payload.size), tail.body)
        val head = request(url(), "HEAD", "Range: bytes=0-99")
        assertEquals(206, head.status)
        assertEquals("100", head.headers["content-length"])
        assertEquals(0, head.body.size)
    }

    @Test
    fun unsatisfiableRange() {
        val response = request(url(), "GET", "Range: bytes=20000-")
        assertEquals(416, response.status)
        assertEquals("bytes */${payload.size}", response.headers["content-range"])
    }

    @Test
    fun wrongTokenUnknownTaskAndMethodsAreRefused() {
        assertEquals(404, request("/nottoken/t1/0/clip.mp4").status)
        assertEquals(404, request(url(task = "other")).status)
        assertEquals(404, request(url(index = 3)).status)
        assertEquals(405, request(url(), "POST").status)
    }

    @Test
    fun readerBlocksUntilPiecesArriveAndFocusesAhead() {
        val start = 5000L
        val first = PieceMath.pieceAt(fileOffset, start, pieceLength)
        val last = PieceMath.pieceAt(fileOffset, payload.size - 1L, pieceLength)
        val feeder = Thread {
            Thread.sleep(300)
            for (piece in first..last) {
                present += piece
                Thread.sleep(20)
            }
        }
        feeder.start()
        val response = request(url(), "GET", "Range: bytes=$start-")
        feeder.join()
        assertEquals(206, response.status)
        assertArrayEquals(payload.copyOfRange(start.toInt(), payload.size), response.body)
        assertEquals(first..last, focused.first())
        assertTrue(focused.all { it.last == last })
        assertEquals(last - first + 1, focused.size)
    }
}
