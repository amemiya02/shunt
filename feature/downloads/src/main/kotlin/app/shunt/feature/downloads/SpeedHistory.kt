package app.shunt.feature.downloads

import androidx.compose.runtime.Immutable

/** The last [windowSeconds] seconds of speed, oldest first, one averaged value per second. */
@Immutable
internal class SpeedSeries(
    val values: FloatArray,
    val peakBps: Long,
    val currentBps: Long,
    val windowSeconds: Int,
) {
    val isEmpty: Boolean get() = values.isEmpty()

    override fun equals(other: Any?): Boolean = this === other || (
        other is SpeedSeries && peakBps == other.peakBps && currentBps == other.currentBps &&
            windowSeconds == other.windowSeconds && values.contentEquals(other.values)
        )

    override fun hashCode(): Int = (values.contentHashCode() * 31 + peakBps.hashCode()) * 31 + currentBps.hashCode()

    companion object {
        val Empty = SpeedSeries(FloatArray(0), 0, 0, SpeedHistory.WINDOW_SECONDS)
    }
}

/**
 * Bounded per-task speed history: a fixed ring of one-second buckets, each the mean of the samples that
 * arrived during that second. Seconds with no samples count as zero (nothing was transferring).
 * Not thread-safe; the owner serializes access.
 */
internal class SpeedHistory(private val windowSeconds: Int = WINDOW_SECONDS) {
    private val ring = LongArray(windowSeconds)
    private var head = -1
    private var filled = 0
    private var newestSecond = 0L
    private var sum = 0L
    private var count = 0
    private var latestBps = 0L

    fun record(timeMs: Long, bps: Long) {
        val value = bps.coerceAtLeast(0)
        val second = Math.floorDiv(timeMs, 1000L)
        when {
            filled == 0 -> {
                head = 0
                filled = 1
                newestSecond = second
                startBucket(value)
            }
            second <= newestSecond -> {
                sum += value
                count++
                ring[head] = sum / count
            }
            else -> {
                val gap = second - newestSecond
                val zeros = minOf(gap - 1, windowSeconds.toLong()).toInt()
                repeat(zeros) { advance(); ring[head] = 0 }
                advance()
                newestSecond = second
                startBucket(value)
            }
        }
        latestBps = value
    }

    /** Snapshot as of [nowMs]: silent seconds since the last sample read as zero, so a stalled task decays to the baseline. */
    fun series(nowMs: Long): SpeedSeries {
        if (filled == 0) return SpeedSeries(FloatArray(0), 0, 0, windowSeconds)
        val idle = (Math.floorDiv(nowMs, 1000L) - newestSecond).coerceAtLeast(0)
        // The second after the newest sample is still "pending": samples arrive every ~300 ms, so only a
        // longer silence means the task really stalled.
        val padding = minOf((idle - 1).coerceAtLeast(0), windowSeconds.toLong()).toInt()
        val fromRing = minOf(filled, windowSeconds - padding)
        val out = FloatArray(fromRing + padding)
        for (i in 0 until fromRing) {
            val idx = Math.floorMod(head - (fromRing - 1 - i), windowSeconds)
            out[i] = ring[idx].toFloat()
        }
        var peak = 0f
        for (v in out) if (v > peak) peak = v
        val current = if (idle <= 1) latestBps else 0L
        return SpeedSeries(out, maxOf(peak.toLong(), current), current, windowSeconds)
    }

    private fun advance() {
        head = (head + 1) % windowSeconds
        if (filled < windowSeconds) filled++
    }

    private fun startBucket(value: Long) {
        sum = value
        count = 1
        ring[head] = value
    }

    companion object {
        const val WINDOW_SECONDS = 60
    }
}
