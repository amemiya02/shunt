package app.shunt.engine.torrent

import app.shunt.model.Links
import java.io.File
import java.net.URI
import java.net.URLDecoder

/** Where a torrent comes from, decided from the link alone. */
internal enum class SourceKind { MAGNET, LOCAL_FILE, REMOTE_FILE }

internal object TorrentSources {

    fun classify(url: String): SourceKind? {
        val trimmed = url.trim()
        return when {
            trimmed.startsWith("magnet:?", ignoreCase = true) -> SourceKind.MAGNET
            !Links.isTorrentFile(trimmed) -> null
            trimmed.startsWith("/") -> SourceKind.LOCAL_FILE
            trimmed.startsWith("file:", ignoreCase = true) -> SourceKind.LOCAL_FILE
            trimmed.startsWith("http://", ignoreCase = true) || trimmed.startsWith("https://", ignoreCase = true) ->
                SourceKind.REMOTE_FILE
            else -> null
        }
    }

    /** Filesystem path of an absolute path or `file:` URL. */
    fun localFile(url: String): File {
        val trimmed = url.trim()
        if (trimmed.startsWith("/")) return File(trimmed)
        val parsed = runCatching { URI(trimmed).path }.getOrNull()
        if (!parsed.isNullOrEmpty()) return File(parsed)
        val raw = trimmed.substringAfter(':').trimStart('/')
        val decoded = runCatching { URLDecoder.decode(raw.replace("+", "%2B"), "UTF-8") }.getOrDefault(raw)
        return File("/$decoded")
    }
}
