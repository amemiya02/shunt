package app.shunt.feature.downloads

import app.shunt.model.ErrorCode
import app.shunt.model.TaskStatus
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class TaskLogicTest {

    private fun bits(vararg have: Boolean) = PieceBits.of(have)

    // --- piece bucketing -------------------------------------------------------------------------------------

    @Test
    fun `buckets average the pieces they cover`() {
        val b = bucketPieces(bits(true, true, true, true, true, false, false, false, false, false), 2)
        assertArrayEquals(floatArrayOf(1f, 0f), b, 0f)
    }

    @Test
    fun `uneven split gives every bucket at least one piece`() {
        val b = bucketPieces(bits(true, false, true), 2)
        assertArrayEquals(floatArrayOf(1f, 0.5f), b, 0f)
    }

    @Test
    fun `more pixels than pieces clamps to one bucket per piece`() {
        val b = bucketPieces(bits(true, false, true), 400)
        assertArrayEquals(floatArrayOf(1f, 0f, 1f), b, 0f)
    }

    @Test
    fun `empty map or zero width yields no buckets`() {
        assertEquals(0, bucketPieces(bits(), 100).size)
        assertEquals(0, bucketPieces(bits(true), 0).size)
    }

    @Test
    fun `bucketing preserves the number of pieces present`() {
        val rnd = Random(11)
        repeat(50) {
            val n = rnd.nextInt(1, 5_000)
            val have = BooleanArray(n) { rnd.nextBoolean() }
            val buckets = rnd.nextInt(1, 1_500)
            val out = bucketPieces(PieceBits.of(have), buckets)
            val b = out.size
            var reconstructed = 0.0
            for (i in 0 until b) {
                val from = (i.toLong() * n / b).toInt()
                val to = ((i + 1).toLong() * n / b).toInt()
                reconstructed += out[i] * (to - from)
            }
            assertEquals(have.count { it }.toDouble(), reconstructed, 1e-3)
        }
    }

    @Test
    fun `heat runs quantize and merge neighbours but keep sparse buckets visible`() {
        val runs = heatRuns(floatArrayOf(0f, 0f, 0.5f, 0.5f, 1f, 0.01f))
        assertEquals(
            listOf(HeatRun(0, 2, 0f), HeatRun(2, 4, 0.5f), HeatRun(4, 5, 1f), HeatRun(5, 6, 0.125f)),
            runs,
        )
        assertTrue(heatRuns(FloatArray(0)).isEmpty())
    }

    @Test
    fun `piece bits compare by content and are isolated from the engine array`() {
        val source = booleanArrayOf(true, false)
        val a = PieceBits.of(source)
        source[1] = true
        assertFalse(a[1])
        assertEquals(PieceBits.of(booleanArrayOf(true, false)), a)
        assertEquals(1, a.done)
    }

    // --- work-steal split detection --------------------------------------------------------------------------

    private fun seg(start: Long, end: Long) = SegmentUi(start, end, 0, true)

    @Test
    fun `a work steal split reports the new boundary`() {
        val old = listOf(seg(0, 99), seg(100, 199))
        val new = listOf(seg(0, 99), seg(100, 149), seg(150, 199))
        assertEquals(listOf(150L), splitBoundaries(old, new))
    }

    @Test
    fun `initial layout and finished segments disappearing are not splits`() {
        assertEquals(emptyList<Long>(), splitBoundaries(emptyList(), listOf(seg(0, 99), seg(100, 199))))
        assertEquals(emptyList<Long>(), splitBoundaries(listOf(seg(0, 99), seg(100, 199)), listOf(seg(100, 199))))
    }

    // --- middle ellipsis ------------------------------------------------------------------------------------

    @Test
    fun `tail keeps the extension and the end of the stem`() {
        val parts = splitForMiddleEllipsis("ubuntu-24.04.1-desktop-amd64.iso")
        assertEquals("ubuntu-24.04.1-desktop", parts.head)
        assertEquals("-amd64.iso", parts.tail)
    }

    @Test
    fun `short and extensionless names still split sensibly`() {
        assertEquals(NameParts("a", ".mp4"), splitForMiddleEllipsis("a.mp4"))
        assertEquals(NameParts("REA", "DME"), splitForMiddleEllipsis("README"))
        assertEquals(NameParts(".bashrc", ""), splitForMiddleEllipsis(".bashrc"))
        assertEquals(NameParts("x", ""), splitForMiddleEllipsis("x"))
    }

    @Test
    fun `split never cuts through a surrogate pair or grapheme`() {
        val name = "🎬🎬🎬🎬🎬🎬🎬🎬🎬.mp4"
        val parts = splitForMiddleEllipsis(name)
        assertEquals(name, parts.head + parts.tail)
        assertFalse(Character.isLowSurrogate(parts.tail.first()))
        val flags = "🇨🇳🇨🇳🇨🇳🇨🇳🇨🇳.mkv"
        val f = splitForMiddleEllipsis(flags)
        assertEquals(flags, f.head + f.tail)
        assertTrue(f.tail.endsWith(".mkv"))
        assertEquals(0, (f.head.codePointCount(0, f.head.length)) % 2)
    }

    @Test
    fun `head plus tail always rebuilds the name`() {
        val rnd = Random(5)
        val alphabet = "abcdefghij.-_ 日本語فيلم🎬"
        repeat(500) {
            val name = buildString { repeat(rnd.nextInt(1, 40)) { append(alphabet[rnd.nextInt(alphabet.length)]) } }
            val p = splitForMiddleEllipsis(name)
            assertEquals(name, p.head + p.tail)
        }
    }

    @Test
    fun `text direction follows the first strong character`() {
        assertTrue(isRtlText("فيلم.mp4"))
        assertTrue(isRtlText("123 שלום.mkv"))
        assertFalse(isRtlText("movie.mp4"))
        assertFalse(isRtlText("2026 report.pdf"))
        assertFalse(isRtlText(""))
    }

    // --- checksum, error advice, actions --------------------------------------------------------------------

    private val sha = "c2e6f4dc37ac944e2ed507f87c6188dd4d3179bf4a3f9e110d3c88d1f3c0f6d1"

    @Test
    fun `checksum states`() {
        assertEquals(ChecksumState.NONE, checksumStateOf(null, "sha256:$sha", TaskStatus.COMPLETED, null))
        assertEquals(ChecksumState.VERIFIED, checksumStateOf("sha256:${sha.uppercase()}", "sha256:$sha", TaskStatus.COMPLETED, null))
        assertEquals(ChecksumState.MISMATCH, checksumStateOf("sha256:${sha.reversed()}", "sha256:$sha", TaskStatus.COMPLETED, null))
        assertEquals(ChecksumState.VERIFIED, checksumStateOf("md5:0123456789abcdef0123456789abcdef", "sha256:$sha", TaskStatus.COMPLETED, null))
        assertEquals(ChecksumState.PENDING, checksumStateOf("md5:0123456789abcdef0123456789abcdef", null, TaskStatus.RUNNING, null))
        assertEquals(ChecksumState.MISMATCH, checksumStateOf("md5:00", null, TaskStatus.FAILED, ErrorCode.CHECKSUM_MISMATCH))
        assertEquals(ChecksumState.VERIFIED, checksumStateOf(sha, "sha256:$sha", TaskStatus.COMPLETED, null))
    }

    @Test
    fun `bare hex checksums are classified by length`() {
        assertEquals("sha256" to sha, parseChecksum(sha))
        assertEquals("md5", parseChecksum("0123456789abcdef0123456789abcdef")?.first)
        assertNull(parseChecksum("abc"))
        assertNull(parseChecksum("  "))
    }

    @Test
    fun `error advice points at the next useful action`() {
        assertEquals(ErrorAdvice.LINK_EXPIRED, errorAdviceOf(TaskStatus.NEEDS_REFRESH, null))
        assertEquals(ErrorAdvice.FILE_CHANGED, errorAdviceOf(TaskStatus.NEEDS_REFRESH, ErrorCode.FILE_CHANGED))
        assertEquals(NextAction.REFRESH_LINK, errorAdviceOf(TaskStatus.NEEDS_REFRESH, null)?.next)
        assertEquals(NextAction.RETRY, errorAdviceOf(TaskStatus.FAILED, ErrorCode.DISK_FULL)?.next)
        assertEquals(NextAction.REMOVE, errorAdviceOf(TaskStatus.FAILED, ErrorCode.UNSUPPORTED)?.next)
        assertEquals(ErrorAdvice.UNKNOWN, errorAdviceOf(TaskStatus.FAILED, null))
        assertNull(errorAdviceOf(TaskStatus.RUNNING, ErrorCode.NETWORK))
        assertNull(errorAdviceOf(TaskStatus.PAUSED, null))
    }

    @Test
    fun `primary action per status`() {
        assertEquals(PrimaryAction.PAUSE, primaryActionOf(TaskStatus.RUNNING, null))
        assertEquals(PrimaryAction.PAUSE, primaryActionOf(TaskStatus.SEEDING, null))
        assertEquals(PrimaryAction.PAUSE, primaryActionOf(TaskStatus.WAITING_NETWORK, null))
        assertEquals(PrimaryAction.RESUME, primaryActionOf(TaskStatus.PAUSED, null))
        assertEquals(PrimaryAction.RETRY, primaryActionOf(TaskStatus.FAILED, ErrorCode.NETWORK))
        assertEquals(PrimaryAction.REFRESH_LINK, primaryActionOf(TaskStatus.FAILED, ErrorCode.LINK_EXPIRED))
        assertEquals(PrimaryAction.REFRESH_LINK, primaryActionOf(TaskStatus.NEEDS_REFRESH, null))
        assertEquals(PrimaryAction.OPEN, primaryActionOf(TaskStatus.COMPLETED, null))
        assertEquals(PrimaryAction.NONE, primaryActionOf(TaskStatus.POSTPROCESSING, null))
    }

    // --- sparkline maths --------------------------------------------------------------------------------------

    @Test
    fun `nice ceiling rounds up to a readable step`() {
        assertEquals(0.0, niceCeiling(0.0), 0.0)
        assertEquals(1.0, niceCeiling(1.0), 1e-9)
        assertEquals(1.2, niceCeiling(1.1), 1e-9)
        assertEquals(3.0, niceCeiling(3.0), 1e-9)
        assertEquals(8.0, niceCeiling(7.0), 1e-9)
        assertEquals(100.0, niceCeiling(100.0), 1e-9)
        assertEquals(25_000_000.0, niceCeiling(23_400_000.0), 1e-3)
        assertEquals(10.0, niceCeiling(9.5), 1e-9)
    }

    @Test
    fun `monotone tangents never let the curve leave its segment range`() {
        val rnd = Random(9)
        repeat(200) {
            val ys = FloatArray(rnd.nextInt(2, 60)) { if (rnd.nextFloat() < 0.2f) 0f else rnd.nextFloat() * 1_000f }
            val m = monotoneTangents(ys)
            for (k in 0 until ys.size - 1) {
                val lo = minOf(ys[k], ys[k + 1]) - 1e-3f
                val hi = maxOf(ys[k], ys[k + 1]) + 1e-3f
                val c1 = ys[k] + m[k] / 3f
                val c2 = ys[k + 1] - m[k + 1] / 3f
                assertTrue("c1 $c1 outside [$lo,$hi]", c1 in lo..hi)
                assertTrue("c2 $c2 outside [$lo,$hi]", c2 in lo..hi)
            }
        }
    }

    @Test
    fun `flat runs have zero tangents`() {
        val m = monotoneTangents(floatArrayOf(0f, 0f, 0f, 5f, 5f))
        assertEquals(0f, m[0], 0f)
        assertEquals(0f, m[1], 0f)
        assertEquals(0f, m[4], 0f)
    }

    @Test
    fun `precise percent never shows 100 before the end`() {
        assertEquals(99.9, precisePercent(0.99999f), 1e-9)
        assertEquals(100.0, precisePercent(1f), 1e-9)
        assertEquals(31.4, precisePercent(0.3141f), 1e-9)
        assertEquals(0.0, precisePercent(-1f), 1e-9)
        assertEquals(31, percentOf(0.3199f))
    }
}
