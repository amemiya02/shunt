package app.shunt.feature.downloads

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ContentUris
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import app.shunt.model.Links
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume

/** Declared in this module's manifest; a subclass so it cannot collide with another module's FileProvider entry. */
class DownloadsFileProvider : FileProvider(R.xml.downloads_file_paths)

internal enum class LaunchResult { OK, NO_APP, MISSING, FOLDER }

/**
 * Hands finished files to other apps. Prefers the file's MediaStore `content://` URI (what galleries and players
 * expect), scans it in if it is not indexed yet, and only then falls back to this module's FileProvider.
 */
internal class FileLauncher(private val context: Context) {

    private val authority = "${context.packageName}.downloads.files"

    suspend fun open(path: String, mimeType: String?): LaunchResult {
        val file = File(path)
        val (exists, isDirectory) = withContext(Dispatchers.IO) { file.exists() to file.isDirectory }
        if (!exists) return LaunchResult.MISSING
        if (isDirectory) return openFolder(file)
        val mime = mimeFor(file.name, mimeType)
        return startWithUri(file, mime) { uri -> Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime) }
    }

    suspend fun share(path: String, mimeType: String?, chooserTitle: String): LaunchResult {
        val file = File(path)
        val (exists, isDirectory) = withContext(Dispatchers.IO) { file.exists() to file.isDirectory }
        if (!exists) return LaunchResult.MISSING
        if (isDirectory) return LaunchResult.FOLDER
        val mime = mimeFor(file.name, mimeType)
        return startWithUri(file, mime) { uri ->
            val send = Intent(Intent.ACTION_SEND)
                .setType(mime)
                .putExtra(Intent.EXTRA_STREAM, uri)
            send.clipData = ClipData.newRawUri(file.name, uri)
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            Intent.createChooser(send, chooserTitle)
        }
    }

    /** Plays the engine's local stream URL in whatever video player the user has. */
    fun play(url: String, fileName: String, mimeType: String?): LaunchResult {
        val mime = mimeFor(fileName, mimeType).takeIf { it.startsWith("video/") || it.startsWith("audio/") } ?: "video/*"
        return start(Intent(Intent.ACTION_VIEW).setDataAndType(Uri.parse(url), mime))
    }

    private suspend fun startWithUri(file: File, mime: String, build: (Uri) -> Intent): LaunchResult {
        val mediaUri = withContext(Dispatchers.IO) { mediaStoreUri(file) ?: scan(file, mime) }
        if (mediaUri != null) {
            try {
                return start(build(mediaUri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            } catch (_: SecurityException) {
                // Not ours to grant (e.g. indexed under another owner): fall through to FileProvider.
            }
        }
        val providerUri = try {
            FileProvider.getUriForFile(context, authority, file)
        } catch (_: IllegalArgumentException) {
            return LaunchResult.MISSING
        }
        return start(build(providerUri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
    }

    private fun start(intent: Intent): LaunchResult {
        if (context.findActivity() == null) intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            LaunchResult.OK
        } catch (_: ActivityNotFoundException) {
            LaunchResult.NO_APP
        }
    }

    private fun openFolder(dir: File): LaunchResult {
        val root = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
        val path = dir.absolutePath
        if (!path.startsWith("$root/")) return LaunchResult.FOLDER
        val docId = "primary:" + path.removePrefix("$root/")
        val uri = DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, docId)
        val result = start(Intent(Intent.ACTION_VIEW).setDataAndType(uri, DocumentsContract.Document.MIME_TYPE_DIR))
        return if (result == LaunchResult.NO_APP) LaunchResult.FOLDER else result
    }

    private fun mediaStoreUri(file: File): Uri? {
        val collection = MediaStore.Files.getContentUri("external")
        val projection = arrayOf(MediaStore.Files.FileColumns._ID, MediaStore.Files.FileColumns.MEDIA_TYPE)
        return try {
            context.contentResolver.query(
                collection,
                projection,
                "${MediaStore.MediaColumns.DATA}=?",
                arrayOf(file.absolutePath),
                null,
            )?.use { c ->
                if (!c.moveToFirst()) return null
                val id = c.getLong(0)
                val base = when (c.getInt(1)) {
                    MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    MediaStore.Files.FileColumns.MEDIA_TYPE_AUDIO -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
                    MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                    else -> collection
                }
                ContentUris.withAppendedId(base, id)
            }
        } catch (_: SecurityException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** MediaStore only indexes shared storage; app-private and Android/data paths go straight to FileProvider. */
    private suspend fun scan(file: File, mime: String): Uri? {
        val shared = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
        val path = file.absolutePath
        if (!path.startsWith("$shared/") || path.startsWith("$shared/Android/")) return null
        return withTimeoutOrNull(SCAN_TIMEOUT_MS) {
            suspendCancellableCoroutine { cont ->
                MediaScannerConnection.scanFile(context, arrayOf(path), arrayOf(mime)) { _, uri ->
                    if (cont.isActive) cont.resume(uri)
                }
            }
        }
    }

    private companion object {
        const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"
        const val SCAN_TIMEOUT_MS = 3_000L
    }
}

internal fun mimeFor(fileName: String, declared: String?): String {
    val clean = declared?.substringBefore(';')?.trim()?.lowercase()
    if (!clean.isNullOrEmpty() && clean != "application/octet-stream" && clean != "binary/octet-stream") return clean
    val ext = Links.extensionOf(fileName)
    return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
