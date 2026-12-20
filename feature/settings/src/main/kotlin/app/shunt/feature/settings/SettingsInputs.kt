package app.shunt.feature.settings

import app.shunt.model.Format

/** Speed limit presets in KB/s; 0 means unlimited, matching [app.shunt.model.ShuntSettings.maxDownloadKbps]. */
internal object SpeedLimits {
    val presets = listOf(0, 256, 512, 1024, 2048, 5 * 1024, 10 * 1024, 20 * 1024, 50 * 1024)
    const val MAX_KBPS = 10 * 1024 * 1024

    /** Null for unlimited, otherwise a speed formatted like every other speed in the app. */
    fun format(kbps: Int): String? = if (kbps <= 0) null else Format.speed(kbps.toLong() * 1024)

    /** Parses a custom KB/s value; null when it is not a whole number in 1..[MAX_KBPS]. */
    fun parseCustom(text: String): Int? = text.trim().toIntOrNull()?.takeIf { it in 1..MAX_KBPS }
}

internal enum class UserAgentIssue { CONTROL_CHARACTERS, TOO_LONG }

internal object UserAgents {
    const val MAX_LENGTH = 512

    /** A header value must not contain CR, LF or other control characters. */
    fun issueOf(value: String): UserAgentIssue? = when {
        value.any { it.code < 0x20 || it.code == 0x7f } -> UserAgentIssue.CONTROL_CHARACTERS
        value.length > MAX_LENGTH -> UserAgentIssue.TOO_LONG
        else -> null
    }
}

/** Snaps a raw slider value onto multiples of [step] counted from the start of [range]. */
internal fun snapToStep(raw: Float, range: IntRange, step: Int): Int {
    val offset = ((raw - range.first) / step).let { kotlin.math.round(it) }.toInt() * step
    return (range.first + offset).coerceIn(range)
}
