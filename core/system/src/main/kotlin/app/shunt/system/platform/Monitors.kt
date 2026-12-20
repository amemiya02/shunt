package app.shunt.system.platform

import android.app.Activity
import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import app.shunt.system.core.NetworkState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Tracks the default network: connectivity, metered-ness, and (API 29+) whether background data is blocked. */
internal class NetworkMonitor(context: Context) {
    private val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val lock = Any()
    private var network: Network? = null
    private var capabilities: NetworkCapabilities? = null
    private var blocked = false
    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<NetworkState> = _state.asStateFlow()

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = synchronized(lock) {
            this@NetworkMonitor.network = network
            blocked = false
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) = synchronized(lock) {
            this@NetworkMonitor.network = network
            capabilities = networkCapabilities
            publish()
        }

        override fun onBlockedStatusChanged(network: Network, blocked: Boolean) = synchronized(lock) {
            if (network == this@NetworkMonitor.network) {
                this@NetworkMonitor.blocked = blocked
                publish()
            }
        }

        override fun onLost(network: Network) = synchronized(lock) {
            if (network == this@NetworkMonitor.network) {
                this@NetworkMonitor.network = null
                capabilities = null
                blocked = false
                publish()
            }
        }
    }

    fun register() {
        connectivity.registerDefaultNetworkCallback(callback)
    }

    private fun publish() {
        _state.value = capabilities?.let { stateOf(it, blocked) } ?: NetworkState.Offline
    }

    private fun initialState(): NetworkState {
        val active = connectivity.activeNetwork ?: return NetworkState.Offline
        val caps = connectivity.getNetworkCapabilities(active) ?: return NetworkState.Offline
        return stateOf(caps, blocked = false)
    }

    private fun stateOf(caps: NetworkCapabilities, blocked: Boolean): NetworkState {
        val unmetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) ||
            (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_TEMPORARILY_NOT_METERED))
        return NetworkState(
            connected = !blocked && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET),
            metered = !unmetered,
        )
    }
}

/** True while the device reports THERMAL_STATUS_SEVERE or worse (API 29+). */
internal class ThermalMonitor(context: Context) {
    private val app = context.applicationContext
    private val _hot = MutableStateFlow(false)
    val hot: StateFlow<Boolean> = _hot.asStateFlow()

    fun register() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        val power = app.getSystemService(PowerManager::class.java)
        _hot.value = power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE
        power.addThermalStatusListener(app.mainExecutor) { status -> _hot.value = status >= PowerManager.THERMAL_STATUS_SEVERE }
    }
}

/** Whether any activity of the app is started (visible). */
internal class AppVisibility(private val application: Application) : Application.ActivityLifecycleCallbacks {
    private var started = 0
    private val _visible = MutableStateFlow(false)
    val visible: StateFlow<Boolean> = _visible.asStateFlow()

    fun register() = application.registerActivityLifecycleCallbacks(this)

    override fun onActivityStarted(activity: Activity) {
        started++
        _visible.value = true
    }

    override fun onActivityStopped(activity: Activity) {
        started = (started - 1).coerceAtLeast(0)
        _visible.value = started > 0
    }

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
    override fun onActivityResumed(activity: Activity) = Unit
    override fun onActivityPaused(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}

/** Partial wake lock + Wi-Fi lock, held only while bytes move. */
internal class TransferLocks(context: Context) {
    private val app = context.applicationContext
    private val wakeLock = app.getSystemService(PowerManager::class.java)
        .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Shunt:transfers")
        .apply { setReferenceCounted(false) }

    @Suppress("DEPRECATION")
    private val wifiLock = app.getSystemService(WifiManager::class.java)
        .createWifiLock(
            // HIGH_PERF stopped having any effect in API 34; LOW_LATENCY is its replacement there.
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF,
            "Shunt:transfers",
        )
        .apply { setReferenceCounted(false) }
    private var acquiredAt = 0L

    /** Call on every activity change; re-arms the wake lock's safety timeout while transfers continue. */
    fun hold(moving: Boolean) {
        if (moving) {
            val now = SystemClock.elapsedRealtime()
            if (!wakeLock.isHeld || now - acquiredAt > REARM_MS) {
                wakeLock.acquire(WAKE_TIMEOUT_MS)
                acquiredAt = now
            }
            if (!wifiLock.isHeld) toggleWifiLock(acquire = true)
        } else {
            if (wakeLock.isHeld) wakeLock.release()
            if (wifiLock.isHeld) toggleWifiLock(acquire = false)
        }
    }

    /** Some devices without Wi-Fi hardware throw from WifiLock; transfers work without it. */
    private fun toggleWifiLock(acquire: Boolean) {
        try {
            if (acquire) wifiLock.acquire() else wifiLock.release()
        } catch (e: RuntimeException) {
            Log.w("ShuntLocks", "Wi-Fi lock unavailable", e)
        }
    }

    private companion object {
        const val WAKE_TIMEOUT_MS = 10 * 60 * 1000L
        const val REARM_MS = 5 * 60 * 1000L
    }
}
