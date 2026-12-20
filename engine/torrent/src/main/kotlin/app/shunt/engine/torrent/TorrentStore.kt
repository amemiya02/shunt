package app.shunt.engine.torrent

import java.io.File
import java.io.FileOutputStream
import java.io.IOException

internal object AtomicFiles {
    /** Writes through a sibling temp file, fsyncs it and renames it over [target]. */
    fun write(target: File, bytes: ByteArray) {
        val dir = target.absoluteFile.parentFile ?: throw IOException("No parent directory for $target")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create $dir")
        // A unique temp name keeps concurrent writers of one target from truncating each other's data.
        val tmp = File.createTempFile(".${target.name}.", ".tmp", dir)
        try {
            FileOutputStream(tmp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            // rename(2) replaces the target atomically; the old content survives any failure before it.
            if (!tmp.renameTo(target)) throw IOException("Cannot replace $target")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }
}

/** Files the engine keeps in the app cache: fetched metadata keyed by info-hash, DHT state, probe scratch dirs. */
internal class TorrentCache(val root: File) {
    private val metaDir = File(root, "meta")
    val sessionState = File(root, "session.state")

    fun metadataFile(hashHex: String): File = File(metaDir, "$hashHex.torrent")

    fun findMetadata(keys: Collection<String>): File? =
        keys.asSequence().map(::metadataFile).firstOrNull { it.isFile && it.length() > 0 }

    /** Stores [bytes] under every key (v1 and v2 hashes name the same torrent) and returns one of the files. */
    fun storeMetadata(keys: Collection<String>, bytes: ByteArray): File {
        require(keys.isNotEmpty())
        var first: File? = null
        for (key in keys) {
            val file = metadataFile(key)
            AtomicFiles.write(file, bytes)
            if (first == null) first = file
        }
        return first!!
    }

    fun probeDir(hashHex: String): File = File(root, "probe/$hashHex")

    fun downloadTemp(): File {
        metaDir.mkdirs()
        return File.createTempFile("fetch", ".torrent", metaDir)
    }
}

internal object TaskState {
    const val RESUME_FILE = "torrent.fastresume"

    fun resumeFile(stateDir: String): File = File(stateDir, RESUME_FILE)
}

internal object PayloadFiles {
    /**
     * Deletes the payload of a torrent below [saveDir] and the directories it leaves empty.
     * Never deletes [saveDir] itself (it is a shared download folder) nor anything outside it.
     */
    fun delete(saveDir: File, meta: TorrentMeta, partFileKeys: Collection<String>) {
        val root = saveDir.canonicalFile
        val parents = LinkedHashSet<File>()
        for (file in meta.files) {
            if (file.pad) continue
            val target = File(root, file.path).canonicalFile
            if (!target.path.startsWith(root.path + File.separator)) continue
            target.delete()
            var parent = target.parentFile
            while (parent != null && parent != root && parent.path.startsWith(root.path + File.separator)) {
                parents += parent
                parent = parent.parentFile
            }
        }
        parents.sortedByDescending { it.path.length }.forEach { dir ->
            if (dir.list()?.isEmpty() == true) dir.delete()
        }
        partFileKeys.forEach { File(root, ".$it.parts").delete() }
    }
}
