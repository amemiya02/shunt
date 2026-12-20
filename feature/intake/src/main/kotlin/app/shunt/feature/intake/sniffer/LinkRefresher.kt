package app.shunt.feature.intake.sniffer

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.retain.RetainObserver
import androidx.compose.runtime.setValue
import app.shunt.model.DownloadTask
import app.shunt.model.Links
import app.shunt.model.RefreshOutcome
import app.shunt.model.RequestContext
import app.shunt.model.ShuntController
import app.shunt.model.TaskKind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal sealed interface RefreshResult {
    data object Accepted : RefreshResult
    data class Mismatch(val reason: String) : RefreshResult
    data class Failed(val message: String) : RefreshResult
}

/** Link-refresh mode of the sniffer: offers fresh captures for one task and submits the chosen one. */
@Stable
internal class LinkRefresher(private val controller: ShuntController, val taskId: String) : RetainObserver {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    var busy by mutableStateOf(false)
        private set
    var result by mutableStateOf<RefreshResult?>(null)
        private set

    /** Captures the user waved away or that turned out to be a different file. */
    var rejected by mutableStateOf<Set<Long>>(emptySet())
        private set

    fun use(request: RequestContext, captureId: Long?) {
        if (busy) return
        busy = true
        result = null
        scope.launch {
            result = try {
                when (val outcome = controller.refreshLink(taskId, request)) {
                    RefreshOutcome.Accepted -> RefreshResult.Accepted
                    is RefreshOutcome.Mismatch -> {
                        if (captureId != null) rejected = rejected + captureId
                        RefreshResult.Mismatch(outcome.reason)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                RefreshResult.Failed(e.message ?: e.javaClass.simpleName)
            } finally {
                busy = false
            }
        }
    }

    fun reject(captureId: Long) {
        rejected = rejected + captureId
    }

    fun clearResult() {
        result = null
    }

    override fun onRetained() = Unit
    override fun onEnteredComposition() = Unit
    override fun onExitedComposition() = Unit
    override fun onRetired() = scope.cancel()
    override fun onUnused() = scope.cancel()

    companion object {
        /**
         * Newest capture that plausibly replaces [task]: anything the page explicitly downloaded, or a
         * resource of the same kind / extension as the task's file.
         */
        fun candidate(task: DownloadTask, captures: List<SniffedResource>, rejected: Set<Long>): SniffedResource? {
            val extension = Links.extensionOf(task.fileName)
            val wanted = when (task.kind) {
                TaskKind.HLS -> ResourceKind.HLS
                TaskKind.DASH -> ResourceKind.DASH
                TaskKind.TORRENT -> ResourceKind.TORRENT
                TaskKind.HTTP -> SnifferClassifier.kindForExtension(extension)
            }
            return captures.firstOrNull { capture ->
                capture.id !in rejected && (
                    capture.fromDownload ||
                        (extension.isNotEmpty() && Links.extensionOf(capture.fileName) == extension) ||
                        (wanted != null && capture.kind == wanted)
                    )
            }
        }
    }
}
