package app.shunt.engine.torrent

import app.shunt.model.ErrorCode
import app.shunt.model.ShuntException
import org.libtorrent4j.TorrentFlags
import org.libtorrent4j.Vectors
import org.libtorrent4j.swig.add_torrent_params
import org.libtorrent4j.swig.bitfield_vector
import org.libtorrent4j.swig.byte_vector
import org.libtorrent4j.swig.error_code
import org.libtorrent4j.swig.info_hash_t
import org.libtorrent4j.swig.libtorrent
import org.libtorrent4j.swig.libtorrent_errors
import org.libtorrent4j.swig.protocol_version
import org.libtorrent4j.swig.sha256_hash_vector_vector
import org.libtorrent4j.swig.torrent_flags_t
import org.libtorrent4j.swig.torrent_info
import java.io.File

/** Thin, exception-normalising helpers over the libtorrent4j SWIG surface. */
internal object Native {

    @Volatile private var loaded = false

    /** Loads the JNI library, turning a missing ABI into a [ShuntException] instead of a LinkageError. */
    fun ensureLoaded() {
        if (loaded) return
        try {
            libtorrent.version()
            loaded = true
        } catch (e: LinkageError) {
            throw ShuntException(ErrorCode.UNSUPPORTED, "BitTorrent support is unavailable on this device", e)
        }
    }

    /** Hex of the v1 info-hash and of the truncated v2 one: hybrid torrents are known by both. */
    fun hashKeys(ih: info_hash_t): Set<String> = buildSet {
        if (ih.has_v1()) add(ih.getV1().to_hex())
        if (ih.has_v2()) add(ih.get(protocol_version.V2).to_hex())
    }

    fun readMeta(ti: torrent_info): TorrentMeta {
        val fs = ti.layout()
        val files = (0 until fs.num_files()).map { i ->
            MetaFile(
                index = i,
                path = fs.file_path(i),
                size = fs.file_size(i),
                offset = fs.file_offset(i),
                pad = fs.pad_file_at(i),
                firstPiece = fs.piece_index_at_file(i),
                lastPiece = fs.last_piece_index_at_file(i),
            )
        }
        return TorrentMeta(name = ti.name(), pieceLength = ti.piece_length(), numPieces = ti.num_pieces(), files = files)
    }

    fun metaOf(params: add_torrent_params): TorrentMeta? =
        params.ti_ptr()?.takeIf { it.is_valid() }?.let(::readMeta)

    fun parseMagnet(uri: String): add_torrent_params {
        val ec = error_code()
        val params = libtorrent.parse_magnet_uri(uri.trim(), ec)
        if (ec.failed()) throw ShuntException(ErrorCode.UNSUPPORTED, "Invalid magnet link: ${ec.message()}")
        if (params.getInfo_hashes().get_best().is_all_zeros()) {
            throw ShuntException(ErrorCode.UNSUPPORTED, "Magnet link has no info-hash")
        }
        return params
    }

    fun loadTorrentFile(file: File): add_torrent_params {
        if (!file.isFile) throw ShuntException(ErrorCode.IO, "Torrent file not found: ${file.path}")
        if (file.length() > MAX_TORRENT_BYTES) throw ShuntException(ErrorCode.UNSUPPORTED, "Torrent file is too large")
        val ec = error_code()
        val params = add_torrent_params.load_torrent_file(file.absolutePath, ec)
        if (ec.failed() || params.ti_ptr()?.is_valid() != true) {
            throw ShuntException(ErrorCode.UNSUPPORTED, "Not a valid torrent file: ${ec.message()}")
        }
        return params
    }

    /** Parses fast-resume data; null when it is unreadable (libtorrent then rechecks from scratch). */
    fun readResume(bytes: ByteArray): add_torrent_params? {
        val buffer = byte_vector(bytes)
        try {
            val ec = error_code()
            val params = libtorrent.read_resume_data_ex(buffer, ec)
            return if (ec.failed()) null else params
        } finally {
            buffer.delete()
        }
    }

    fun resumeBytes(params: add_torrent_params): ByteArray = drain(libtorrent.write_resume_data_buf_ex(params))

    /**
     * A `.torrent` built from resume parameters. Mutates [params]: the partial v2 merkle trees a magnet download
     * holds would otherwise make libtorrent reject the piece layers, and peers re-send them on demand anyway.
     */
    fun torrentBytes(params: add_torrent_params): ByteArray {
        params.set_merkle_trees(sha256_hash_vector_vector())
        params.set_merkle_tree_mask(bitfield_vector())
        params.set_verified_leaf_hashes(bitfield_vector())
        val entry = libtorrent.write_torrent_file(params, libtorrent.getAllow_missing_piece_layer())
        try {
            return drain(entry.bencode())
        } finally {
            entry.delete()
        }
    }

    fun byteVector(values: ByteArray): byte_vector = byte_vector(values)

    fun isDuplicate(ec: error_code): Boolean = ec.value() == libtorrent_errors.duplicate_torrent.swigValue()

    fun clear(flags: torrent_flags_t, vararg remove: torrent_flags_t): torrent_flags_t =
        remove.fold(flags) { acc, f -> acc.and_(f.inv()) }

    fun has(flags: torrent_flags_t, flag: torrent_flags_t): Boolean = flags.and_(flag).non_zero()

    val AUTO_MANAGED: torrent_flags_t get() = TorrentFlags.AUTO_MANAGED
    val PAUSED: torrent_flags_t get() = TorrentFlags.PAUSED
    val UPLOAD_MODE: torrent_flags_t get() = TorrentFlags.UPLOAD_MODE
    val SEED_MODE: torrent_flags_t get() = TorrentFlags.SEED_MODE
    val STOP_WHEN_READY: torrent_flags_t get() = TorrentFlags.STOP_WHEN_READY
    val SEQUENTIAL: torrent_flags_t get() = TorrentFlags.SEQUENTIAL_DOWNLOAD
    val UPDATE_SUBSCRIBE: torrent_flags_t get() = TorrentFlags.UPDATE_SUBSCRIBE
    val NEED_SAVE_RESUME: torrent_flags_t get() = TorrentFlags.NEED_SAVE_RESUME
    val DEFAULT_DONT_DOWNLOAD: torrent_flags_t get() = TorrentFlags.DEFAULT_DONT_DOWNLOAD
    val DUPLICATE_IS_ERROR: torrent_flags_t get() = TorrentFlags.DUPLICATE_IS_ERROR

    const val MAX_TORRENT_BYTES = 10L * 1024 * 1024

    private fun drain(vector: byte_vector): ByteArray = try {
        Vectors.byte_vector2bytes(vector)
    } finally {
        vector.delete()
    }
}

/** Runs a best-effort call whose failure (typically a handle invalidated meanwhile, or a close) needs no handling. */
internal inline fun bestEffort(block: () -> Unit) {
    try {
        block()
    } catch (_: Exception) {
    }
}
