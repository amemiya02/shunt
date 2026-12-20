package app.shunt.engine.torrent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HttpRangeTest {
    private val size = 1000L

    private fun range(start: Long, end: Long) = RangeSpec.Satisfiable(start, end)

    @Test
    fun noHeaderServesWholeEntity() {
        assertNull(HttpRange.parse(null, size))
    }

    @Test
    fun closedRange() {
        assertEquals(range(0, 499), HttpRange.parse("bytes=0-499", size))
        assertEquals(500L, (HttpRange.parse("bytes=0-499", size) as RangeSpec.Satisfiable).length)
    }

    @Test
    fun openEndedRange() {
        assertEquals(range(500, 999), HttpRange.parse("bytes=500-", size))
    }

    @Test
    fun endBeyondSizeIsClamped() {
        assertEquals(range(900, 999), HttpRange.parse("bytes=900-5000", size))
    }

    @Test
    fun suffixRange() {
        assertEquals(range(900, 999), HttpRange.parse("bytes=-100", size))
        assertEquals(range(0, 999), HttpRange.parse("bytes=-5000", size))
    }

    @Test
    fun whitespaceAndCaseAreTolerated() {
        assertEquals(range(10, 20), HttpRange.parse("  Bytes= 10 - 20 ", size))
    }

    @Test
    fun startAtOrPastEndIsUnsatisfiable() {
        assertEquals(RangeSpec.Unsatisfiable, HttpRange.parse("bytes=1000-", size))
        assertEquals(RangeSpec.Unsatisfiable, HttpRange.parse("bytes=2000-3000", size))
        assertEquals(RangeSpec.Unsatisfiable, HttpRange.parse("bytes=-0", size))
        assertEquals(RangeSpec.Unsatisfiable, HttpRange.parse("bytes=0-", 0))
    }

    @Test
    fun malformedOrMultipleRangesAreIgnored() {
        assertNull(HttpRange.parse("bytes=0-10,20-30", size))
        assertNull(HttpRange.parse("items=0-10", size))
        assertNull(HttpRange.parse("bytes=abc-10", size))
        assertNull(HttpRange.parse("bytes=+5-10", size))
        assertNull(HttpRange.parse("bytes=20-10", size))
        assertNull(HttpRange.parse("bytes=10", size))
        assertNull(HttpRange.parse("bytes=-", size))
    }
}
