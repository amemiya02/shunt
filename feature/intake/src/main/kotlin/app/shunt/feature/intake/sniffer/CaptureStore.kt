package app.shunt.feature.intake.sniffer

import app.shunt.model.RequestContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

internal data class SniffedResource(
    val id: Long,
    val request: RequestContext,
    val pageUrl: String?,
    val kind: ResourceKind,
    val fileName: String,
    val host: String,
    val mimeType: String? = null,
    /** -1 when unknown. */
    val contentLength: Long = -1,
    /** Came from the WebView's DownloadListener, i.e. the page actually started a download. */
    val fromDownload: Boolean = false,
    val capturedAt: Long = 0,
)

/**
 * Thread-safe, bounded, de-duplicated list of captures. Written from WebView background threads,
 * read by Compose through [items] (newest first).
 */
internal class CaptureStore(private val capacity: Int = DEFAULT_CAPACITY, private val clock: () -> Long = System::currentTimeMillis) {
    private val lock = Any()
    private val byKey = LinkedHashMap<String, SniffedResource>()
    private var nextId = 1L
    private val state = MutableStateFlow<List<SniffedResource>>(emptyList())

    val items: StateFlow<List<SniffedResource>> = state.asStateFlow()

    /**
     * Records a capture. Returns the stored entry when it is new or was upgraded by a DownloadListener hit,
     * null when an identical resource is already known.
     */
    fun add(resource: SniffedResource): SniffedResource? = synchronized(lock) {
        val key = keyOf(resource.request.url)
        val existing = byKey[key]
        val stored = when {
            existing == null -> resource.copy(id = nextId++, capturedAt = clock())
            resource.fromDownload && !existing.fromDownload -> resource.copy(id = existing.id, capturedAt = clock())
            else -> return@synchronized null
        }
        byKey.remove(key)
        byKey[key] = stored
        while (byKey.size > capacity) byKey.remove(byKey.keys.first())
        state.value = byKey.values.reversed()
        stored
    }

    fun clear() = synchronized(lock) {
        byKey.clear()
        state.value = emptyList()
    }

    companion object {
        const val DEFAULT_CAPACITY = 200

        /** The fragment never reaches the server, so two URLs differing only there are the same resource. */
        fun keyOf(url: String): String = url.substringBefore('#')
    }
}
