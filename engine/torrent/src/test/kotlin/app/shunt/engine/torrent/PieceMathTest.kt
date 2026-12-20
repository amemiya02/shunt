package app.shunt.engine.torrent

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class PieceMathTest {
    private val pieceLength = 16_384

    @Test
    fun spanOfFirstFileStartsAtPieceZero() {
        assertEquals(0..0, PieceMath.pieceSpan(0, 0, 100, pieceLength))
        assertEquals(0..1, PieceMath.pieceSpan(0, 0, pieceLength.toLong(), pieceLength))
        assertEquals(1..1, PieceMath.pieceSpan(0, pieceLength.toLong(), 2L * pieceLength - 1, pieceLength))
    }

    @Test
    fun spanHonoursFileOffsetInTorrent() {
        // A file starting 1000 bytes before the end of piece 2.
        val offset = 3L * pieceLength - 1000
        assertEquals(2..2, PieceMath.pieceSpan(offset, 0, 999, pieceLength))
        assertEquals(2..3, PieceMath.pieceSpan(offset, 0, 1000, pieceLength))
        assertEquals(3..5, PieceMath.pieceSpan(offset, 1000, 1000 + 3L * pieceLength - 1, pieceLength))
    }

    @Test
    fun pieceEndInFileIsExclusiveFilePosition() {
        val offset = 3L * pieceLength - 1000
        assertEquals(1000L, PieceMath.pieceEndInFile(offset, 2, pieceLength))
        assertEquals(1000L + pieceLength, PieceMath.pieceEndInFile(offset, 3, pieceLength))
    }

    @Test
    fun windowCoversAboutEightMegabytesWithinBounds() {
        assertEquals(32, PieceMath.windowSize(16_384))
        assertEquals(32, PieceMath.windowSize(256 * 1024))
        assertEquals(8, PieceMath.windowSize(1024 * 1024))
        assertEquals(4, PieceMath.windowSize(2 * 1024 * 1024))
        assertEquals(4, PieceMath.windowSize(16 * 1024 * 1024))
        assertEquals(6, PieceMath.windowSize(1_500_000))
    }

    @Test
    fun windowIsClippedToRequestedRange() {
        assertEquals(10..17, PieceMath.window(10, 100, 8))
        assertEquals(10..12, PieceMath.window(10, 12, 8))
        assertEquals(12..12, PieceMath.window(12, 12, 8))
    }

    @Test
    fun smallBitmapsAreCopiedUnchanged() {
        val have = booleanArrayOf(true, false, true)
        val out = PieceMath.downsample(have)
        assertArrayEquals(have, out)
        out[0] = false
        assertEquals(true, have[0])
    }

    @Test
    fun downsampledBucketIsSetOnlyWhenAllPiecesArePresent() {
        val have = BooleanArray(1024) { true }
        have[3] = false
        val out = PieceMath.downsample(have, 512)
        assertEquals(512, out.size)
        assertEquals(false, out[1])
        assertEquals(511, out.count { it })
    }

    @Test
    fun unevenDownsampleCoversEveryPieceExactlyOnce() {
        val have = BooleanArray(1000) { it != 999 }
        val out = PieceMath.downsample(have, 512)
        assertEquals(512, out.size)
        assertEquals(false, out.last())
        assertEquals(511, out.count { it })
        assertEquals(0, PieceMath.downsample(BooleanArray(5000), 512).count { it })
        assertEquals(512, PieceMath.downsample(BooleanArray(5000) { true }, 512).count { it })
    }
}
