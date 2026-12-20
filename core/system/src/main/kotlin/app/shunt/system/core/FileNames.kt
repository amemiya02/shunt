package app.shunt.system.core

import app.shunt.model.Links
import java.util.UUID

object FileNames {
    private val compoundExtensions = listOf("tar.gz", "tar.bz2", "tar.xz", "tar.zst", "tar.lz4")
    private val counter = Regex("""^(.*) \((\d{1,6})\)$""")

    /** Splits `name.ext` into base and extension (extension includes the dot; empty when there is none). */
    fun split(name: String): Pair<String, String> {
        val lower = name.lowercase()
        for (ext in compoundExtensions) {
            if (lower.endsWith(".$ext") && name.length > ext.length + 1) {
                val cut = name.length - ext.length - 1
                return name.substring(0, cut) to name.substring(cut)
            }
        }
        val dot = name.lastIndexOf('.')
        if (dot <= 0) return name to ""
        val extLength = name.length - dot - 1
        if (extLength !in 1..8 || name.substring(dot + 1).any { it.isWhitespace() }) return name to ""
        return name.substring(0, dot) to name.substring(dot)
    }

    /**
     * Returns [name], or the first free `name (n).ext` when [isTaken] says it is in use.
     * An existing counter is continued (`a (2).zip` → `a (3).zip`) instead of nested.
     */
    fun dedupe(name: String, isTaken: (String) -> Boolean): String {
        if (!isTaken(name)) return name
        val (base, ext) = split(name)
        val match = counter.matchEntire(base)
        val stem = match?.groupValues?.get(1)?.takeIf { it.isNotEmpty() } ?: base
        var n = match?.groupValues?.get(2)?.toIntOrNull()?.plus(1) ?: 1
        repeat(MAX_ATTEMPTS) {
            val candidate = "$stem ($n)$ext"
            if (!isTaken(candidate)) return candidate
            n++
        }
        return "$stem (${UUID.randomUUID().toString().take(8)})$ext"
    }

    /**
     * Returns [name], or the first free `name (n)` when [isTaken] says it is in use. Folder names have no extension
     * and an existing counter is not continued, so [isCounterFolder] can recognise the result. When a counter is
     * added the base is cut to [Links.MAX_NAME_BYTES] UTF-8 bytes so the result still fits in a file name.
     */
    fun dedupeFolder(name: String, isTaken: (String) -> Boolean): String {
        if (!isTaken(name)) return name
        val base = counterBase(name)
        for (n in 1..MAX_ATTEMPTS) {
            val candidate = "$base ($n)"
            if (!isTaken(candidate)) return candidate
        }
        return "$base (${UUID.randomUUID().toString().take(8)})"
    }

    /** True when [folder] is what [dedupeFolder] makes of [name] once [name] itself is taken. */
    fun isCounterFolder(folder: String, name: String): Boolean {
        val match = counter.matchEntire(folder) ?: return false
        return match.groupValues[1] == counterBase(name)
    }

    private fun counterBase(name: String): String = Links.truncateUtf8(name, Links.MAX_NAME_BYTES).trimEnd()

    /** Replaces (or adds) the extension: `master.m3u8` → `master.mp4`. */
    fun withExtension(name: String, extension: String): String {
        val (base, current) = split(name)
        return if (current.equals(".$extension", ignoreCase = true)) name else "$base.$extension"
    }

    private const val MAX_ATTEMPTS = 10_000
}
