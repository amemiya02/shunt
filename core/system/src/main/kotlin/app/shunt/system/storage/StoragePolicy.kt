package app.shunt.system.storage

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.core.net.toUri
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import app.shunt.model.ErrorCode
import app.shunt.model.Links
import app.shunt.model.ShuntException
import app.shunt.model.ShuntSettings
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * Where bytes go.
 *
 * With all-files access (API 30+: `MANAGE_EXTERNAL_STORAGE`; below: the legacy write permission) engines
 * write straight into `Download/Shunt` (or the user's root). Without it they write into app-specific
 * external storage and finished files are published through MediaStore afterwards.
 */
class StoragePolicy(context: Context) {
    private val app = context.applicationContext

    @Suppress("DEPRECATION")
    val publicRoot: File
        get() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), PUBLIC_FOLDER)

    val privateRoot: File by lazy { File(app.getExternalFilesDir(null) ?: app.filesDir, "downloads") }
    val stateRoot: File by lazy { File(app.filesDir, "engine-state") }
    private val importRoot: File by lazy { File(app.filesDir, "imports") }

    fun hasAllFilesAccess(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        Environment.isExternalStorageManager()
    } else {
        ContextCompat.checkSelfPermission(app, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    }

    fun root(settings: ShuntSettings): File = when {
        !hasAllFilesAccess() -> privateRoot
        settings.downloadRoot.isNotBlank() -> File(settings.downloadRoot)
        else -> publicRoot
    }

    /** True for paths in app-specific storage, which other apps cannot see and which uninstall wipes. */
    fun isPrivate(path: String): Boolean {
        val roots = listOfNotNull(app.getExternalFilesDir(null)?.parentFile?.path, app.filesDir.parentFile?.path, privateRoot.path)
        return roots.any { root -> path == root || path.startsWith("$root/") }
    }

    /** `Download/Shunt[/<category>]`, relative to the primary volume, for MediaStore. */
    fun publicRelativeDir(category: String?): String =
        "${Environment.DIRECTORY_DOWNLOADS}/$PUBLIC_FOLDER" + (category?.let { "/$it" } ?: "")

    fun freeBytes(directory: File): Long {
        var probe: File? = directory
        while (probe != null && !probe.exists()) probe = probe.parentFile
        probe ?: return -1
        return try {
            StatFs(probe.path).availableBytes
        } catch (e: IllegalArgumentException) {
            -1
        }
    }

    fun stateDir(taskId: String): File = File(stateRoot, taskId)

    /** Copies a shared `.torrent` document into private storage; other content types are rejected. */
    fun importTorrent(uriString: String): String {
        val uri = uriString.toUri()
        val resolver = app.contentResolver
        val displayName = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
        }
        val mime = resolver.getType(uri)
        val isTorrent = mime.equals(TORRENT_MIME, ignoreCase = true) ||
            displayName?.endsWith(".torrent", ignoreCase = true) == true ||
            Links.isTorrentFile(uriString)
        if (!isTorrent) throw ShuntException(ErrorCode.UNSUPPORTED, "Unsupported document: ${displayName ?: mime ?: uriString}")
        importRoot.mkdirs()
        val target = File(importRoot, "${UUID.randomUUID()}.torrent")
        try {
            val input = resolver.openInputStream(uri) ?: throw IOException("Cannot open $uriString")
            input.use { source ->
                target.outputStream().use { sink ->
                    val buffer = ByteArray(64 * 1024)
                    var copied = 0L
                    while (true) {
                        val read = source.read(buffer)
                        if (read < 0) break
                        copied += read
                        if (copied > MAX_TORRENT_BYTES) throw ShuntException(ErrorCode.UNSUPPORTED, "Torrent file too large")
                        sink.write(buffer, 0, read)
                    }
                }
            }
        } catch (e: SecurityException) {
            target.delete()
            throw ShuntException(ErrorCode.PERMISSION, e.message ?: "Permission denied", e)
        } catch (e: IOException) {
            target.delete()
            throw ShuntException(ErrorCode.IO, e.message ?: "Cannot read document", e)
        } catch (e: ShuntException) {
            target.delete()
            throw e
        }
        return target.absolutePath
    }

    fun deleteImport(url: String) {
        val file = File(url)
        if (file.parentFile?.path == importRoot.path) file.delete()
    }

    fun pruneImports(referenced: Set<String>) {
        val cutoff = System.currentTimeMillis() - IMPORT_TTL_MS
        importRoot.listFiles()?.forEach { file ->
            if (file.path !in referenced && file.lastModified() < cutoff) file.delete()
        }
    }

    /**
     * Guard for recursive deletes: never wipe a volume root, a standard public folder, the download root
     * or one of its category folders, whatever a task's name says.
     */
    @Suppress("DEPRECATION")
    fun isSafeToDeleteTree(dir: File, settings: ShuntSettings): Boolean {
        val path = dir.canonicalFile.path.trimEnd('/')
        val external = Environment.getExternalStorageDirectory().path.trimEnd('/')
        val protected = buildSet {
            add("/"); add(external)
            STANDARD_DIRS.forEach { add("$external/$it") }
            for (root in listOf(publicRoot, privateRoot, root(settings))) {
                val r = root.path.trimEnd('/')
                add(r)
                CATEGORIES.forEach { add("$r/$it") }
            }
            app.getExternalFilesDir(null)?.path?.let(::add)
        }
        if (path in protected) return false
        return path.count { it == '/' } >= MIN_TREE_DEPTH
    }

    companion object {
        const val PUBLIC_FOLDER = "Shunt"
        private const val TORRENT_MIME = "application/x-bittorrent"
        private const val MAX_TORRENT_BYTES = 64L * 1024 * 1024
        private const val IMPORT_TTL_MS = 24L * 60 * 60 * 1000
        private const val MIN_TREE_DEPTH = 4
        private val CATEGORIES = listOf("Video", "Audio", "Archives", "Apps", "Docs", "Images", "Torrents", "Other")
        @Suppress("DEPRECATION")
        private val STANDARD_DIRS = listOf(
            Environment.DIRECTORY_DOWNLOADS, Environment.DIRECTORY_MOVIES, Environment.DIRECTORY_MUSIC,
            Environment.DIRECTORY_PICTURES, Environment.DIRECTORY_DCIM, Environment.DIRECTORY_DOCUMENTS,
            Environment.DIRECTORY_PODCASTS, Environment.DIRECTORY_RINGTONES, Environment.DIRECTORY_ALARMS,
            Environment.DIRECTORY_NOTIFICATIONS, "Android",
        )
    }
}
