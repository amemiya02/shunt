package app.shunt.system

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import app.shunt.model.DownloadTask
import app.shunt.model.Format
import app.shunt.model.Links
import app.shunt.model.ShuntSettings
import app.shunt.model.TaskKind
import app.shunt.system.core.ControllerMessages
import app.shunt.system.core.ControllerPlatform
import app.shunt.system.core.FileNames
import app.shunt.system.core.FinalLocation
import app.shunt.system.core.PayloadNames
import app.shunt.system.core.RemuxOutcome
import app.shunt.system.media.ContainerSniffer
import app.shunt.system.media.StreamRemuxer
import app.shunt.system.notify.TransferNotifications
import app.shunt.system.storage.MediaStorePublisher
import app.shunt.system.storage.StoragePolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

internal class AndroidControllerPlatform(
    context: Context,
    private val storage: StoragePolicy,
    private val notifications: TransferNotifications,
    private val settings: StateFlow<ShuntSettings>,
) : ControllerPlatform {
    private val app = context.applicationContext
    private val remuxer = StreamRemuxer()
    private val publisher = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) MediaStorePublisher(app) else null

    override val messages: ControllerMessages = object : ControllerMessages {
        override fun linkExpired(httpStatus: Int) = app.getString(R.string.system_msg_link_expired, httpStatus)
        override fun diskFull(neededBytes: Long, availableBytes: Long) =
            app.getString(R.string.system_msg_disk_full, Format.bytes(neededBytes), Format.bytes(availableBytes))
        override fun checksumMismatch(expected: String, actual: String) = app.getString(R.string.system_msg_checksum_mismatch, expected, actual)
        override fun invalidChecksum(value: String) = app.getString(R.string.system_msg_invalid_checksum, value)
        override fun unsupportedLink(url: String) = app.getString(R.string.system_msg_unsupported_link, url)
        override fun noEngine(kind: TaskKind) = app.getString(R.string.system_msg_no_engine, kind.name)
        override fun taskNotFound() = app.getString(R.string.system_msg_task_not_found)
    }

    override fun downloadRoot(settings: ShuntSettings): String = storage.root(settings).absolutePath

    override fun stateDir(taskId: String): String = storage.stateDir(taskId).absolutePath

    override fun exists(path: String): Boolean = File(path).exists()

    override fun isFile(path: String): Boolean = File(path).isFile

    override fun isWritableDirectory(path: String): Boolean {
        val dir = File(path)
        if (!dir.isDirectory && !dir.mkdirs()) return false
        return dir.canWrite()
    }

    override fun freeBytes(directory: String): Long = storage.freeBytes(File(directory))

    override fun canSeedInPlace(task: DownloadTask): Boolean = !storage.isPrivate(task.directory)

    override suspend fun importContent(uri: String): String = withContext(Dispatchers.IO) { storage.importTorrent(uri) }

    override suspend fun remux(
        task: DownloadTask,
        artifacts: List<String>,
        container: String,
        names: PayloadNames,
        onProgress: (done: Long, total: Long) -> Unit,
    ): RemuxOutcome = withContext(Dispatchers.IO) {
        val inputs = artifacts.map(::File).filter { it.isFile }
        if (inputs.isEmpty() && File(task.finalPath).isFile) return@withContext RemuxOutcome(task.finalPath)
        if (inputs.isEmpty()) throw IOException("Stream artifacts are missing: $artifacts")
        val webm = container.equals(CONTAINER_WEBM, ignoreCase = true)
        val own = inputs.mapTo(HashSet()) { it.path }
        // The name was chosen as .mp4 at enqueue; a WebM result is renamed under the same de-duplication rules.
        val outputName = if (webm) names.claim(FileNames.withExtension(task.fileName, "webm"), own) else task.fileName
        val output = File(task.directory, outputName)
        output.parentFile?.mkdirs()
        val format = if (webm) StreamRemuxer.Format.WEBM else StreamRemuxer.Format.MP4
        when (val result = remuxer.remux(inputs, output, format, onProgress)) {
            StreamRemuxer.Result.Done -> {
                inputs.filter { it.path != output.path }.forEach { it.delete() }
                RemuxOutcome(output.path)
            }
            is StreamRemuxer.Result.Unsupported -> keepPlayable(task.directory, outputName, inputs, container, names, result.reason)
        }
    }

    /** Remuxing is impossible: keep the artifacts under the task's name with extensions that match their bytes. */
    private suspend fun keepPlayable(
        directory: String,
        fileName: String,
        inputs: List<File>,
        container: String,
        names: PayloadNames,
        reason: String,
    ): RemuxOutcome {
        val dir = File(directory)
        val own = inputs.mapTo(HashSet()) { it.path }
        val main = inputs.first()
        val mainExt = ContainerSniffer.extensionFor(ContainerSniffer.sniff(main), container, audio = false)
        val mainName = names.claim(FileNames.withExtension(fileName, mainExt), own)
        val mainTarget = move(main, File(dir, mainName))
        val extras = ArrayList<String>()
        if (inputs.size > 1) {
            val audio = inputs[1]
            val audioExt = ContainerSniffer.extensionFor(ContainerSniffer.sniff(audio), container, audio = true)
            val (base, _) = FileNames.split(mainName)
            val audioName = names.free("$base.audio.$audioExt", own)
            extras += move(audio, File(dir, audioName)).path
        }
        val note = if (extras.isEmpty()) {
            app.getString(R.string.system_msg_remux_fallback, reason)
        } else {
            app.getString(R.string.system_msg_remux_fallback_audio, reason)
        }
        return RemuxOutcome(mainTarget.path, extras, note)
    }

    private fun move(from: File, to: File): File {
        if (from.path == to.path) return from
        if (from.renameTo(to)) return to
        from.copyTo(to, overwrite = true)
        from.delete()
        return to
    }

    override suspend fun finalizeLocation(
        task: DownloadTask,
        path: String,
        extraFiles: List<String>,
        onProgress: (done: Long, total: Long) -> Unit,
        onMoved: suspend (FinalLocation) -> Unit,
    ): FinalLocation = withContext(Dispatchers.IO) {
        val file = File(path)
        val here = FinalLocation(file.parent ?: task.directory, file.name)
        when {
            !storage.isPrivate(path) -> {
                mediaScan(listOf(file) + extraFiles.map(::File))
                here
            }
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q -> publish(file, here, extraFiles, onProgress, onMoved)
            else -> here.copy(note = app.getString(R.string.system_msg_no_public_folder))
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private suspend fun publish(
        file: File,
        here: FinalLocation,
        extraFiles: List<String>,
        onProgress: (done: Long, total: Long) -> Unit,
        onMoved: suspend (FinalLocation) -> Unit,
    ): FinalLocation {
        val mediaStore = publisher ?: return here.copy(note = app.getString(R.string.system_msg_no_public_folder))
        // MediaStore copies one file at a time; a copy that cannot fit is refused before anything is written.
        val largest = if (file.isDirectory) file.walkTopDown().filter { it.isFile }.maxOfOrNull { it.length() } ?: 0L else file.length()
        val free = storage.freeBytes(storage.publicRoot)
        if (free in 0 until largest) {
            return keptPrivate(here, file, messages.diskFull(largest, free), null)
        }
        val current = settings.value
        val relative = storage.publicRelativeDir(if (current.categorize) Links.categoryOf(file.name) else null)
        var moved: FinalLocation? = null
        try {
            mediaStore.publish(file, relative, onProgress) { published ->
                FinalLocation(published.parent ?: here.directory, published.name).also {
                    moved = it
                    onMoved(it)
                }
            }
        } catch (e: IOException) {
            return keptPrivate(here, file, e.message ?: e.javaClass.simpleName, e)
        } catch (e: SecurityException) {
            return keptPrivate(here, file, e.message ?: e.javaClass.simpleName, e)
        }
        for (extra in extraFiles) {
            val side = File(extra)
            if (!side.exists()) continue
            try {
                mediaStore.publish(side, relative, { _, _ -> }) { }
            } catch (e: IOException) {
                Log.w(TAG, "Publishing ${side.name} failed", e)
            } catch (e: SecurityException) {
                Log.w(TAG, "Publishing ${side.name} failed", e)
            }
        }
        return moved ?: here
    }

    private fun keptPrivate(here: FinalLocation, file: File, reason: String, error: Exception?): FinalLocation {
        Log.w(TAG, "Publishing ${file.name} failed: $reason", error)
        return here.copy(note = app.getString(R.string.system_msg_kept_private, reason))
    }

    private fun mediaScan(files: List<File>) {
        val paths = files.flatMap { f -> if (f.isDirectory) f.walkTopDown().filter { it.isFile }.take(MAX_SCAN).toList() else listOf(f) }
            .filter { it.isFile }
            .map { it.absolutePath }
        if (paths.isEmpty()) return
        MediaScannerConnection.scanFile(app, paths.toTypedArray(), null, null)
    }

    override fun sizeOf(path: String): Long {
        val file = File(path)
        return when {
            file.isDirectory -> file.walkTopDown().filter { it.isFile }.sumOf { it.length() }
            file.isFile -> file.length()
            else -> -1
        }
    }

    override suspend fun deletePayload(task: DownloadTask) = withContext(Dispatchers.IO) {
        val name = task.fileName
        // The payload is one entry inside its directory; a name that is not one entry would address the directory.
        if (name.isBlank() || name == "." || name == ".." || '/' in name) return@withContext
        val candidates = buildList {
            add(File(task.directory, name))
            if (task.kind == TaskKind.HLS || task.kind == TaskKind.DASH) {
                val (base, _) = FileNames.split(name)
                AUDIO_SIDE_EXTENSIONS.forEach { add(File(task.directory, "$base.audio.$it")) }
            }
        }
        for (file in candidates) {
            when {
                file.isDirectory -> if (storage.isSafeToDeleteTree(file, settings.value)) deleteTree(file)
                file.exists() -> deleteFile(file)
            }
        }
    }

    override fun removeIfEmpty(directory: String) {
        val dir = File(directory)
        if (!dir.isDirectory || dir.list()?.isEmpty() != true) return
        if (storage.isSafeToDeleteTree(dir, settings.value)) dir.delete()
    }

    private fun deleteTree(dir: File) {
        dir.walkBottomUp().forEach { if (it.isDirectory) it.delete() else deleteFile(it) }
    }

    private fun deleteFile(file: File) {
        if (file.delete() || !file.exists()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) publisher?.deleteByPath(file)
    }

    override fun cleanupTask(task: DownloadTask) {
        storage.stateDir(task.id).deleteRecursively()
        storage.deleteImport(task.request.url)
    }

    override fun pruneImports(referencedUrls: Set<String>) = storage.pruneImports(referencedUrls)

    override fun onCompleted(task: DownloadTask) = notifications.completed(task)

    override fun reportError(where: String, error: Throwable) {
        Log.w(TAG, where, error)
    }

    private companion object {
        const val TAG = "ShuntController"
        const val MAX_SCAN = 5_000
        const val CONTAINER_WEBM = "webm"
        val AUDIO_SIDE_EXTENSIONS = listOf("m4a", "aac", "ts", "webm")
    }
}
