package app.shunt.engine.torrent

import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

internal sealed interface RangeSpec {
    /** Inclusive byte range inside the entity. */
    data class Satisfiable(val start: Long, val endInclusive: Long) : RangeSpec {
        val length: Long get() = endInclusive - start + 1
    }

    data object Unsatisfiable : RangeSpec
}

internal object HttpRange {
    /**
     * Parses a single `Range: bytes=` header against an entity of [size] bytes.
     * Returns null when the whole entity should be served: no header, another unit, several ranges or a malformed
     * value (RFC 9110 §14.2 lets a server ignore those).
     */
    fun parse(header: String?, size: Long): RangeSpec? {
        val value = header?.trim() ?: return null
        if (!value.startsWith("bytes=", ignoreCase = true)) return null
        val spec = value.substring("bytes=".length).trim()
        if (spec.contains(',')) return null
        val dash = spec.indexOf('-')
        if (dash < 0) return null
        val first = spec.substring(0, dash).trim()
        val last = spec.substring(dash + 1).trim()
        if (first.isEmpty()) {
            val suffix = digits(last) ?: return null
            if (suffix == 0L || size == 0L) return RangeSpec.Unsatisfiable
            return RangeSpec.Satisfiable(maxOf(0L, size - suffix), size - 1)
        }
        val start = digits(first) ?: return null
        val end = if (last.isEmpty()) {
            Long.MAX_VALUE
        } else {
            val parsed = digits(last) ?: return null
            if (parsed < start) return null
            parsed
        }
        if (start >= size) return RangeSpec.Unsatisfiable
        return RangeSpec.Satisfiable(start, minOf(end, size - 1))
    }

    private fun digits(s: String): Long? =
        if (s.isEmpty() || s.length > 18 || !s.all { it in '0'..'9' }) null else s.toLong()
}

internal data class StreamRoute(val taskId: String, val fileIndex: Int)

/** `/<token>/<taskId>/<fileIndex>/<name>` URLs of the local stream server. */
internal object StreamPaths {

    fun newToken(): String {
        val bytes = ByteArray(24)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun build(port: Int, token: String, taskId: String, fileIndex: Int, name: String): String =
        "http://127.0.0.1:$port/$token/${encode(taskId)}/$fileIndex/${encode(name.ifBlank { "file" })}"

    /** Resolves a request target; null for a wrong token or a malformed path. */
    fun parse(target: String, token: String): StreamRoute? {
        var path = target
        if (path.startsWith("http://", ignoreCase = true)) {
            path = path.substring("http://".length).let { rest -> rest.indexOf('/').let { if (it < 0) "/" else rest.substring(it) } }
        }
        path = path.substringBefore('#').substringBefore('?')
        if (!path.startsWith("/")) return null
        val parts = path.substring(1).split('/')
        if (parts.size < 3) return null
        if (!MessageDigest.isEqual(parts[0].toByteArray(), token.toByteArray())) return null
        val taskId = decode(parts[1])?.takeIf { it.isNotEmpty() } ?: return null
        val index = parts[2].takeIf { p -> p.isNotEmpty() && p.length <= 9 && p.all { it in '0'..'9' } }?.toInt()
            ?: return null
        return StreamRoute(taskId, index)
    }

    // The String-charset overloads: the Charset ones need API 33.
    private fun encode(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    private fun decode(s: String): String? = try {
        URLDecoder.decode(s, "UTF-8")
    } catch (_: IllegalArgumentException) {
        null
    }
}

internal object MimeTypes {
    private val byExtension = mapOf(
        "mp4" to "video/mp4", "m4v" to "video/x-m4v", "mkv" to "video/x-matroska", "webm" to "video/webm",
        "mov" to "video/quicktime", "avi" to "video/x-msvideo", "ts" to "video/mp2t", "m2ts" to "video/mp2t",
        "flv" to "video/x-flv", "wmv" to "video/x-ms-wmv", "3gp" to "video/3gpp", "mpg" to "video/mpeg",
        "mpeg" to "video/mpeg", "ogv" to "video/ogg",
        "mp3" to "audio/mpeg", "flac" to "audio/flac", "m4a" to "audio/mp4", "aac" to "audio/aac",
        "ogg" to "audio/ogg", "oga" to "audio/ogg", "opus" to "audio/opus", "wav" to "audio/wav",
        "wma" to "audio/x-ms-wma",
        "srt" to "application/x-subrip", "vtt" to "text/vtt", "ass" to "text/x-ssa", "ssa" to "text/x-ssa",
        "txt" to "text/plain", "nfo" to "text/plain", "pdf" to "application/pdf", "epub" to "application/epub+zip",
        "jpg" to "image/jpeg", "jpeg" to "image/jpeg", "png" to "image/png", "gif" to "image/gif",
        "webp" to "image/webp", "zip" to "application/zip", "apk" to "application/vnd.android.package-archive",
    )

    fun forName(name: String): String =
        byExtension[name.substringAfterLast('/').substringAfterLast('.', "").lowercase()] ?: "application/octet-stream"
}
