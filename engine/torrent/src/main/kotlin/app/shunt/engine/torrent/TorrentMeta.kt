package app.shunt.engine.torrent

import app.shunt.model.TorrentFileEntry
import java.io.File

/** One entry of a torrent's file list, in libtorrent's index order (pad files included). */
internal class MetaFile(
    val index: Int,
    /** Relative path, including the torrent's root folder for multi-file torrents. */
    val path: String,
    val size: Long,
    /** Offset in torrent byte space. */
    val offset: Long,
    val pad: Boolean,
    val firstPiece: Int,
    val lastPiece: Int,
)

/** Plain-Kotlin copy of the metadata of a torrent, so no native object has to outlive its handle. */
internal class TorrentMeta(
    val name: String,
    val pieceLength: Int,
    val numPieces: Int,
    val files: List<MetaFile>,
) {
    val payloadSize: Long = files.sumOf { if (it.pad) 0L else it.size }

    /**
     * The entry libtorrent creates in the save directory: the first component of the file paths (the root folder
     * of a multi-file torrent, the file itself otherwise). This, not [name], is what the task is named after:
     * libtorrent derives both from the info dictionary but only the paths are what lands on disk.
     */
    val rootName: String =
        files.firstOrNull { !it.pad }?.path?.split('/', File.separatorChar)?.firstOrNull { it.isNotEmpty() } ?: name

    fun entries(): List<TorrentFileEntry> =
        files.filter { !it.pad }.map { TorrentFileEntry(it.index, it.path, it.size) }

    fun isSelected(index: Int, selection: List<Int>?): Boolean {
        val file = files.getOrNull(index) ?: return false
        return !file.pad && (selection == null || index in selection)
    }

    fun selectedBytes(selection: List<Int>?): Long =
        files.sumOf { if (isSelected(it.index, selection)) it.size else 0L }

    /** libtorrent file priorities: default (4) for wanted files, 0 for the rest. */
    fun priorities(selection: List<Int>?): ByteArray =
        ByteArray(files.size) { if (isSelected(it, selection)) PRIORITY_DEFAULT else PRIORITY_SKIP }

    /** First and last piece of every wanted non-empty file: what a player reads before it can start. */
    fun edgePieces(selection: List<Int>?): Set<Int> = buildSet {
        for (file in files) {
            if (file.size > 0 && isSelected(file.index, selection)) {
                add(file.firstPiece)
                add(file.lastPiece)
            }
        }
    }

    companion object {
        const val PRIORITY_SKIP: Byte = 0
        const val PRIORITY_DEFAULT: Byte = 4
        const val PRIORITY_TOP: Byte = 7
    }
}
