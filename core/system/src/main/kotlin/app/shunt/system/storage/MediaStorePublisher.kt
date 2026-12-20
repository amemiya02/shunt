package app.shunt.system.storage

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import app.shunt.system.core.FileNames
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException

/** Moves finished files from app-specific storage into public `Download/…` through MediaStore (API 29+). */
@RequiresApi(Build.VERSION_CODES.Q)
class MediaStorePublisher(context: Context) {
    private val resolver: ContentResolver = context.applicationContext.contentResolver

    /** Public folders a running publish has picked but may not have created on disk yet. */
    private val pickedFolders = HashSet<String>()

    /**
     * Publishes [source] (a file, or a multi-file torrent's folder) under [relativeDir] and returns the public path
     * of the file / folder. All or nothing: the private copy is deleted only after every file is committed and
     * [onCommitted] has returned (it makes the new location durable); a failure or cancellation before that deletes
     * every row created so far, leaving the private payload whole. A folder gets a fresh public name instead of
     * being merged into an existing folder; a single file may be renamed by MediaStore on conflict.
     */
    suspend fun publish(
        source: File,
        relativeDir: String,
        onProgress: (Long, Long) -> Unit,
        onCommitted: suspend (File) -> Unit,
    ): File {
        val parent = relativeDir.trimEnd('/')
        val files = if (source.isDirectory) source.walkTopDown().filter { it.isFile }.toList() else listOf(source)
        val progress = Progress(files.sumOf { it.length() }, onProgress)
        val created = ArrayList<Uri>()
        val folder = if (source.isDirectory) pickFolder(parent, source.name) else null
        val published = try {
            if (folder == null) {
                val uri = copy(source, parent, progress, created)
                resolvePath(uri) ?: publicFile("$parent/${source.name}")
            } else {
                val base = "$parent/$folder"
                for (file in files) {
                    val sub = file.parentFile!!.relativeTo(source).path
                    copy(file, if (sub.isEmpty()) base else "$base/$sub", progress, created)
                }
                publicFile(base)
            }
        } catch (e: Throwable) {
            withContext(NonCancellable) { rollback(created, e) }
            throw e
        } finally {
            if (folder != null) synchronized(pickedFolders) { pickedFolders -= "$parent/$folder" }
        }
        try {
            onCommitted(published)
        } finally {
            if (source.isDirectory) source.deleteRecursively() else source.delete()
        }
        return published
    }

    /** Inserts a pending row for [file], copies its bytes and commits the row; the row is in [created] from the start. */
    private suspend fun copy(file: File, relativeDir: String, progress: Progress, created: MutableList<Uri>): Uri {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, MimeTypes.of(file.name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$relativeDir/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: throw IOException("MediaStore refused ${file.name}")
        created += uri
        val sink = resolver.openOutputStream(uri, "w") ?: throw IOException("Cannot write ${file.name}")
        sink.use { out ->
            FileInputStream(file).use { input ->
                val buffer = ByteArray(BUFFER_SIZE)
                val context = currentCoroutineContext()
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    out.write(buffer, 0, read)
                    progress.advance(read.toLong())
                    context.ensureActive()
                }
            }
        }
        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        return uri
    }

    private fun rollback(created: List<Uri>, error: Throwable) {
        for (uri in created) {
            try {
                resolver.delete(uri, null, null)
            } catch (cleanup: RuntimeException) {
                error.addSuppressed(cleanup)
            }
        }
    }

    /** `name`, or the first `name (n)` that no folder on disk, no row of this app and no running publish uses. */
    private fun pickFolder(parent: String, name: String): String = synchronized(pickedFolders) {
        FileNames.dedupeFolder(name) { candidate ->
            val relative = "$parent/$candidate"
            relative in pickedFolders || publicFile(relative).exists() || hasRowsUnder(relative)
        }.also { pickedFolders += "$parent/$it" }
    }

    private fun hasRowsUnder(relative: String): Boolean {
        val escaped = relative.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val column = MediaStore.MediaColumns.RELATIVE_PATH
        return try {
            resolver.query(
                MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL),
                arrayOf(MediaStore.MediaColumns._ID),
                "$column = ? OR $column LIKE ? ESCAPE '\\'",
                arrayOf("$relative/", "$escaped/%"),
                null,
            )?.use { it.moveToFirst() } ?: false
        } catch (e: RuntimeException) {
            false
        }
    }

    /** MediaStore may rename on conflict (`name (1).ext`), so read back the name it actually used. */
    private fun resolvePath(uri: Uri): File? =
        resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)?.use { c ->
            if (!c.moveToFirst() || c.isNull(0) || c.isNull(1)) return null
            File(publicFile(c.getString(1)), c.getString(0))
        }

    @Suppress("DEPRECATION")
    private fun publicFile(relative: String): File = File(Environment.getExternalStorageDirectory(), relative)

    /** Deletes a file this app published, when the plain file API is not allowed to. */
    fun deleteByPath(file: File): Boolean {
        @Suppress("DEPRECATION")
        val column = MediaStore.MediaColumns.DATA
        return try {
            resolver.delete(MediaStore.Files.getContentUri(MediaStore.VOLUME_EXTERNAL), "$column = ?", arrayOf(file.absolutePath)) > 0
        } catch (e: SecurityException) {
            false
        }
    }

    private class Progress(val total: Long, val sink: (Long, Long) -> Unit) {
        var done = 0L
        fun advance(bytes: Long) {
            done += bytes
            sink(done, total)
        }
    }

    private companion object {
        const val BUFFER_SIZE = 1 shl 20
    }
}
