package app.shunt.engine.torrent

import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** One file of a loaded torrent as seen by the stream server. */
internal interface PieceStream : Closeable {
    val file: File
    val fileName: String
    val size: Long
    /** Offset of the file in torrent byte space. */
    val fileOffset: Long
    val pieceLength: Int
    /** False once the task was paused, removed or failed. */
    val isValid: Boolean

    /** True when [piece] is present; otherwise blocks up to [timeoutMs] for it to arrive. */
    fun awaitPiece(piece: Int, timeoutMs: Long): Boolean

    /** Asks for [window] to be fetched first, earliest piece most urgently. */
    fun focus(window: IntRange)

    /** Drops every deadline and priority this stream asked for. */
    override fun close()
}

internal fun interface PieceStreamProvider {
    fun open(taskId: String, fileIndex: Int): PieceStream?
}

/**
 * Minimal HTTP/1.1 server on 127.0.0.1 that lets a media player read a torrent file while it downloads.
 * Every URL carries a per-process random token so other apps on the device cannot enumerate torrents.
 * One request per connection (`Connection: close`); `GET`/`HEAD` with a single byte range.
 */
internal class StreamServer(
    private val provider: PieceStreamProvider,
    val token: String = StreamPaths.newToken(),
) {
    private var server: ServerSocket? = null
    private val connections: MutableSet<Socket> = Collections.newSetFromMap(ConcurrentHashMap())
    private val workers = ThreadPoolExecutor(
        0, MAX_CONNECTIONS, 30, TimeUnit.SECONDS, SynchronousQueue(),
        object : java.util.concurrent.ThreadFactory {
            private val count = AtomicInteger()
            override fun newThread(r: Runnable) = Thread(r, "shunt-stream-${count.incrementAndGet()}").apply { isDaemon = true }
        },
    )

    @Synchronized
    fun port(): Int {
        server?.takeIf { !it.isClosed }?.let { return it.localPort }
        val socket = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        server = socket
        Thread({ acceptLoop(socket) }, "shunt-stream-accept").apply { isDaemon = true }.start()
        return socket.localPort
    }

    fun url(taskId: String, fileIndex: Int, name: String): String =
        StreamPaths.build(port(), token, taskId, fileIndex, name)

    @Synchronized
    fun stop() {
        bestEffort { server?.close() }
        server = null
        connections.forEach { bestEffort { it.close() } }
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            val client = try {
                socket.accept()
            } catch (_: IOException) {
                break
            }
            try {
                workers.execute { serve(client) }
            } catch (_: RejectedExecutionException) {
                bestEffort {
                    client.soTimeout = 1_000
                    client.getOutputStream().apply {
                        write(head(503, "Service Unavailable", mapOf("Content-Length" to "0")))
                        flush()
                    }
                }
                bestEffort { client.close() }
            }
        }
    }

    private fun serve(socket: Socket) {
        connections += socket
        try {
            socket.soTimeout = READ_TIMEOUT_MS
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val out = BufferedOutputStream(socket.getOutputStream(), BUFFER_SIZE)
            val request = readRequest(input) ?: return
            if (request.method != "GET" && request.method != "HEAD") {
                out.write(head(405, "Method Not Allowed", mapOf("Allow" to "GET, HEAD", "Content-Length" to "0")))
                out.flush()
                return
            }
            val route = StreamPaths.parse(request.target, token)
            val stream = route?.let { provider.open(it.taskId, it.fileIndex) }
            if (stream == null) {
                out.write(head(404, "Not Found", mapOf("Content-Length" to "0")))
                out.flush()
                return
            }
            stream.use { respond(it, request, socket, input, out) }
        } catch (_: IOException) {
            // Client went away or the task was unloaded mid-response.
        } catch (e: RuntimeException) {
            Log.w(TAG, "stream request failed", e)
        } finally {
            connections -= socket
            bestEffort { socket.close() }
        }
    }

    private fun respond(stream: PieceStream, request: Request, socket: Socket, input: InputStream, out: OutputStream) {
        val size = stream.size
        val common = linkedMapOf(
            "Content-Type" to MimeTypes.forName(stream.fileName),
            "Accept-Ranges" to "bytes",
            "Cache-Control" to "no-store",
        )
        val range = HttpRange.parse(request.headers["range"], size)
        if (range == RangeSpec.Unsatisfiable) {
            out.write(head(416, "Range Not Satisfiable", common + mapOf("Content-Range" to "bytes */$size", "Content-Length" to "0")))
            out.flush()
            return
        }
        val satisfiable = range as RangeSpec.Satisfiable?
        val start = satisfiable?.start ?: 0L
        val end = satisfiable?.endInclusive ?: (size - 1)
        val length = if (size == 0L) 0L else end - start + 1
        val headers = common + buildMap {
            put("Content-Length", length.toString())
            if (satisfiable != null) put("Content-Range", "bytes $start-$end/$size")
        }
        out.write(if (satisfiable != null) head(206, "Partial Content", headers) else head(200, "OK", headers))
        out.flush()
        if (request.method == "HEAD" || length == 0L) return
        pump(stream, start, end, socket, input, out)
    }

    private fun pump(stream: PieceStream, start: Long, end: Long, socket: Socket, input: InputStream, out: OutputStream) {
        val pieceLength = stream.pieceLength
        val lastPiece = PieceMath.pieceAt(stream.fileOffset, end, pieceLength)
        val windowSize = PieceMath.windowSize(pieceLength)
        val buffer = ByteArray(BUFFER_SIZE)
        var focused = -1
        var position = start
        var raf: RandomAccessFile? = null
        try {
            while (position <= end) {
                val piece = PieceMath.pieceAt(stream.fileOffset, position, pieceLength)
                if (piece != focused) {
                    stream.focus(PieceMath.window(piece, lastPiece, windowSize))
                    focused = piece
                }
                while (!stream.awaitPiece(piece, WAIT_SLICE_MS)) {
                    if (!stream.isValid) throw IOException("torrent unloaded")
                    if (clientGone(socket, input)) return
                }
                val until = minOf(end + 1, PieceMath.pieceEndInFile(stream.fileOffset, piece, pieceLength))
                val file = raf ?: RandomAccessFile(stream.file, "r").also { raf = it }
                file.seek(position)
                while (position < until) {
                    val n = file.read(buffer, 0, minOf(buffer.size.toLong(), until - position).toInt())
                    if (n < 0) throw IOException("unexpected end of ${stream.file}")
                    out.write(buffer, 0, n)
                    position += n
                }
                out.flush()
            }
        } finally {
            bestEffort { raf?.close() }
        }
    }

    /** A blocked reader has no other way to notice that the player hung up (e.g. it seeked elsewhere). */
    private fun clientGone(socket: Socket, input: InputStream): Boolean {
        val previous = socket.soTimeout
        return try {
            socket.soTimeout = 1
            input.read() == -1
        } catch (_: SocketTimeoutException) {
            false
        } catch (_: IOException) {
            true
        } finally {
            bestEffort { socket.soTimeout = previous }
        }
    }

    private class Request(val method: String, val target: String, val headers: Map<String, String>)

    /** Reads the request head within one overall deadline and byte budget, so a trickling client cannot hold a worker. */
    private fun readRequest(input: InputStream): Request? {
        val budget = HeadBudget(System.nanoTime() + REQUEST_TIMEOUT_MS * 1_000_000)
        val requestLine = readLine(input, budget) ?: return null
        val parts = requestLine.split(' ').filter { it.isNotEmpty() }
        if (parts.size < 2) return null
        val headers = HashMap<String, String>()
        var count = 0
        while (true) {
            val line = readLine(input, budget) ?: return null
            if (line.isEmpty()) break
            if (++count > MAX_HEADERS) return null
            val colon = line.indexOf(':')
            if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
        }
        return Request(parts[0].uppercase(), parts[1], headers)
    }

    private class HeadBudget(val deadline: Long) {
        var bytes = 0
    }

    private fun readLine(input: InputStream, budget: HeadBudget): String? {
        val sb = StringBuilder()
        while (true) {
            if (System.nanoTime() > budget.deadline || ++budget.bytes > MAX_HEAD_BYTES) return null
            val c = try {
                input.read()
            } catch (_: SocketTimeoutException) {
                return null
            }
            if (c == -1) return null
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length >= MAX_LINE) return null
            sb.append(c.toChar())
        }
    }

    private fun head(code: Int, reason: String, headers: Map<String, String>): ByteArray = buildString {
        append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n")
        headers.forEach { (k, v) -> append(k).append(": ").append(v).append("\r\n") }
        append("Connection: close\r\n\r\n")
    }.toByteArray(Charsets.ISO_8859_1)

    private companion object {
        const val TAG = "ShuntStream"
        const val MAX_CONNECTIONS = 12
        const val REQUEST_TIMEOUT_MS = 15_000L
        const val READ_TIMEOUT_MS = 5_000
        const val WAIT_SLICE_MS = 500L
        const val BUFFER_SIZE = 64 * 1024
        const val MAX_LINE = 8 * 1024
        const val MAX_HEADERS = 64
        const val MAX_HEAD_BYTES = 32 * 1024
    }
}
