package app.shunt.system.media

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Stream-copies HLS (MPEG-TS) / DASH (fragmented MP4 or WebM) elementary streams into a regular MP4 (or WebM for
 * VP8/VP9/Opus/Vorbis DASH representations) with [MediaExtractor] + [MediaMuxer]. No transcoding: one video and
 * one audio track are kept, AAC from TS gets a proper AudioSpecificConfig, timestamps are rebased to zero and
 * stitched across discontinuities, and the video rotation is carried over (MP4 only).
 * The output is written to a temporary file and renamed into place, so [output] exists only once complete.
 */
class StreamRemuxer {
    sealed interface Result {
        data object Done : Result
        data class Unsupported(val reason: String) : Result
    }

    enum class Format(val muxerFormat: Int) {
        MP4(MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4),
        WEBM(MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM),
    }

    suspend fun remux(inputs: List<File>, output: File, format: Format, onProgress: (Long, Long) -> Unit): Result {
        if (inputs.isEmpty()) return Result.Unsupported("no input")
        val totalBytes = inputs.sumOf { it.length() }.coerceAtLeast(1)
        val base = try {
            timestampBase(inputs)
        } catch (e: IOException) {
            return Result.Unsupported(e.message ?: "unreadable input")
        } catch (e: IllegalArgumentException) {
            return Result.Unsupported(e.message ?: "unreadable input")
        }
        val tmp = File(output.path + ".remux")
        tmp.delete()
        val sources = ArrayList<Source>()
        var muxer: MediaMuxer? = null
        var started = false
        try {
            val mx = MediaMuxer(tmp.path, format.muxerFormat).also { muxer = it }
            var haveVideo = false
            var haveAudio = false
            var rotation = 0
            var maxInput = MIN_BUFFER
            for (input in inputs) {
                val extractor = MediaExtractor()
                val source = Source(extractor)
                sources += source
                extractor.setDataSource(input.path)
                for (index in 0 until extractor.trackCount) {
                    val format = extractor.getTrackFormat(index)
                    val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                    val video = mime.startsWith("video/")
                    val audio = mime.startsWith("audio/")
                    if ((!video && !audio) || (video && haveVideo) || (audio && haveAudio)) continue
                    if (audio) ensureAacConfig(format, mime)
                    if (video && format.containsKey(MediaFormat.KEY_ROTATION)) rotation = format.getInteger(MediaFormat.KEY_ROTATION)
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) maxInput = maxOf(maxInput, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                    val muxTrack = try {
                        mx.addTrack(format)
                    } catch (e: IllegalArgumentException) {
                        return Result.Unsupported(mime)
                    } catch (e: IllegalStateException) {
                        return Result.Unsupported(mime)
                    }
                    extractor.selectTrack(index)
                    source.tracks[index] = Track(muxTrack, video, isAdtsCandidate(mime))
                    if (video) haveVideo = true else haveAudio = true
                }
            }
            if (!haveVideo && !haveAudio) return Result.Unsupported("no audio or video track")
            if (rotation != 0 && format == Format.MP4) mx.setOrientationHint(rotation)
            mx.start()
            started = true

            var buffer = ByteBuffer.allocateDirect(maxInput)
            val info = MediaCodec.BufferInfo()
            var readBytes = 0L
            var lastReport = 0L
            var sawVideoKeyFrame = !haveVideo
            val context = currentCoroutineContext()
            sources.forEach { it.refresh(base) }
            while (true) {
                context.ensureActive()
                val source = sources.filter { !it.done }.minByOrNull { it.nextTime } ?: break
                val extractor = source.extractor
                val track = source.tracks[extractor.sampleTrackIndex]
                if (track == null) {
                    source.advance(base)
                    continue
                }
                val size = try {
                    extractor.readSampleData(buffer, 0)
                } catch (e: IllegalArgumentException) {
                    if (buffer.capacity() >= MAX_BUFFER) throw e
                    buffer = ByteBuffer.allocateDirect(buffer.capacity() * 2)
                    continue
                }
                if (size < 0) {
                    source.done = true
                    continue
                }
                val keyFrame = extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0
                if (track.video && keyFrame) sawVideoKeyFrame = true
                if (!track.video || sawVideoKeyFrame) {
                    val flags = if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    val frames = if (track.adts) AdtsFrames.split(buffer, size) else null
                    if (frames.isNullOrEmpty()) {
                        info.set(0, size, track.clock.adjust(extractor.sampleTime - base), flags)
                        buffer.position(0)
                        buffer.limit(size)
                        mx.writeSampleData(track.muxIndex, buffer, info)
                    } else {
                        // One TS PES packet usually carries several ADTS frames; MP4 wants one raw frame per sample.
                        val start = extractor.sampleTime - base
                        frames.forEachIndexed { i, frame ->
                            info.set(frame.offset, frame.length, track.clock.adjust(start + i * frame.durationUs), flags)
                            // Limit first: the previous frame left it below this frame's start.
                            buffer.limit(frame.offset + frame.length)
                            buffer.position(frame.offset)
                            mx.writeSampleData(track.muxIndex, buffer, info)
                        }
                    }
                    buffer.clear()
                }
                readBytes += size
                if (readBytes - lastReport >= PROGRESS_STEP) {
                    lastReport = readBytes
                    onProgress(readBytes.coerceAtMost(totalBytes), totalBytes)
                }
                source.advance(base)
            }
            mx.stop()
            mx.release()
            muxer = null
            output.delete()
            if (!tmp.renameTo(output)) throw IOException("Cannot move remuxed file to ${output.path}")
            onProgress(totalBytes, totalBytes)
            return Result.Done
        } catch (e: IOException) {
            return Result.Unsupported(e.message ?: "I/O error")
        } catch (e: IllegalStateException) {
            return Result.Unsupported(e.message ?: "muxer error")
        } catch (e: IllegalArgumentException) {
            return Result.Unsupported(e.message ?: "muxer error")
        } finally {
            sources.forEach { source -> quietly { source.extractor.release() } }
            muxer?.let { mx ->
                if (started) quietly { mx.stop() }
                quietly { mx.release() }
            }
            tmp.delete()
        }
    }

    /** Smallest presentation time among the first samples of every input, so the output starts at zero. */
    private fun timestampBase(inputs: List<File>): Long {
        var base = Long.MAX_VALUE
        for (input in inputs) {
            val extractor = MediaExtractor()
            try {
                extractor.setDataSource(input.path)
                for (i in 0 until extractor.trackCount) {
                    val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                    if (mime.startsWith("video/") || mime.startsWith("audio/")) extractor.selectTrack(i)
                }
                var n = 0
                while (n < PRESCAN_SAMPLES) {
                    val t = extractor.sampleTime
                    if (t < 0) break
                    base = minOf(base, t)
                    if (!extractor.advance()) break
                    n++
                }
            } finally {
                extractor.release()
            }
        }
        return if (base == Long.MAX_VALUE) 0 else base
    }

    private class Source(val extractor: MediaExtractor) {
        val tracks = HashMap<Int, Track>()
        var done = false
        var nextTime = 0L

        fun refresh(base: Long) {
            val t = extractor.sampleTime
            if (t < 0) done = true else nextTime = tracks[extractor.sampleTrackIndex]?.clock?.peek(t - base) ?: (t - base)
        }

        fun advance(base: Long) {
            if (!extractor.advance()) done = true else refresh(base)
        }
    }

    private class Track(val muxIndex: Int, val video: Boolean, val adts: Boolean) {
        val clock = TrackClock(video)
    }

    /**
     * Keeps one track's timestamps non-negative and continuous. A backwards jump (audio: any; video: more than
     * a GOP's worth of B-frame reordering) or a forward gap of more than [MAX_GAP_US] is a stream
     * discontinuity, so the track is re-based to continue one frame after the last sample.
     */
    private class TrackClock(private val video: Boolean) {
        private var offset = 0L
        private var last = -1L
        private var lastDelta = if (video) 40_000L else 23_000L

        fun peek(raw: Long): Long = (raw + offset).coerceAtLeast(0)

        fun adjust(raw: Long): Long {
            var t = raw + offset
            if (last >= 0) {
                val backwards = last - t
                val tolerance = if (video) 1_000_000L else 0L
                if (backwards > tolerance || t - last > MAX_GAP_US) {
                    val target = last + lastDelta
                    offset += target - t
                    t = target
                } else if (t > last) {
                    lastDelta = (t - last).coerceIn(1_000L, 100_000L)
                }
            }
            if (t < 0) t = 0
            if (t > last) last = t
            return t
        }
    }

    /** Teardown after a failure: the original error is what matters, not a second one from cleanup. */
    private inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (e: RuntimeException) {
            return
        }
    }

    private fun isAdtsCandidate(mime: String) = mime == MediaFormat.MIMETYPE_AUDIO_AAC

    /** MP4 needs an AudioSpecificConfig (`csd-0`); synthesise it from the format when the extractor left it out. */
    private fun ensureAacConfig(format: MediaFormat, mime: String) {
        if (mime != MediaFormat.MIMETYPE_AUDIO_AAC || format.containsKey("csd-0")) return
        if (!format.containsKey(MediaFormat.KEY_SAMPLE_RATE) || !format.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) return
        val rateIndex = SAMPLE_RATES.indexOf(format.getInteger(MediaFormat.KEY_SAMPLE_RATE)).takeIf { it >= 0 } ?: return
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT).coerceIn(1, 7)
        val profile = if (format.containsKey(MediaFormat.KEY_AAC_PROFILE)) format.getInteger(MediaFormat.KEY_AAC_PROFILE) else 2
        val config = byteArrayOf(
            ((profile shl 3) or (rateIndex shr 1)).toByte(),
            (((rateIndex and 1) shl 7) or (channels shl 3)).toByte(),
        )
        format.setByteBuffer("csd-0", ByteBuffer.wrap(config))
    }

    private companion object {
        const val MIN_BUFFER = 2 * 1024 * 1024
        const val MAX_BUFFER = 64 * 1024 * 1024
        const val PRESCAN_SAMPLES = 256
        const val PROGRESS_STEP = 4L * 1024 * 1024
        const val MAX_GAP_US = 10_000_000L
        val SAMPLE_RATES = intArrayOf(96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350)
    }
}
