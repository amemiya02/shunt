package app.shunt.system

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import app.shunt.model.DownloadTask
import app.shunt.system.storage.MimeTypes
import java.io.File

/** Declared in this module's manifest so it never collides with a FileProvider the app may declare itself. */
class ShuntFileProvider : FileProvider()

/** Builds intents that open or share downloaded files with other apps. */
object FileOpener {
    fun authority(context: Context): String = "${context.packageName}.shunt.files"

    /** content:// URI for [path], or null when the path is outside every shareable root. */
    fun uriFor(context: Context, path: String): Uri? = try {
        FileProvider.getUriForFile(context, authority(context), File(path))
    } catch (e: IllegalArgumentException) {
        null
    }

    fun mimeTypeOf(task: DownloadTask): String =
        MimeTypes.of(task.fileName).takeIf { it != MimeTypes.GENERIC }
            ?: task.mimeType?.takeIf { it.isNotBlank() && !it.contains("octet-stream") }
            ?: MimeTypes.GENERIC

    /** ACTION_VIEW for a finished file; null for directories, missing files, or when no app can open it. */
    fun viewIntent(context: Context, task: DownloadTask): Intent? {
        val file = File(task.finalPath)
        if (!file.isFile) return null
        val uri = uriFor(context, file.path) ?: return null
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, mimeTypeOf(task))
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        return intent.takeIf { it.resolveActivity(context.packageManager) != null }
    }

    fun shareIntent(context: Context, task: DownloadTask): Intent? {
        val file = File(task.finalPath)
        if (!file.isFile) return null
        val uri = uriFor(context, file.path) ?: return null
        val send = Intent(Intent.ACTION_SEND)
            .setType(mimeTypeOf(task))
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return Intent.createChooser(send, task.fileName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Starts [viewIntent]; false when nothing could open the file. */
    fun open(context: Context, task: DownloadTask): Boolean {
        val intent = viewIntent(context, task) ?: return false
        return try {
            context.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            false
        }
    }
}
