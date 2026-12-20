package app.shunt.engine.torrent

import app.shunt.engine.EngineTaskSpec
import app.shunt.model.PieceMap
import kotlinx.coroutines.CompletableDeferred
import org.libtorrent4j.swig.torrent_handle
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** A task whose torrent is loaded in the session. Mutable state is written by API calls and the alert thread. */
internal class TaskEntry(
    @Volatile var spec: EngineTaskSpec,
    val handle: torrent_handle,
    /** libtorrent's per-torrent id; alerts carry handles and are matched through it. */
    val id: Long,
    @Volatile var keys: Set<String>,
    @Volatile var meta: TorrentMeta?,
) {
    val taskId: String get() = spec.taskId

    /** Set once the torrent left the session; late alerts and stream readers then back off. */
    @Volatile var unloaded = false

    /** A Completed event was emitted for the current file selection. */
    @Volatile var completed = false
        private set

    /** True for the single caller that moves the entry to completed. */
    @Synchronized
    fun markCompleted(): Boolean {
        if (completed) return false
        completed = true
        return true
    }

    @Synchronized
    fun markIncomplete() {
        completed = false
    }

    /** A fatal torrent error is being handled. */
    @Volatile var failed = false

    /** Serialises resume-file writes with the deletion of the state directory. */
    val fileLock = Any()

    private val resumeLock = Any()
    private var resumeRequested = 0L
    private var resumeAnswered = 0L
    private val resumeWaiters = ArrayList<Pair<Long, CompletableDeferred<Boolean>>>()

    /** Registers a waiter for the answer to the next save_resume_data call; [issue] performs that call. */
    fun requestResume(issue: () -> Unit): CompletableDeferred<Boolean> {
        val done = CompletableDeferred<Boolean>()
        synchronized(resumeLock) {
            try {
                issue()
            } catch (e: RuntimeException) {
                done.complete(false)
                return done
            }
            resumeRequested++
            resumeWaiters += resumeRequested to done
        }
        return done
    }

    /** libtorrent answers save_resume_data calls of one torrent in order, one alert each. */
    fun resumeAnswered(success: Boolean) {
        val ready = synchronized(resumeLock) {
            resumeAnswered++
            val (due, pending) = resumeWaiters.partition { it.first <= resumeAnswered }
            resumeWaiters.clear()
            resumeWaiters += pending
            due
        }
        ready.forEach { it.second.complete(success) }
    }

    fun abandonResumeWaiters() {
        val pending = synchronized(resumeLock) { resumeWaiters.toList().also { resumeWaiters.clear() } }
        pending.forEach { it.second.complete(false) }
    }

    /** Bumped and signalled on every finished piece so blocked stream readers re-check. */
    private val pieceEpoch = AtomicLong()
    private val pieceLock = ReentrantLock()
    private val pieceArrived = pieceLock.newCondition()

    fun signalPieces() {
        pieceEpoch.incrementAndGet()
        pieceLock.withLock { pieceArrived.signalAll() }
    }

    /** Blocks until [present] holds, a piece arrives, the entry unloads or [timeoutMs] passes; returns [present]. */
    fun awaitPiece(timeoutMs: Long, present: () -> Boolean): Boolean {
        val epoch = pieceEpoch.get()
        if (present()) return true
        pieceLock.withLock {
            if (pieceEpoch.get() == epoch && !unloaded) pieceArrived.await(timeoutMs, TimeUnit.MILLISECONDS)
        }
        return present()
    }

    /** Last piece count and bitmap, reused while unchanged. */
    @Volatile var pieceCount = -1
    @Volatile var pieceMap: PieceMap? = null

    val claims = PieceClaims(handle)
}

/**
 * Piece deadlines and top priority requested by stream readers, reference-counted per piece so overlapping
 * readers do not undo each other; the priority a piece had before the first claim is restored on release.
 */
internal class PieceClaims(private val handle: torrent_handle) {
    private val refs = HashMap<Int, Int>()
    private val original = HashMap<Int, Byte>()

    @Synchronized
    fun focus(owned: MutableSet<Int>, window: IntRange) {
        val stale = owned.filter { it !in window }
        stale.forEach {
            owned -= it
            release(it)
        }
        window.forEachIndexed { rank, piece ->
            if (owned.add(piece)) {
                val count = refs[piece] ?: 0
                if (count == 0) {
                    original[piece] = handle.piece_priority_ex(piece)
                    handle.piece_priority_ex(piece, TorrentMeta.PRIORITY_TOP)
                }
                refs[piece] = count + 1
            }
            handle.set_piece_deadline(piece, rank * DEADLINE_STEP_MS)
        }
    }

    /**
     * libtorrent rebuilt piece priorities from file priorities (after a selection change), dropping the raised
     * ones: adopt the new values as what to restore later and raise the claimed pieces again, unless deselected.
     */
    @Synchronized
    fun reapply() {
        for (piece in refs.keys) {
            bestEffort {
                val baseline = handle.piece_priority_ex(piece)
                original[piece] = baseline
                if (baseline > TorrentMeta.PRIORITY_SKIP) handle.piece_priority_ex(piece, TorrentMeta.PRIORITY_TOP)
            }
        }
    }

    @Synchronized
    fun releaseAll(owned: MutableSet<Int>) {
        owned.forEach(::release)
        owned.clear()
    }

    private fun release(piece: Int) {
        val count = (refs[piece] ?: return) - 1
        if (count > 0) {
            refs[piece] = count
            return
        }
        refs.remove(piece)
        val previous = original.remove(piece)
        bestEffort {
            handle.reset_piece_deadline(piece)
            if (previous != null) handle.piece_priority_ex(piece, previous)
        }
    }

    private companion object {
        const val DEADLINE_STEP_MS = 300
    }
}
