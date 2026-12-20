package app.shunt.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import app.shunt.model.SettingsStore
import app.shunt.model.ShuntSettings
import app.shunt.model.ThemeMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.stateIn
import java.io.IOException

/**
 * [SettingsStore] backed by Preferences DataStore. Exactly one instance may exist per process
 * (DataStore forbids two active stores on the same file), which [app.shunt.system.ShuntRuntime] guarantees.
 */
class DataStoreSettingsStore(context: Context, scope: CoroutineScope) : SettingsStore {
    private val store: DataStore<Preferences> = PreferenceDataStoreFactory.create(
        corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() },
        scope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
        produceFile = { context.applicationContext.preferencesDataStoreFile(FILE_NAME) },
    )
    private val loaded = CompletableDeferred<Unit>()

    override val settings: StateFlow<ShuntSettings> = store.data
        .catch { e -> if (e is IOException) emit(emptyPreferences()) else throw e }
        .map(::decode)
        .onEach { loaded.complete(Unit) }
        .stateIn(scope, SharingStarted.Eagerly, ShuntSettings())

    /** Suspends until the persisted values have been read once, then returns them. */
    suspend fun awaitLoaded(): ShuntSettings {
        loaded.await()
        return settings.value
    }

    override suspend fun update(transform: (ShuntSettings) -> ShuntSettings) {
        store.edit { prefs -> encode(sanitize(transform(decode(prefs))), prefs) }
    }

    private fun decode(p: Preferences): ShuntSettings {
        val d = ShuntSettings()
        return sanitize(
            ShuntSettings(
                downloadRoot = p[K.downloadRoot] ?: d.downloadRoot,
                categorize = p[K.categorize] ?: d.categorize,
                maxConcurrentTasks = p[K.maxConcurrentTasks] ?: d.maxConcurrentTasks,
                defaultConnections = p[K.defaultConnections] ?: d.defaultConnections,
                wifiOnlyByDefault = p[K.wifiOnlyByDefault] ?: d.wifiOnlyByDefault,
                pauseOnMetered = p[K.pauseOnMetered] ?: d.pauseOnMetered,
                maxDownloadKbps = p[K.maxDownloadKbps] ?: d.maxDownloadKbps,
                maxUploadKbps = p[K.maxUploadKbps] ?: d.maxUploadKbps,
                userAgent = p[K.userAgent] ?: d.userAgent,
                proxy = p[K.proxy] ?: d.proxy,
                themeMode = p[K.themeMode]?.let { name -> ThemeMode.entries.firstOrNull { it.name == name } } ?: d.themeMode,
                dynamicColor = p[K.dynamicColor] ?: d.dynamicColor,
                amoledBlack = p[K.amoledBlack] ?: d.amoledBlack,
                seedAfterDownload = p[K.seedAfterDownload] ?: d.seedAfterDownload,
                torrentMaxConnections = p[K.torrentMaxConnections] ?: d.torrentMaxConnections,
                torrentDht = p[K.torrentDht] ?: d.torrentDht,
                checkUpdates = p[K.checkUpdates] ?: d.checkUpdates,
            ),
        )
    }

    private fun encode(s: ShuntSettings, p: MutablePreferences) {
        p[K.downloadRoot] = s.downloadRoot
        p[K.categorize] = s.categorize
        p[K.maxConcurrentTasks] = s.maxConcurrentTasks
        p[K.defaultConnections] = s.defaultConnections
        p[K.wifiOnlyByDefault] = s.wifiOnlyByDefault
        p[K.pauseOnMetered] = s.pauseOnMetered
        p[K.maxDownloadKbps] = s.maxDownloadKbps
        p[K.maxUploadKbps] = s.maxUploadKbps
        p[K.userAgent] = s.userAgent
        p[K.proxy] = s.proxy
        p[K.themeMode] = s.themeMode.name
        p[K.dynamicColor] = s.dynamicColor
        p[K.amoledBlack] = s.amoledBlack
        p[K.seedAfterDownload] = s.seedAfterDownload
        p[K.torrentMaxConnections] = s.torrentMaxConnections
        p[K.torrentDht] = s.torrentDht
        p[K.checkUpdates] = s.checkUpdates
    }

    private fun sanitize(s: ShuntSettings): ShuntSettings = s.copy(
        downloadRoot = s.downloadRoot.trim().trimEnd('/'),
        maxConcurrentTasks = s.maxConcurrentTasks.coerceIn(1, 10),
        defaultConnections = s.defaultConnections.coerceIn(1, 32),
        maxDownloadKbps = s.maxDownloadKbps.coerceAtLeast(0),
        maxUploadKbps = s.maxUploadKbps.coerceAtLeast(0),
        userAgent = s.userAgent.trim(),
        proxy = s.proxy.trim(),
        torrentMaxConnections = s.torrentMaxConnections.coerceIn(10, 2000),
    )

    private object K {
        val downloadRoot = stringPreferencesKey("download_root")
        val categorize = booleanPreferencesKey("categorize")
        val maxConcurrentTasks = intPreferencesKey("max_concurrent_tasks")
        val defaultConnections = intPreferencesKey("default_connections")
        val wifiOnlyByDefault = booleanPreferencesKey("wifi_only_by_default")
        val pauseOnMetered = booleanPreferencesKey("pause_on_metered")
        val maxDownloadKbps = intPreferencesKey("max_download_kbps")
        val maxUploadKbps = intPreferencesKey("max_upload_kbps")
        val userAgent = stringPreferencesKey("user_agent")
        val proxy = stringPreferencesKey("proxy")
        val themeMode = stringPreferencesKey("theme_mode")
        val dynamicColor = booleanPreferencesKey("dynamic_color")
        val amoledBlack = booleanPreferencesKey("amoled_black")
        val seedAfterDownload = booleanPreferencesKey("seed_after_download")
        val torrentMaxConnections = intPreferencesKey("torrent_max_connections")
        val torrentDht = booleanPreferencesKey("torrent_dht")
        val checkUpdates = booleanPreferencesKey("check_updates")
    }

    private companion object {
        const val FILE_NAME = "shunt_settings"
    }
}
