package app.shunt.system.core

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.security.MessageDigest

enum class ChecksumAlgorithm(val label: String, val jcaName: String, val hexLength: Int) {
    SHA256("sha256", "SHA-256", 64),
    MD5("md5", "MD5", 32),
}

data class ExpectedChecksum(val algorithm: ChecksumAlgorithm, val hex: String) {
    fun matches(actualHex: String): Boolean = hex.equals(actualHex.trim(), ignoreCase = true)

    /** Canonical form stored in [app.shunt.model.DownloadTask.expectedChecksum]: `sha256:<hex>`. */
    override fun toString(): String = "${algorithm.label}:$hex"
}

object Checksums {
    /**
     * Accepts `sha256:<hex>`, `SHA-256=<hex>`, `md5:<hex>` and bare hex (algorithm inferred from its length).
     * Returns null for anything else.
     */
    fun parse(text: String?): ExpectedChecksum? {
        val raw = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val separator = raw.indexOfFirst { it == ':' || it == '=' }
        val algorithmPart = if (separator > 0) raw.substring(0, separator).trim().lowercase().replace("-", "").replace("_", "") else null
        val hex = (if (separator > 0) raw.substring(separator + 1) else raw).trim().lowercase().replace(" ", "")
        if (hex.isEmpty() || !hex.all { it in '0'..'9' || it in 'a'..'f' }) return null
        val algorithm = when (algorithmPart) {
            null -> ChecksumAlgorithm.entries.firstOrNull { it.hexLength == hex.length }
            else -> ChecksumAlgorithm.entries.firstOrNull { it.label == algorithmPart }
        } ?: return null
        if (hex.length != algorithm.hexLength) return null
        return ExpectedChecksum(algorithm, hex)
    }

    /** Normalises an engine-reported SHA-256 (`<hex>` or `sha256:<hex>`) to `sha256:<hex>`; null when malformed. */
    fun normalizeSha256(value: String?): String? {
        val parsed = parse(value) ?: return null
        return if (parsed.algorithm == ChecksumAlgorithm.SHA256) parsed.toString() else null
    }

    suspend fun compute(
        file: File,
        algorithm: ChecksumAlgorithm,
        onProgress: ((done: Long, total: Long) -> Unit)? = null,
    ): String {
        val digest = MessageDigest.getInstance(algorithm.jcaName)
        val total = file.length()
        val buffer = ByteArray(BUFFER_SIZE)
        var done = 0L
        val context = currentCoroutineContext()
        file.inputStream().use { input ->
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
                done += read
                context.ensureActive()
                onProgress?.invoke(done, total)
            }
        }
        return toHex(digest.digest())
    }

    fun toHex(bytes: ByteArray): String {
        val chars = CharArray(bytes.size * 2)
        bytes.forEachIndexed { i, b ->
            val v = b.toInt() and 0xff
            chars[i * 2] = HEX[v ushr 4]
            chars[i * 2 + 1] = HEX[v and 0x0f]
        }
        return String(chars)
    }

    private const val BUFFER_SIZE = 1 shl 20
    private val HEX = "0123456789abcdef".toCharArray()
}
