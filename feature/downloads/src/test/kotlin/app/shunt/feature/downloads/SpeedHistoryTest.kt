package app.shunt.feature.downloads

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeedHistoryTest {

    @Test
    fun `samples within one second are averaged`() {
        val h = SpeedHistory()
        h.record(0, 100)
        h.record(300, 200)
        h.record(600, 300)
        val s = h.series(600)
        assertArrayEquals(floatArrayOf(200f), s.values, 0f)
        assertEquals(300, s.currentBps)
        assertEquals(300, s.peakBps)
    }

    @Test
    fun `each second gets its own bucket`() {
        val h = SpeedHistory()
        h.record(0, 100)
        h.record(1_000, 200)
        h.record(2_000, 300)
        val s = h.series(2_000)
        assertArrayEquals(floatArrayOf(100f, 200f, 300f), s.values, 0f)
        assertEquals(300, s.peakBps)
    }

    @Test
    fun `silent seconds between samples read as zero`() {
        val h = SpeedHistory()
        h.record(0, 100)
        h.record(4_000, 50)
        assertArrayEquals(floatArrayOf(100f, 0f, 0f, 0f, 50f), h.series(4_000).values, 0f)
    }

    @Test
    fun `history is bounded to the window`() {
        val h = SpeedHistory()
        for (i in 0 until 130) h.record(i * 1_000L, i.toLong())
        val s = h.series(129_000)
        assertEquals(SpeedHistory.WINDOW_SECONDS, s.values.size)
        assertEquals(70f, s.values.first(), 0f)
        assertEquals(129f, s.values.last(), 0f)
    }

    @Test
    fun `a stalled task decays to zero over time`() {
        val h = SpeedHistory()
        h.record(0, 100)
        val pending = h.series(1_500)
        assertArrayEquals(floatArrayOf(100f), pending.values, 0f)
        assertEquals(100, pending.currentBps)

        val stalled = h.series(5_000)
        assertArrayEquals(floatArrayOf(100f, 0f, 0f, 0f, 0f), stalled.values, 0f)
        assertEquals(0, stalled.currentBps)
        assertEquals(100, stalled.peakBps)

        val forgotten = h.series(1_000_000)
        assertEquals(SpeedHistory.WINDOW_SECONDS, forgotten.values.size)
        assertTrue(forgotten.values.all { it == 0f })
        assertEquals(0, forgotten.peakBps)
    }

    @Test
    fun `a long gap clears the ring instead of overflowing it`() {
        val h = SpeedHistory()
        h.record(0, 100)
        h.record(500_000, 7)
        val s = h.series(500_000)
        assertEquals(SpeedHistory.WINDOW_SECONDS, s.values.size)
        assertEquals(7f, s.values.last(), 0f)
        assertTrue(s.values.dropLast(1).all { it == 0f })
    }

    @Test
    fun `clock going backwards folds into the current second and negatives clamp`() {
        val h = SpeedHistory()
        h.record(5_000, 100)
        h.record(4_000, 300)
        h.record(5_100, -50)
        assertArrayEquals(floatArrayOf(133f), h.series(5_100).values, 0f)
    }

    @Test
    fun `empty history yields an empty series`() {
        val s = SpeedHistory().series(10_000)
        assertTrue(s.isEmpty)
        assertEquals(0, s.peakBps)
    }

    @Test
    fun `series compare by value`() {
        val a = SpeedHistory().apply { record(0, 10) }.series(0)
        val b = SpeedHistory().apply { record(0, 10) }.series(0)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }
}
