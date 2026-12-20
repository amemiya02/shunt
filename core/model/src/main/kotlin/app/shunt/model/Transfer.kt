package app.shunt.model

/** One dynamic HTTP segment. [end] is inclusive. [active] = a connection is currently pulling it. */
data class SegmentState(val start: Long, val end: Long, val downloaded: Long, val active: Boolean)

/** Piece/segment availability for torrents and HLS/DASH: one flag per piece. */
class PieceMap(val have: BooleanArray) {
    val total: Int get() = have.size
    val done: Int get() = have.count { it }
}

/**
 * Immutable live telemetry for one task, produced by engines at most every ~300 ms.
 * Engines only report tasks that are currently loaded.
 */
data class TransferSnapshot(
    val taskId: String,
    val downloadedBytes: Long,
    /** -1 while unknown. */
    val totalBytes: Long,
    val speedBps: Long,
    val uploadBps: Long = 0,
    /** -1 when unknown. */
    val etaSeconds: Long = -1,
    val connections: Int = 0,
    val segments: List<SegmentState> = emptyList(),
    val pieces: PieceMap? = null,
    val peers: Int = 0,
    val seeds: Int = 0,
    val uploadedBytes: Long = 0,
)

data class PeerInfo(val address: String, val client: String, val downBps: Long, val upBps: Long, val progress: Float)

data class StreamVariant(
    val id: String,
    /** Human label such as "1080p · 5.2 Mbps". */
    val label: String,
    val bandwidth: Long = 0,
    val width: Int = 0,
    val height: Int = 0,
)

data class TorrentFileEntry(val index: Int, val path: String, val size: Long)

data class ProbeResult(
    val kind: TaskKind,
    /**
     * Request to use from now on: the ORIGINAL URL and headers, not a redirect target. Engines re-follow redirects
     * on every connection, so credentials are never replayed to the hosts a redirect points at.
     */
    val request: RequestContext,
    val fileName: String,
    /** -1 when the server does not tell. */
    val totalBytes: Long,
    /** HTTP: server honours Range requests. */
    val resumable: Boolean,
    val mimeType: String? = null,
    val etag: String? = null,
    val lastModified: String? = null,
    /** HLS/DASH renditions, best first. Empty for plain files. */
    val variants: List<StreamVariant> = emptyList(),
    /** Torrent file tree, once metadata is known. */
    val torrentFiles: List<TorrentFileEntry> = emptyList(),
)

enum class IntakeSource { MANUAL, SHARE, VIEW_INTENT, CLIPBOARD, BRIDGE, SNIFFER }

/** A link handed to Shunt from outside, before it has been probed. */
data class IntakeRequest(
    val request: RequestContext,
    val pageUrl: String? = null,
    val suggestedFileName: String? = null,
    val source: IntakeSource = IntakeSource.MANUAL,
)

/** What the Smart Probe sheet submits. */
data class NewTaskSpec(
    val probe: ProbeResult,
    val pageUrl: String? = null,
    val fileName: String,
    val directory: String,
    val connections: Int,
    val wifiOnly: Boolean = false,
    /** false = add paused. */
    val startNow: Boolean = true,
    val variantId: String? = null,
    val selectedFiles: List<Int>? = null,
    val sequential: Boolean = false,
    val expectedChecksum: String? = null,
)

sealed interface RefreshOutcome {
    data object Accepted : RefreshOutcome
    /** The new link points at a different resource (size / ETag / sampled bytes differ). */
    data class Mismatch(val reason: String) : RefreshOutcome
}
