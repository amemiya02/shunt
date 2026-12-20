package app.shunt.model

/** Pure helpers shared by intake, UI and the controller. */
object Links {
    private val urlRegex = Regex("""(?i)\b(?:https?://[^\s<>"'`]+|magnet:\?[^\s<>"'`]+)""")
    private val trailing = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '>', '，', '。', '；', '）', '】')

    /** All http(s) and magnet links in free text, in order, de-duplicated. */
    fun extract(text: String?): List<String> {
        if (text.isNullOrBlank()) return emptyList()
        return urlRegex.findAll(text).map { it.value.trimEnd(*trailing) }.filter { it.length > 10 }.distinct().toList()
    }

    fun isMagnet(url: String): Boolean = url.startsWith("magnet:", ignoreCase = true)

    fun isTorrentFile(url: String): Boolean = pathOf(url).endsWith(".torrent", ignoreCase = true)

    fun isHls(url: String, mime: String? = null): Boolean =
        pathOf(url).endsWith(".m3u8", true) || mime?.contains("mpegurl", true) == true

    fun isDash(url: String, mime: String? = null): Boolean =
        pathOf(url).endsWith(".mpd", true) || mime?.contains("dash+xml", true) == true

    /** URL without query and fragment. */
    fun pathOf(url: String): String = url.substringBefore('#').substringBefore('?')

    fun extensionOf(fileName: String): String = fileName.substringAfterLast('.', "").lowercase().takeIf { it.length in 1..8 } ?: ""

    private val video = setOf("mp4", "mkv", "webm", "mov", "avi", "flv", "ts", "m4v", "wmv", "3gp")
    private val audio = setOf("mp3", "flac", "m4a", "aac", "ogg", "opus", "wav", "wma")
    private val archives = setOf("zip", "rar", "7z", "tar", "gz", "bz2", "xz", "zst", "iso", "img")
    private val apps = setOf("apk", "apks", "xapk", "apkm", "exe", "msi", "dmg", "deb", "rpm", "appimage")
    private val docs = setOf("pdf", "epub", "mobi", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "md", "csv")
    private val images = setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "avif", "svg", "bmp")

    /** Category sub-folder for a file name; "Other" when unknown. */
    fun categoryOf(fileName: String): String = when (extensionOf(fileName)) {
        in video -> "Video"
        in audio -> "Audio"
        in archives -> "Archives"
        in apps -> "Apps"
        in docs -> "Docs"
        in images -> "Images"
        "torrent" -> "Torrents"
        else -> "Other"
    }

    /**
     * Strip path separators and control characters and fit the name into [MAX_NAME_BYTES] UTF-8 bytes, keeping
     * its extension; never returns blank. File systems allow 255 bytes per name, and a ` (n)` counter plus the
     * `.shunt.part` suffix must still fit.
     */
    fun sanitizeFileName(name: String?): String {
        val cleaned = name.orEmpty().replace(Regex("""[\\/:*?"<>|\u0000-\u001f]"""), "_").trim().trim('.')
        return fitUtf8(cleaned, MAX_NAME_BYTES).ifBlank { "download" }
    }

    const val MAX_NAME_BYTES = 200

    /** [name] shortened to at most [maxBytes] UTF-8 bytes: the part before the extension is cut, the extension kept. */
    fun fitUtf8(name: String, maxBytes: Int): String {
        if (utf8Length(name) <= maxBytes) return name
        val dot = name.lastIndexOf('.')
        val ext = if (dot > 0 && name.length - dot - 1 in 1..8 && name.substring(dot + 1).none { it.isWhitespace() }) name.substring(dot) else ""
        val extBytes = utf8Length(ext)
        if (ext.isEmpty() || extBytes >= maxBytes) return truncateUtf8(name, maxBytes).trimEnd()
        val base = truncateUtf8(name.substring(0, dot), maxBytes - extBytes).trimEnd(' ', '.')
        return if (base.isEmpty()) truncateUtf8(name, maxBytes).trimEnd() else base + ext
    }

    /** The longest prefix of [text] that takes at most [maxBytes] in UTF-8, never splitting a code point. */
    fun truncateUtf8(text: String, maxBytes: Int): String {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val width = utf8Width(cp)
            if (bytes + width > maxBytes) break
            bytes += width
            i += Character.charCount(cp)
        }
        return text.substring(0, i)
    }

    fun utf8Length(text: String): Int {
        var bytes = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            bytes += utf8Width(cp)
            i += Character.charCount(cp)
        }
        return bytes
    }

    // A lone surrogate is counted as the 3 bytes of its own encoding, the most any encoder spends on it.
    private fun utf8Width(cp: Int): Int = when {
        cp < 0x80 -> 1
        cp < 0x800 -> 2
        cp < 0x10000 -> 3
        else -> 4
    }
}
