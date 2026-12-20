package app.shunt.model

import kotlinx.coroutines.flow.StateFlow

/** The single facade the UI talks to. Implemented in :core:system. All functions are main-safe. */
interface ShuntController {
    /** All tasks, ordered by [DownloadTask.queueOrder]. Persisted fields only; live numbers are in [snapshots]. */
    val tasks: StateFlow<List<DownloadTask>>

    /** Live telemetry keyed by task id; a new immutable map roughly every 300 ms while anything transfers. */
    val snapshots: StateFlow<Map<String, TransferSnapshot>>

    /** Resolve size / name / resumability / stream variants / torrent file tree. Throws [ShuntException]. */
    suspend fun probe(intake: IntakeRequest): ProbeResult

    /** Returns the new task id. */
    suspend fun enqueue(spec: NewTaskSpec): String

    fun pause(id: String)
    fun resume(id: String)
    fun pauseAll()
    fun resumeAll()
    fun remove(id: String, deleteFiles: Boolean)

    /** Swap the URL/headers of a task that is in NEEDS_REFRESH (or any non-running state) and resume it. */
    suspend fun refreshLink(id: String, newRequest: RequestContext): RefreshOutcome

    /** Local `http://127.0.0.1:<port>/...` URL for playing a torrent file while it downloads; null if not applicable. */
    fun streamUrl(id: String, fileIndex: Int = 0): String?

    suspend fun peers(id: String): List<PeerInfo>

    /** Directory a new file would go to under the current settings (category sub-folder applied). */
    fun directoryFor(fileName: String): String
}

interface SettingsStore {
    val settings: StateFlow<ShuntSettings>
    suspend fun update(transform: (ShuntSettings) -> ShuntSettings)
}

enum class ThemeMode { SYSTEM, LIGHT, DARK }

data class ShuntSettings(
    /** Absolute download root; empty = default (`Download/Shunt` with all-files access, else app external dir). */
    val downloadRoot: String = "",
    val categorize: Boolean = true,
    val maxConcurrentTasks: Int = 3,
    val defaultConnections: Int = 8,
    val wifiOnlyByDefault: Boolean = false,
    /** Pause everything the moment the active network becomes metered. */
    val pauseOnMetered: Boolean = true,
    /** 0 = unlimited. */
    val maxDownloadKbps: Int = 0,
    val maxUploadKbps: Int = 0,
    val userAgent: String = "",
    /** e.g. `socks5://127.0.0.1:1080` or `http://host:port`; empty = direct. */
    val proxy: String = "",
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val dynamicColor: Boolean = true,
    val amoledBlack: Boolean = false,
    val seedAfterDownload: Boolean = false,
    val torrentMaxConnections: Int = 60,
    val torrentDht: Boolean = true,
    val checkUpdates: Boolean = true,
)

/** Process-wide service locator, assigned once in Application.onCreate before any UI runs. */
object Shunt {
    lateinit var controller: ShuntController
    lateinit var settings: SettingsStore
    lateinit var updater: Updater
}

data class UpdateInfo(val versionName: String, val notes: String, val apkUrl: String, val sizeBytes: Long, val pageUrl: String)

interface Updater {
    /** Latest GitHub release newer than the installed version, or null. Throws [ShuntException] on network errors. */
    suspend fun check(): UpdateInfo?

    /** Download the APK, verify its signing certificate matches the installed app, then hand it to the system installer. */
    suspend fun downloadAndInstall(info: UpdateInfo, onProgress: (Float) -> Unit)
}
