package app.shunt.system.update

/** Semantic-version parsing and comparison for GitHub release tags (`v1.2.3`, `1.2.3-beta.2`). */
object Versions {
    data class Version(val numbers: List<Int>, val preRelease: List<String>) : Comparable<Version> {
        override fun compareTo(other: Version): Int {
            val width = maxOf(numbers.size, other.numbers.size)
            for (i in 0 until width) {
                val diff = numbers.getOrElse(i) { 0 }.compareTo(other.numbers.getOrElse(i) { 0 })
                if (diff != 0) return diff
            }
            if (preRelease.isEmpty() || other.preRelease.isEmpty()) {
                // A release ranks above any pre-release of the same numbers.
                return other.preRelease.size.coerceAtMost(1) - preRelease.size.coerceAtMost(1)
            }
            for (i in 0 until minOf(preRelease.size, other.preRelease.size)) {
                val diff = comparePreRelease(preRelease[i], other.preRelease[i])
                if (diff != 0) return diff
            }
            return preRelease.size.compareTo(other.preRelease.size)
        }

        private fun comparePreRelease(a: String, b: String): Int {
            val na = a.toLongOrNull()
            val nb = b.toLongOrNull()
            return when {
                na != null && nb != null -> na.compareTo(nb)
                na != null -> -1
                nb != null -> 1
                else -> a.compareTo(b)
            }
        }
    }

    fun parse(text: String?): Version? {
        val raw = text?.trim()?.removePrefix("v")?.removePrefix("V")?.substringBefore('+') ?: return null
        if (raw.isEmpty()) return null
        val core = raw.substringBefore('-')
        val pre = raw.substringAfter('-', "")
        val numbers = core.split('.').map { it.toIntOrNull() ?: return null }
        if (numbers.isEmpty() || numbers.any { it < 0 }) return null
        val preRelease = if (pre.isEmpty()) emptyList() else pre.split('.').filter { it.isNotEmpty() }
        return Version(numbers, preRelease)
    }

    /** True when [candidate] is strictly newer than [installed]; false when either cannot be parsed. */
    fun isNewer(candidate: String?, installed: String?): Boolean {
        val remote = parse(candidate) ?: return false
        val local = parse(installed) ?: return false
        return remote > local
    }

    /** `v1.2.3` → `1.2.3`. */
    fun display(tag: String): String = tag.trim().removePrefix("v").removePrefix("V")
}

/** A downloadable file attached to a GitHub release. */
data class ReleaseAsset(val name: String, val url: String, val sizeBytes: Long)

object ReleaseAssets {
    /** The APK built for the device's primary ABI (`*-arm64-v8a.apk`), else the universal APK, else null. */
    fun select(assets: List<ReleaseAsset>, supportedAbis: List<String>): ReleaseAsset? {
        val apks = assets.filter { it.name.endsWith(".apk", ignoreCase = true) }
        val primary = supportedAbis.firstOrNull()
        if (primary != null) {
            apks.firstOrNull { it.name.endsWith("-$primary.apk", ignoreCase = true) }?.let { return it }
        }
        return apks.firstOrNull { it.name.endsWith("-universal.apk", ignoreCase = true) }
    }
}
