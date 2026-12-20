package app.shunt.engine.torrent

import app.shunt.model.ErrorCode

internal object TorrentErrors {
    private const val EPERM = 1
    private const val EACCES = 13
    private const val ENOSPC = 28
    private const val EROFS = 30
    private const val EDQUOT = 122

    /**
     * Maps a libtorrent error to an [ErrorCode]. errno values are only trusted for file errors, whose error
     * category is the system one; torrent-level errors may carry libtorrent's own numbering.
     */
    fun classify(value: Int, message: String, fileError: Boolean): ErrorCode = when {
        (fileError && (value == ENOSPC || value == EDQUOT)) ||
            message.contains("No space left", ignoreCase = true) ||
            message.contains("quota exceeded", ignoreCase = true) -> ErrorCode.DISK_FULL
        (fileError && (value == EACCES || value == EPERM || value == EROFS)) ||
            message.contains("Permission denied", ignoreCase = true) ||
            message.contains("Read-only file system", ignoreCase = true) -> ErrorCode.PERMISSION
        fileError -> ErrorCode.IO
        else -> ErrorCode.UNKNOWN
    }
}
