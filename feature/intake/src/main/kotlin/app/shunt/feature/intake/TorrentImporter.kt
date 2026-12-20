package app.shunt.feature.intake

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.net.toUri
import app.shunt.model.ErrorCode
import app.shunt.model.IntakeRequest
import app.shunt.model.ShuntException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/**
 * Engines take a torrent as a magnet link or an absolute path to a `.torrent` file. Files handed over as
 * `content://` or `file://` URIs (share sheet, file managers, the picker) are copied into app storage first,
 * because the grant behind a content URI does not outlive the activity that received it.
 */
internal class TorrentImporter(private val context: Context) {

    suspend fun prepare(intake: IntakeRequest): IntakeRequest {
        val url = intake.request.url
        val scheme = url.substringBefore(':', "").lowercase()
        if (scheme != "content" && scheme != "file") return intake
        return withContext(Dispatchers.IO) {
            val uri = url.toUri()
            val name = displayName(uri)
            val path = copy(uri)
            intake.copy(
                request = intake.request.copy(url = path),
                suggestedFileName = intake.suggestedFileName ?: name?.removeSuffix(".torrent"),
            )
        }
    }

    private fun copy(uri: Uri): String {
        val dir = File(context.noBackupFilesDir, "torrents").apply { mkdirs() }
        val temp = File.createTempFile("import", ".part", dir)
        try {
            val digest = MessageDigest.getInstance("SHA-1")
            val stream = when (uri.scheme) {
                "file" -> openPlainFile(uri)
                else -> context.contentResolver.openInputStream(uri)
            } ?: throw ShuntException(ErrorCode.IO, "Cannot open $uri")
            var total = 0L
            var first = -1
            stream.use { input ->
                temp.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (first < 0 && read > 0) first = buffer[0].toInt()
                        total += read
                        if (total > MAX_TORRENT_BYTES) throw ShuntException(ErrorCode.UNSUPPORTED, "File is too large to be a .torrent")
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                    }
                }
            }
            // Every torrent is a bencoded dictionary, which always starts with 'd'.
            if (first != 'd'.code) throw ShuntException(ErrorCode.UNSUPPORTED, "Not a .torrent file")
            val hex = digest.digest().joinToString("") { "%02x".format(it) }
            val target = File(dir, "$hex.torrent")
            if (!target.exists() && !temp.renameTo(target)) throw ShuntException(ErrorCode.IO, "Cannot store the .torrent file")
            return target.absolutePath
        } catch (e: SecurityException) {
            throw ShuntException(ErrorCode.PERMISSION, e.message ?: "Permission denied", e)
        } catch (e: IOException) {
            throw ShuntException(ErrorCode.IO, e.message ?: "Cannot read the file", e)
        } finally {
            temp.delete()
        }
    }

    /** Another app must not be able to make Shunt read its own private files through a `file://` link. */
    private fun openPlainFile(uri: Uri): java.io.InputStream {
        val file = File(uri.path ?: throw ShuntException(ErrorCode.IO, "Missing file path")).canonicalFile
        val privateRoot = context.dataDir.canonicalPath
        if (file.path == privateRoot || file.path.startsWith("$privateRoot/")) {
            throw ShuntException(ErrorCode.PERMISSION, "Refusing to read app-private files")
        }
        return file.inputStream()
    }

    private fun displayName(uri: Uri): String? {
        if (uri.scheme == "file") return uri.lastPathSegment
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull()
    }

    private companion object {
        const val MAX_TORRENT_BYTES = 32L * 1024 * 1024
    }
}
