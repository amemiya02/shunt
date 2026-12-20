package app.shunt.system

import android.app.Application
import android.util.Log
import app.shunt.data.DataStoreSettingsStore
import app.shunt.data.TaskRepository
import app.shunt.engine.DownloadEngine
import app.shunt.model.Shunt
import app.shunt.system.core.DefaultShuntController
import app.shunt.system.core.NetworkState
import app.shunt.system.host.ExecutionHost
import app.shunt.system.host.TransferSupervisor
import app.shunt.system.notify.TransferNotifications
import app.shunt.system.platform.AppVisibility
import app.shunt.system.platform.NetworkMonitor
import app.shunt.system.platform.ThermalMonitor
import app.shunt.system.platform.TransferLocks
import app.shunt.system.storage.StoragePolicy
import app.shunt.system.update.GitHubUpdater
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.launch

/** Process-wide wiring of persistence, the controller, background execution and the updater. */
object ShuntRuntime {
    @Volatile
    internal var current: Runtime? = null
        private set

    /**
     * Idempotent. Builds the database, settings, controller and updater; assigns [Shunt.controller],
     * [Shunt.settings] and [Shunt.updater]; restores unfinished tasks. Call from `Application.onCreate`.
     *
     * @param githubRepo `owner/name` of the repository whose releases carry the APKs.
     */
    fun install(app: Application, engines: List<DownloadEngine>, githubRepo: String) {
        if (current != null) return
        synchronized(this) {
            if (current != null) return
            val runtime = Runtime(app, engines, githubRepo)
            current = runtime
            runtime.start()
        }
    }

    internal class Runtime(app: Application, engines: List<DownloadEngine>, githubRepo: String) {
        val scope = CoroutineScope(
            SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> Log.e(TAG, "Uncaught in runtime scope", e) },
        )
        private val settingsStore = DataStoreSettingsStore(app, scope)
        private val repository = TaskRepository.create(app)
        private val storage = StoragePolicy(app)
        private val notifications = TransferNotifications(app)
        private val visibility = AppVisibility(app)
        private val network = NetworkMonitor(app)
        private val thermal = ThermalMonitor(app)
        private val locks = TransferLocks(app)

        /** Activity start/stop around a configuration change must not look like leaving the app. */
        @OptIn(ExperimentalCoroutinesApi::class)
        private val visible: StateFlow<Boolean> = visibility.visible
            .transformLatest { if (!it) delay(VISIBILITY_SETTLE_MS); emit(it) }
            .stateIn(scope, SharingStarted.Eagerly, false)

        /** Losing the network takes effect at once; regaining it waits briefly for the link to settle. */
        @OptIn(ExperimentalCoroutinesApi::class)
        private val settledNetwork: StateFlow<NetworkState> = network.state
            .transformLatest { if (it.connected) delay(NETWORK_SETTLE_MS); emit(it) }
            .stateIn(scope, SharingStarted.Eagerly, network.state.value)

        private val executionAllowed: StateFlow<Boolean>

        val controller: DefaultShuntController
        val host: ExecutionHost
        val updater: GitHubUpdater

        init {
            val platform = AndroidControllerPlatform(app, storage, notifications, settingsStore.settings)
            // The host needs the controller and the controller needs to know whether the host is up: mirror its state.
            val hostState = MutableStateFlow(ExecutionHost.State.INACTIVE)
            executionAllowed = combine(hostState, visible) { state, isVisible -> state == ExecutionHost.State.ACTIVE || isVisible }
                .stateIn(scope, SharingStarted.Eagerly, false)
            controller = DefaultShuntController(
                engines = engines,
                store = repository,
                settings = settingsStore.settings,
                network = settledNetwork,
                executionAllowed = executionAllowed,
                thermalThrottle = thermal.hot,
                platform = platform,
                scope = scope,
            )
            host = ExecutionHost(
                context = app,
                notifications = notifications,
                activity = { controller.activity.value },
                controllerReady = { controller.restored.value },
                scope = scope,
                flushEngines = { controller.flushAll() },
                onUserStopped = { controller.pauseAll() },
            )
            scope.launch { host.state.collect { hostState.value = it } }
            updater = GitHubUpdater(
                context = app,
                repository = githubRepo,
                isAppVisible = { visibility.visible.value },
                onInstallNeedsUser = { version, confirm -> notifications.installReady(version, confirm) },
            )
        }

        fun start() {
            Shunt.controller = controller
            Shunt.settings = settingsStore
            Shunt.updater = updater
            notifications.createChannels()
            visibility.register()
            network.register()
            thermal.register()
            controller.start(prerequisites = { settingsStore.awaitLoaded() })
            TransferSupervisor(scope, controller.activity, controller.restored, visible, host, locks).start()
        }
    }

    private const val TAG = "ShuntRuntime"
    private const val VISIBILITY_SETTLE_MS = 700L
    private const val NETWORK_SETTLE_MS = 800L
}
