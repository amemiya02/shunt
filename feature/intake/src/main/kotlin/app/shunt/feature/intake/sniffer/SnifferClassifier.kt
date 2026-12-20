package app.shunt.feature.intake.sniffer

import app.shunt.model.Links
import java.io.ByteArrayOutputStream

internal enum class ResourceKind { VIDEO, AUDIO, HLS, DASH, ARCHIVE, APP, DOCUMENT, TORRENT, FILE }

/** Decides which requests a page makes are worth offering as downloads. */
internal object SnifferClassifier {
    private val video = setOf("mp4", "mkv", "webm", "mov", "avi", "flv", "m4v", "wmv", "3gp", "mpg", "mpeg")
    private val audio = setOf("mp3", "flac", "m4a", "ogg", "oga", "opus", "wav", "wma", "ape", "alac")
    private val archives = setOf("zip", "rar", "7z", "tar", "gz", "tgz", "bz2", "xz", "zst", "iso", "img", "cab")
    private val apps = setOf("apk", "apks", "xapk", "apkm", "aab", "exe", "msi", "dmg", "pkg", "deb", "rpm", "appimage")
    private val documents = setOf("pdf", "epub", "mobi", "azw3", "djvu", "cbz", "cbr")

    /** Stream segments: each one is a fragment of a playlist, never something to save on its own. */
    private val segments = setOf("ts", "m4s", "aac", "vtt", "webvtt", "key", "m4f", "cmfv", "cmfa")

    fun classify(url: String, headers: Map<String, String> = emptyMap(), mimeType: String? = null): ResourceKind? {
        if (!isHttp(url)) return null
        val extension = extensionOf(url)
        if (extension in segments) return null
        byExtension(extension)?.let { return it }
        byMime(mimeType)?.let { return it }
        val dest = headers.entries.firstOrNull { it.key.equals("Sec-Fetch-Dest", ignoreCase = true) }?.value?.lowercase()
        if (dest == "video") return ResourceKind.VIDEO
        if (dest == "audio") return ResourceKind.AUDIO
        if (isSignedAttachment(url)) return ResourceKind.FILE
        return null
    }

    /** Classification for a response the WebView refused to render (DownloadListener): always a download. */
    fun classifyDownload(url: String, mimeType: String?, fileName: String?): ResourceKind =
        byExtension(fileName?.let(Links::extensionOf).orEmpty())
            ?: byMime(mimeType)
            ?: byExtension(extensionOf(url))
            ?: ResourceKind.FILE

    fun kindForExtension(extension: String): ResourceKind? = byExtension(extension.lowercase())

    /** Last path segment, percent-decoded; the host when the path is empty. */
    fun fileNameFromUrl(url: String): String {
        val path = Links.pathOf(url).substringAfter("://", "")
        val segment = path.substringAfter('/', "").substringAfterLast('/')
        val decoded = percentDecode(segment).trim()
        return decoded.ifEmpty { hostOf(url) }
    }

    fun hostOf(url: String): String {
        val authority = url.substringAfter("://", "").substringBefore('/').substringBefore('?').substringBefore('#')
        val host = authority.substringAfterLast('@')
        return if (host.startsWith('[')) host.substringBefore(']') + "]" else host.substringBefore(':').lowercase()
    }

    fun isHttp(url: String): Boolean = url.startsWith("http://", true) || url.startsWith("https://", true)

    private fun extensionOf(url: String): String {
        val last = Links.pathOf(url).substringAfter("://", "").substringAfter('/', "").substringAfterLast('/')
        return Links.extensionOf(percentDecode(last))
    }

    private fun byExtension(extension: String): ResourceKind? = when (extension) {
        "m3u8" -> ResourceKind.HLS
        "mpd" -> ResourceKind.DASH
        "torrent" -> ResourceKind.TORRENT
        in video -> ResourceKind.VIDEO
        in audio -> ResourceKind.AUDIO
        in archives -> ResourceKind.ARCHIVE
        in apps -> ResourceKind.APP
        in documents -> ResourceKind.DOCUMENT
        else -> null
    }

    private fun byMime(mime: String?): ResourceKind? {
        val m = mime?.substringBefore(';')?.trim()?.lowercase() ?: return null
        return when {
            m.contains("mpegurl") -> ResourceKind.HLS
            m == "application/dash+xml" -> ResourceKind.DASH
            m == "application/x-bittorrent" -> ResourceKind.TORRENT
            m.startsWith("video/") -> ResourceKind.VIDEO
            m.startsWith("audio/") -> ResourceKind.AUDIO
            m == "application/vnd.android.package-archive" || m == "application/x-msdownload" ||
                m == "application/x-apple-diskimage" || m == "application/vnd.debian.binary-package" -> ResourceKind.APP
            m == "application/pdf" || m == "application/epub+zip" -> ResourceKind.DOCUMENT
            m in archiveMimes -> ResourceKind.ARCHIVE
            else -> null
        }
    }

    private val archiveMimes = setOf(
        "application/zip", "application/x-zip-compressed", "application/vnd.rar", "application/x-rar-compressed",
        "application/x-7z-compressed", "application/x-tar", "application/gzip", "application/x-gzip",
        "application/x-bzip2", "application/x-xz", "application/zstd", "application/x-iso9660-image",
    )

    /** S3 / GCS / Azure style signed links that force a download via a query parameter. */
    private fun isSignedAttachment(url: String): Boolean {
        val query = url.substringAfter('?', "").substringBefore('#').lowercase()
        if (query.isEmpty()) return false
        return query.split('&').any { param ->
            val key = param.substringBefore('=')
            val value = percentDecode(param.substringAfter('=', ""))
            (key == "response-content-disposition" || key == "content-disposition" || key == "rscd") &&
                value.startsWith("attachment")
        }
    }

    fun percentDecode(value: String): String {
        if ('%' !in value) return value
        val out = ByteArrayOutputStream(value.length)
        var i = 0
        while (i < value.length) {
            if (value[i] == '%' && i + 2 <= value.lastIndex) {
                val hi = Character.digit(value[i + 1], 16)
                val lo = Character.digit(value[i + 2], 16)
                if (hi >= 0 && lo >= 0) {
                    out.write(hi * 16 + lo)
                    i += 3
                    continue
                }
            }
            val next = value.indexOf('%', i + 1).let { if (it < 0) value.length else it }
            out.write(value.substring(i, next).toByteArray(Charsets.UTF_8))
            i = next
        }
        return out.toString(Charsets.UTF_8.name())
    }
}
