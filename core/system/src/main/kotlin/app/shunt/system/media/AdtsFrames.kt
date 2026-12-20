package app.shunt.system.media

import java.nio.ByteBuffer

/** Splits a buffer of concatenated ADTS AAC frames (as TS extractors deliver them) into raw frames. */
internal object AdtsFrames {
    class Frame(val offset: Int, val length: Int, val durationUs: Long)

    private val SAMPLE_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)

    /** Payload ranges of every complete frame; empty when the buffer does not start with an ADTS header. */
    fun split(buffer: ByteBuffer, size: Int): List<Frame> {
        val frames = ArrayList<Frame>()
        var at = 0
        while (at + 7 <= size) {
            val b1 = buffer.get(at + 1).toInt() and 0xff
            if ((buffer.get(at).toInt() and 0xff) != 0xff || (b1 and 0xf6) != 0xf0) break
            val b2 = buffer.get(at + 2).toInt() and 0xff
            val rate = SAMPLE_RATES.getOrNull((b2 shr 2) and 0x0f) ?: break
            val frameLength = ((buffer.get(at + 3).toInt() and 0x03) shl 11) or
                ((buffer.get(at + 4).toInt() and 0xff) shl 3) or
                ((buffer.get(at + 5).toInt() and 0xff) shr 5)
            val header = if (b1 and 0x01 == 1) 7 else 9
            if (frameLength <= header || at + frameLength > size) break
            // number_of_raw_data_blocks_in_frame + 1, each 1024 samples.
            val blocks = (buffer.get(at + 6).toInt() and 0x03) + 1
            frames += Frame(at + header, frameLength - header, blocks * 1024L * 1_000_000L / rate)
            at += frameLength
        }
        return if (at == size) frames else emptyList()
    }
}
