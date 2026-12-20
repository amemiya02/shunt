package app.shunt.feature.downloads

import app.shunt.model.ErrorCode
import app.shunt.model.Links
import app.shunt.model.TaskStatus
import java.text.BreakIterator
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

internal enum class PrimaryAction { PAUSE, RESUME, RETRY, REFRESH_LINK, OPEN, NONE }

internal fun primaryActionOf(status: TaskStatus, errorCode: ErrorCode?): PrimaryAction = when (status) {
    TaskStatus.QUEUED, TaskStatus.RUNNING, TaskStatus.WAITING_NETWORK, TaskStatus.SEEDING -> PrimaryAction.PAUSE
    TaskStatus.PAUSED -> PrimaryAction.RESUME
    TaskStatus.NEEDS_REFRESH -> PrimaryAction.REFRESH_LINK
    TaskStatus.FAILED -> if (errorCode == ErrorCode.LINK_EXPIRED) PrimaryAction.REFRESH_LINK else PrimaryAction.RETRY
    TaskStatus.COMPLETED -> PrimaryAction.OPEN
    TaskStatus.POSTPROCESSING -> PrimaryAction.NONE
}

internal enum class NextAction { RETRY, REFRESH_LINK, REMOVE }

/** Explanation shown for a stopped task, and the one action most likely to get it moving again. */
internal enum class ErrorAdvice(val next: NextAction) {
    NETWORK(NextAction.RETRY),
    HTTP_STATUS(NextAction.RETRY),
    LINK_EXPIRED(NextAction.REFRESH_LINK),
    DISK_FULL(NextAction.RETRY),
    IO(NextAction.RETRY),
    FILE_CHANGED(NextAction.REFRESH_LINK),
    UNSUPPORTED(NextAction.REMOVE),
    CANCELLED(NextAction.RETRY),
    CHECKSUM_MISMATCH(NextAction.RETRY),
    PERMISSION(NextAction.RETRY),
    UNKNOWN(NextAction.RETRY),
}

internal fun errorAdviceOf(status: TaskStatus, code: ErrorCode?): ErrorAdvice? = when (status) {
    TaskStatus.NEEDS_REFRESH -> if (code == ErrorCode.FILE_CHANGED) ErrorAdvice.FILE_CHANGED else ErrorAdvice.LINK_EXPIRED
    TaskStatus.FAILED -> when (code ?: ErrorCode.UNKNOWN) {
        ErrorCode.NETWORK -> ErrorAdvice.NETWORK
        ErrorCode.HTTP_STATUS -> ErrorAdvice.HTTP_STATUS
        ErrorCode.LINK_EXPIRED -> ErrorAdvice.LINK_EXPIRED
        ErrorCode.DISK_FULL -> ErrorAdvice.DISK_FULL
        ErrorCode.IO -> ErrorAdvice.IO
        ErrorCode.FILE_CHANGED -> ErrorAdvice.FILE_CHANGED
        ErrorCode.UNSUPPORTED -> ErrorAdvice.UNSUPPORTED
        ErrorCode.CANCELLED -> ErrorAdvice.CANCELLED
        ErrorCode.CHECKSUM_MISMATCH -> ErrorAdvice.CHECKSUM_MISMATCH
        ErrorCode.PERMISSION -> ErrorAdvice.PERMISSION
        ErrorCode.UNKNOWN -> ErrorAdvice.UNKNOWN
    }
    else -> null
}

internal enum class ChecksumState { NONE, PENDING, VERIFIED, MISMATCH }

/** Splits `sha256:<hex>` / `md5:<hex>`; a bare hex string is classified by its length. */
internal fun parseChecksum(value: String?): Pair<String, String>? {
    val v = value?.trim().orEmpty()
    if (v.isEmpty()) return null
    val colon = v.indexOf(':')
    if (colon > 0) return v.substring(0, colon).lowercase() to v.substring(colon + 1).trim()
    val algo = when (v.length) {
        64 -> "sha256"
        32 -> "md5"
        40 -> "sha1"
        else -> return null
    }
    return algo to v
}

internal fun checksumStateOf(expected: String?, actual: String?, status: TaskStatus, errorCode: ErrorCode?): ChecksumState {
    if (errorCode == ErrorCode.CHECKSUM_MISMATCH) return ChecksumState.MISMATCH
    val want = parseChecksum(expected) ?: return ChecksumState.NONE
    val got = parseChecksum(actual)
    if (got != null && got.first == want.first) {
        return if (got.second.equals(want.second, ignoreCase = true)) ChecksumState.VERIFIED else ChecksumState.MISMATCH
    }
    // The engine verifies any supported algorithm on completion and fails the task on mismatch.
    return if (status.isFinished) ChecksumState.VERIFIED else ChecksumState.PENDING
}

/** A file name cut into an ellipsizable [head] and a [tail] that must stay visible (end of stem + extension). */
internal data class NameParts(val head: String, val tail: String)

internal fun splitForMiddleEllipsis(name: String, stemTailChars: Int = 6): NameParts {
    val ext = Links.extensionOf(name)
    val extStart = if (ext.isNotEmpty() && !ext.contains(' ')) name.length - ext.length - 1 else name.length
    val stemLength = extStart
    if (stemLength <= 0) return NameParts(name, "")
    val keep = min(stemTailChars, stemLength / 2)
    var cut = extStart - keep
    if (cut <= 0) return NameParts(name, "")
    cut = graphemeBoundaryAtOrBefore(name, cut)
    if (cut <= 0 || cut >= name.length) return NameParts(name, "")
    return NameParts(name.substring(0, cut), name.substring(cut))
}

private fun graphemeBoundaryAtOrBefore(text: String, index: Int): Int {
    val it = BreakIterator.getCharacterInstance()
    it.setText(text)
    if (it.isBoundary(index)) return index
    val before = it.preceding(index)
    return if (before == BreakIterator.DONE) 0 else before
}

/** Direction of the first strong character, so a Latin name keeps its order inside an RTL layout and vice versa. */
internal fun isRtlText(text: String): Boolean {
    var i = 0
    while (i < text.length) {
        val cp = text.codePointAt(i)
        when (Character.getDirectionality(cp)) {
            Character.DIRECTIONALITY_RIGHT_TO_LEFT, Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC -> return true
            Character.DIRECTIONALITY_LEFT_TO_RIGHT -> return false
        }
        i += Character.charCount(cp)
    }
    return false
}

/** Fraction of pieces present in each of `min(buckets, pieces)` equal-width buckets. */
internal fun bucketPieces(bits: PieceBits, buckets: Int): FloatArray {
    val n = bits.size
    if (n == 0 || buckets <= 0) return FloatArray(0)
    val b = min(buckets, n)
    val out = FloatArray(b)
    for (i in 0 until b) {
        val from = (i.toLong() * n / b).toInt()
        val to = ((i + 1).toLong() * n / b).toInt()
        var have = 0
        for (j in from until to) if (bits[j]) have++
        out[i] = have.toFloat() / (to - from)
    }
    return out
}

/** A run of adjacent buckets that share one quantized heat level; [end] is exclusive. */
internal data class HeatRun(val start: Int, val end: Int, val level: Float)

/** Quantizes bucket fractions to [levels] steps (any non-zero bucket stays visible) and merges equal neighbours. */
internal fun heatRuns(buckets: FloatArray, levels: Int = 8): List<HeatRun> {
    if (buckets.isEmpty()) return emptyList()
    fun quantize(f: Float): Float = when {
        f <= 0f -> 0f
        f >= 1f -> 1f
        else -> max(1, (f * levels).roundToInt()).coerceAtMost(levels).toFloat() / levels
    }
    val runs = ArrayList<HeatRun>()
    var start = 0
    var level = quantize(buckets[0])
    for (i in 1 until buckets.size) {
        val l = quantize(buckets[i])
        if (l != level) {
            runs += HeatRun(start, i, level)
            start = i
            level = l
        }
    }
    runs += HeatRun(start, buckets.size, level)
    return runs
}

/** Starts of segments that appeared since [old]: the boundaries created by a work-steal split. */
internal fun splitBoundaries(old: List<SegmentUi>, new: List<SegmentUi>): List<Long> {
    if (old.isEmpty() || new.isEmpty()) return emptyList()
    val known = old.mapTo(HashSet(old.size * 2)) { it.start }
    return new.asSequence().map { it.start }.filter { it !in known && it > 0 }.toList()
}

private val NiceSteps = doubleArrayOf(1.0, 1.2, 1.5, 2.0, 2.5, 3.0, 4.0, 5.0, 6.0, 8.0, 10.0)

/** Smallest "round" value (1, 1.2, 1.5, 2, 2.5, 3, 4, 5, 6, 8 ×10ⁿ) ≥ [value]: a stable, readable chart scale. */
internal fun niceCeiling(value: Double): Double {
    if (value <= 0.0) return 0.0
    val base = 10.0.pow(floor(log10(value)))
    val m = value / base
    val step = NiceSteps.first { m <= it + 1e-9 }
    return step * base
}

/**
 * Fritsch–Carlson tangents for evenly spaced samples: a cubic Hermite curve through them never overshoots,
 * so a smoothed speed line can't dip below zero or above its peak.
 */
internal fun monotoneTangents(ys: FloatArray): FloatArray {
    val n = ys.size
    val m = FloatArray(n)
    if (n < 2) return m
    val d = FloatArray(n - 1) { ys[it + 1] - ys[it] }
    m[0] = d[0]
    m[n - 1] = d[n - 2]
    for (k in 1 until n - 1) m[k] = if (d[k - 1] * d[k] <= 0f) 0f else (d[k - 1] + d[k]) / 2f
    for (k in 0 until n - 1) {
        if (d[k] == 0f) {
            m[k] = 0f
            m[k + 1] = 0f
            continue
        }
        val a = m[k] / d[k]
        val b = m[k + 1] / d[k]
        val s = a * a + b * b
        if (s > 9f) {
            val t = 3f / sqrt(s)
            m[k] = t * a * d[k]
            m[k + 1] = t * b * d[k]
        }
    }
    return m
}

internal fun percentOf(fraction: Float): Int = floor(fraction.coerceIn(0f, 1f) * 100f).toInt()

/** One decimal for the large detail readout, never showing 100.0 before the last byte lands. */
internal fun precisePercent(fraction: Float): Double {
    val tenths = floor(fraction.coerceIn(0f, 1f) * 1000.0) / 10.0
    return if (fraction < 1f) min(tenths, 99.9) else 100.0
}
