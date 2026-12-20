package app.shunt.feature.settings

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.retain.RetainObserver
import androidx.compose.runtime.setValue
import app.shunt.model.UpdateInfo
import app.shunt.model.Updater
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

internal sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data object UpToDate : UpdateState
    data class Available(val info: UpdateInfo) : UpdateState
    data class Downloading(val info: UpdateInfo) : UpdateState
    /** The verified APK went to the system installer; Android takes over from here. */
    data class HandedToInstaller(val info: UpdateInfo) : UpdateState
    data class Failed(val message: String, val info: UpdateInfo?) : UpdateState
}

/** Drives the About section's update check; retained so a download survives rotation. */
@Stable
internal class UpdateChecker(private val updater: Updater?) : RetainObserver {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    var state by mutableStateOf<UpdateState>(UpdateState.Idle)
        private set

    /** 0..1 while [UpdateState.Downloading]. */
    var progress by mutableFloatStateOf(0f)
        private set

    fun check() {
        val updater = updater ?: return
        if (state == UpdateState.Checking || state is UpdateState.Downloading) return
        state = UpdateState.Checking
        scope.launch {
            state = try {
                updater.check()?.let(UpdateState::Available) ?: UpdateState.UpToDate
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UpdateState.Failed(e.message ?: e.javaClass.simpleName, null)
            }
        }
    }

    fun install(info: UpdateInfo) {
        val updater = updater ?: return
        if (state is UpdateState.Downloading) return
        progress = 0f
        state = UpdateState.Downloading(info)
        scope.launch {
            state = try {
                updater.downloadAndInstall(info) { fraction -> progress = fraction.coerceIn(0f, 1f) }
                UpdateState.HandedToInstaller(info)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                UpdateState.Failed(e.message ?: e.javaClass.simpleName, info)
            }
        }
    }

    /** For previews. */
    internal fun show(preview: UpdateState, fraction: Float = 0f) {
        state = preview
        progress = fraction
    }

    override fun onRetained() = Unit
    override fun onEnteredComposition() = Unit
    override fun onExitedComposition() = Unit
    override fun onRetired() = scope.cancel()
    override fun onUnused() = scope.cancel()
}
