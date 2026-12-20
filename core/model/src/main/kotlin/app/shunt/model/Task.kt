package app.shunt.model

enum class TaskKind { HTTP, HLS, DASH, TORRENT }

enum class TaskStatus {
    /** Waiting for a free slot in the queue. */
    QUEUED,
    RUNNING,
    PAUSED,
    /** Held because the network policy (Wi-Fi only / no connectivity) is not satisfied. */
    WAITING_NETWORK,
    /** The server answered 401/403/410: the link expired and needs a fresh URL/cookie. */
    NEEDS_REFRESH,
    /** Remuxing stream segments into the final container. */
    POSTPROCESSING,
    SEEDING,
    COMPLETED,
    FAILED;

    val isTransferring: Boolean get() = this == RUNNING || this == POSTPROCESSING || this == SEEDING
    val isFinished: Boolean get() = this == COMPLETED || this == SEEDING
    val canResume: Boolean get() = this == PAUSED || this == FAILED || this == NEEDS_REFRESH
    val canPause: Boolean get() = this == QUEUED || this == RUNNING || this == WAITING_NETWORK || this == SEEDING
}

/**
 * Everything needed to issue the HTTP request. Cookie, Referer, User-Agent and Authorization
 * travel as ordinary entries of [headers] (case-insensitive names, canonical capitalisation preferred).
 * For torrents [url] is a `magnet:` URI or an absolute path to a `.torrent` file.
 */
data class RequestContext(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    fun withHeader(name: String, value: String?): RequestContext {
        val cleaned = headers.filterKeys { !it.equals(name, ignoreCase = true) }
        return copy(headers = if (value.isNullOrBlank()) cleaned else cleaned + (name to value))
    }
}

data class DownloadTask(
    val id: String,
    val kind: TaskKind,
    val request: RequestContext,
    /** Web page the link came from; reopened by the sniffer when the link has to be refreshed. */
    val pageUrl: String? = null,
    val fileName: String,
    /** Absolute directory of the final file (for multi-file torrents: the parent of the torrent's root folder). */
    val directory: String,
    /** -1 while unknown. */
    val totalBytes: Long = -1,
    val downloadedBytes: Long = 0,
    val status: TaskStatus = TaskStatus.QUEUED,
    val errorCode: ErrorCode? = null,
    val errorMessage: String? = null,
    val resumable: Boolean = true,
    val connections: Int = 8,
    val wifiOnly: Boolean = false,
    val mimeType: String? = null,
    val etag: String? = null,
    val lastModified: String? = null,
    /** `sha256:<hex>` or `md5:<hex>` supplied by the user; verified on completion. */
    val expectedChecksum: String? = null,
    /** `sha256:<hex>` computed by the engine once the file is complete. */
    val actualChecksum: String? = null,
    /** HLS/DASH: id of the chosen [StreamVariant]. */
    val variantId: String? = null,
    /** Torrent: indices of the files to download; null = all. */
    val selectedFiles: List<Int>? = null,
    /** Torrent: sequential download with first/last piece priority, for play-while-downloading. */
    val sequential: Boolean = false,
    val createdAt: Long = 0,
    val completedAt: Long? = null,
    /** Lower runs first. */
    val queueOrder: Long = 0,
) {
    val finalPath: String get() = "$directory/$fileName"
    val progress: Float get() = if (totalBytes > 0) (downloadedBytes.toDouble() / totalBytes).toFloat().coerceIn(0f, 1f) else 0f
}

enum class ErrorCode {
    NETWORK, HTTP_STATUS, LINK_EXPIRED, DISK_FULL, IO, FILE_CHANGED, UNSUPPORTED, CANCELLED, CHECKSUM_MISMATCH, PERMISSION, UNKNOWN
}

class ShuntException(val code: ErrorCode, message: String, cause: Throwable? = null) : Exception(message, cause)
