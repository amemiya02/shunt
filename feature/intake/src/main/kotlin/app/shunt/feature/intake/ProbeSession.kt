package app.shunt.feature.intake

import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.retain.RetainObserver
import androidx.compose.runtime.setValue
import app.shunt.feature.intake.sniffer.SnifferClassifier
import app.shunt.model.ErrorCode
import app.shunt.model.IntakeRequest
import app.shunt.model.Links
import app.shunt.model.NewTaskSpec
import app.shunt.model.ProbeResult
import app.shunt.model.ShuntController
import app.shunt.model.ShuntException
import app.shunt.model.ShuntSettings
import app.shunt.model.TaskKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal const val MIN_CONNECTIONS = 1
internal const val MAX_CONNECTIONS = 32

/** Magnet metadata can take this long to arrive from the swarm; the UI shows progress against it. */
internal const val MAGNET_METADATA_WAIT_SECONDS = 90

internal sealed interface ProbePhase {
    data class Probing(val startedAtMillis: Long) : ProbePhase
    data class Ready(val result: ProbeResult) : ProbePhase
    data class Failed(val code: ErrorCode?, val message: String?) : ProbePhase
}

internal enum class ItemProblem { NAME_BLANK, CHECKSUM_INVALID, NOTHING_SELECTED }

/** One link in the Smart Probe sheet: its probe state plus everything the user can adjust before submitting. */
@Stable
internal class ProbeItem(val key: Long, intake: IntakeRequest, defaults: ShuntSettings, startedAtMillis: Long = 0) {
    var intake by mutableStateOf(intake)
        internal set
    var phase by mutableStateOf<ProbePhase>(ProbePhase.Probing(startedAtMillis))
        internal set

    var fileName by mutableStateOf(initialName(intake))
        private set
    private var fileNameEdited = false
    var directoryOverride by mutableStateOf<String?>(null)
    var connections by mutableIntStateOf(defaults.defaultConnections.coerceIn(MIN_CONNECTIONS, MAX_CONNECTIONS))
    var wifiOnly by mutableStateOf(defaults.wifiOnlyByDefault)
    var checksumText by mutableStateOf("")
    var variantId by mutableStateOf<String?>(null)
    var selectedFiles by mutableStateOf<Set<Int>>(emptySet())
    var expandedFolders by mutableStateOf<Set<String>>(emptySet())
    var sequential by mutableStateOf(false)
    var tree by mutableStateOf<TorrentNode.Folder?>(null)
        private set

    val result: ProbeResult? get() = (phase as? ProbePhase.Ready)?.result
    val isMagnet: Boolean get() = Links.isMagnet(intake.request.url)
    val checksum: ChecksumInput by derivedStateOf { ChecksumInput.parse(checksumText) }

    /** Name used for the category folder and the task; torrents keep the name from their metadata. */
    val effectiveFileName: String
        get() = result?.takeIf { it.kind == TaskKind.TORRENT }?.fileName ?: Links.sanitizeFileName(fileName)

    val problem: ItemProblem? by derivedStateOf {
        val result = result
        when {
            result == null -> null
            result.kind != TaskKind.TORRENT && fileName.isBlank() -> ItemProblem.NAME_BLANK
            result.kind == TaskKind.HTTP && checksum is ChecksumInput.Invalid -> ItemProblem.CHECKSUM_INVALID
            result.kind == TaskKind.TORRENT && result.torrentFiles.isNotEmpty() && selectedFiles.isEmpty() ->
                ItemProblem.NOTHING_SELECTED
            else -> null
        }
    }

    fun editFileName(value: String) {
        fileName = value
        fileNameEdited = true
    }

    private companion object {
        fun initialName(intake: IntakeRequest): String =
            intake.suggestedFileName?.takeIf { it.isNotBlank() }
                ?: magnetDisplayName(intake.request.url)
                ?: SnifferClassifier.fileNameFromUrl(intake.request.url)
    }

    fun applyResult(result: ProbeResult) {
        phase = ProbePhase.Ready(result)
        if (!fileNameEdited) fileName = result.fileName
        if (variantId == null || result.variants.none { it.id == variantId }) variantId = result.variants.firstOrNull()?.id
        if (result.kind == TaskKind.TORRENT && result.torrentFiles.isNotEmpty()) {
            val built = TorrentTree.build(result.torrentFiles)
            tree = built
            selectedFiles = result.torrentFiles.mapTo(HashSet()) { it.index }
            expandedFolders = TorrentTree.defaultExpanded(built)
        }
    }

    fun toSpec(directory: String, startNow: Boolean): NewTaskSpec {
        val result = checkNotNull(result) { "probe not finished" }
        val torrent = result.kind == TaskKind.TORRENT
        val streamed = result.kind == TaskKind.HLS || result.kind == TaskKind.DASH
        return NewTaskSpec(
            probe = result,
            pageUrl = intake.pageUrl,
            fileName = effectiveFileName,
            directory = directory,
            connections = if (result.resumable || streamed) connections else 1,
            wifiOnly = wifiOnly,
            startNow = startNow,
            variantId = if (streamed) variantId else null,
            selectedFiles = if (torrent && result.torrentFiles.isNotEmpty()) TorrentTree.toSpecSelection(result.torrentFiles, selectedFiles) else null,
            sequential = torrent && sequential,
            expectedChecksum = (checksum as? ChecksumInput.Valid)?.takeIf { result.kind == TaskKind.HTTP }?.normalized,
        )
    }
}

/**
 * State holder behind [SmartProbeSheet]. Retained across configuration changes so a 90-second magnet probe
 * survives rotation; its coroutines end when the sheet leaves for good.
 */
@Stable
internal class ProbeSession(
    private val controller: ShuntController?,
    private val defaults: ShuntSettings,
    private val directoryResolver: (String) -> String,
    private val prepare: suspend (IntakeRequest) -> IntakeRequest = { it },
    private val clock: () -> Long = { android.os.SystemClock.elapsedRealtime() },
) : RetainObserver {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val jobs = HashMap<Long, Job>()
    private var nextKey = 1L
    private var started = false

    val items = mutableStateListOf<ProbeItem>()

    /** Batch: the item opened for detailed editing, if any. */
    var focusedKey by mutableStateOf<Long?>(null)
    var submitting by mutableStateOf(false)
        private set
    var submitError by mutableStateOf<String?>(null)
        private set

    /** Set once everything was handed to the controller; the sheet closes in response. */
    var submittedCount by mutableStateOf<Int?>(null)
        private set

    /** True when the sheet opened without links and the user typed them in. */
    var startedEmpty by mutableStateOf(false)
        private set

    val focused: ProbeItem? get() = focusedKey?.let { key -> items.firstOrNull { it.key == key } }

    fun startOnce(requests: List<IntakeRequest>) {
        if (started) return
        started = true
        startedEmpty = requests.isEmpty()
        add(requests)
    }

    fun add(requests: List<IntakeRequest>) {
        for (request in requests) {
            if (items.any { it.intake.request.url == request.request.url }) continue
            val item = ProbeItem(nextKey++, request, defaults, clock())
            items += item
            probe(item)
        }
    }

    /** Builds a ready item without a controller; used by previews. */
    internal fun addForPreview(item: ProbeItem) {
        started = true
        items += item
    }

    fun retry(item: ProbeItem) = probe(item)

    fun remove(item: ProbeItem) {
        jobs.remove(item.key)?.cancel()
        items.remove(item)
        if (focusedKey == item.key) focusedKey = null
    }

    fun directoryOf(item: ProbeItem): String = item.directoryOverride ?: directoryResolver(item.effectiveFileName)

    fun setWifiOnlyForAll(value: Boolean) = items.forEach { it.wifiOnly = value }

    fun clearSubmitError() {
        submitError = null
    }

    fun submit(targets: List<ProbeItem>, startNow: Boolean) {
        val controller = controller ?: return
        if (submitting || targets.isEmpty()) return
        val specs = targets.map { it to it.toSpec(directoryOf(it), startNow) }
        submitting = true
        submitError = null
        scope.launch {
            var added = 0
            try {
                for ((item, spec) in specs) {
                    controller.enqueue(spec)
                    added++
                    // Already queued: drop it so a retry after a later failure cannot add it twice.
                    remove(item)
                }
                submittedCount = added
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                submitError = e.message ?: e.javaClass.simpleName
            } finally {
                submitting = false
            }
        }
    }

    private fun probe(item: ProbeItem) {
        val controller = controller ?: return
        jobs.remove(item.key)?.cancel()
        item.phase = ProbePhase.Probing(clock())
        jobs[item.key] = scope.launch {
            try {
                val prepared = prepare(item.intake)
                if (prepared != item.intake) item.intake = prepared
                item.applyResult(controller.probe(prepared))
            } catch (e: CancellationException) {
                throw e
            } catch (e: ShuntException) {
                item.phase = ProbePhase.Failed(e.code, e.message)
            } catch (e: Exception) {
                item.phase = ProbePhase.Failed(null, e.message ?: e.javaClass.simpleName)
            }
        }
    }

    override fun onRetained() = Unit
    override fun onEnteredComposition() = Unit
    override fun onExitedComposition() = Unit
    override fun onRetired() = scope.cancel()
    override fun onUnused() = scope.cancel()
}
