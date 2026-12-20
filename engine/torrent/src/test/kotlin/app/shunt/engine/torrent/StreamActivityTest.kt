package app.shunt.engine.torrent

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamActivityTest {
    private var now = 0L
    private val activity = StreamActivity(graceMs = 10_000) { now }

    @Test
    fun openStreamKeepsTheTaskActive() {
        assertFalse(activity.isActive("t"))
        activity.opened("t")
        activity.opened("t")
        activity.closed("t")
        now += 60_000
        assertTrue(activity.isActive("t"))
        assertFalse(activity.isActive("other"))
    }

    @Test
    fun reconnectGapBetweenRequestsIsNotTheEndOfPlayback() {
        activity.opened("t")
        activity.closed("t")
        now += 2_000
        assertTrue(activity.isActive("t"))
        activity.opened("t")
        now += 30_000
        activity.closed("t")
        now += 9_999
        assertTrue(activity.isActive("t"))
        now += 1
        assertFalse(activity.isActive("t"))
    }

    @Test
    fun strayCloseDoesNotGoNegative() {
        activity.closed("t")
        assertFalse(activity.isActive("t"))
        activity.opened("t")
        assertTrue(activity.isActive("t"))
    }
}
