package app.shunt.system.media

import java.nio.ByteBuffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AdtsFramesTest {
    /** 44.1 kHz mono AAC-LC ADTS frame without CRC carrying [payload] bytes. */
    private fun frame(payload: Int): ByteArray {
        val length = payload + 7
        val bytes = ByteArray(length) { 0x55 }
        bytes[0] = 0xff.toByte()
        bytes[1] = 0xf1.toByte()
        bytes[2] = ((1 shl 6) or (4 shl 2)).toByte()
        bytes[3] = ((1 shl 6) or (length shr 11)).toByte()
        bytes[4] = (length shr 3).toByte()
        bytes[5] = (((length and 7) shl 5) or 0x1f).toByte()
        bytes[6] = 0xfc.toByte()
        return bytes
    }

    @Test
    fun splitsConcatenatedFramesIntoRawPayloads() {
        val data = frame(100) + frame(300) + frame(2000)
        val frames = AdtsFrames.split(ByteBuffer.wrap(data), data.size)
        assertEquals(listOf(7 to 100, 114 to 300, 421 to 2000), frames.map { it.offset to it.length })
        assertEquals(1024L * 1_000_000L / 44100, frames.first().durationUs)
    }

    @Test
    fun rawOrTruncatedDataIsLeftAlone() {
        val raw = ByteArray(64) { 0x21 }
        assertTrue(AdtsFrames.split(ByteBuffer.wrap(raw), raw.size).isEmpty())
        val cut = (frame(100) + frame(300)).copyOf(250)
        assertTrue(AdtsFrames.split(ByteBuffer.wrap(cut), cut.size).isEmpty())
    }
}
