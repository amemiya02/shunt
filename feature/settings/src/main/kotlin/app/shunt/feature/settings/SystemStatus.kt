package app.shunt.feature.settings

import android.Manifest
import android.annotation.SuppressLint
import android.app.StatusBarManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.net.toUri

/** Device facts the settings screen shows; re-read whenever the screen resumes. */
internal data class SystemStatus(
    /** API 30+: MANAGE_EXTERNAL_STORAGE granted. Null below API 30. */
    val allFilesAccess: Boolean?,
    /** API 26–29: WRITE_EXTERNAL_STORAGE granted. Null on API 30+. */
    val legacyStorage: Boolean?,
    val notificationsEnabled: Boolean,
    /** API 33+ asks for POST_NOTIFICATIONS at runtime. */
    val notificationsRuntimePermission: Boolean,
    val ignoringBatteryOptimizations: Boolean,
    val vendor: Vendor,
    val manufacturer: String,
    val versionName: String,
    val versionCode: Long,
    val dynamicColorSupported: Boolean,
    val canRequestTile: Boolean,
) {
    companion object {
        fun read(context: Context): SystemStatus {
            val packageInfo = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
            return SystemStatus(
                allFilesAccess = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) Environment.isExternalStorageManager() else null,
                legacyStorage = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                    ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                } else {
                    null
                },
                notificationsEnabled = NotificationManagerCompat.from(context).areNotificationsEnabled(),
                notificationsRuntimePermission = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
                ignoringBatteryOptimizations = context.getSystemService(PowerManager::class.java)
                    ?.isIgnoringBatteryOptimizations(context.packageName) == true,
                vendor = Vendor.of(Build.MANUFACTURER),
                manufacturer = Build.MANUFACTURER.replaceFirstChar { it.uppercase() },
                versionName = packageInfo?.versionName.orEmpty(),
                versionCode = packageInfo?.let(PackageInfoCompat::getLongVersionCode) ?: 0,
                dynamicColorSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
                canRequestTile = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU,
            )
        }

        /** For previews. */
        fun sample(vendor: Vendor = Vendor.XIAOMI) = SystemStatus(
            allFilesAccess = false,
            legacyStorage = null,
            notificationsEnabled = false,
            notificationsRuntimePermission = true,
            ignoringBatteryOptimizations = false,
            vendor = vendor,
            manufacturer = "Xiaomi",
            versionName = "0.1.0",
            versionCode = 100,
            dynamicColorSupported = true,
            canRequestTile = true,
        )
    }
}

/** System screens the settings rows jump to. Each falls back to a broader screen when the precise one is missing. */
internal object SystemScreens {
    private const val TAG = "SettingsSystemScreens"

    /** The tile lives in :feature:intake; referenced by name so settings does not depend on that module. */
    private const val TILE_SERVICE = "app.shunt.feature.intake.CaptureTileService"

    fun allFilesAccess(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        context.startFirst(
            Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, packageUri(context)),
            Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION),
        )
    }

    // Shunt is distributed outside Google Play; see the permission's note in this module's manifest.
    @SuppressLint("BatteryLife")
    fun batteryOptimisation(context: Context, alreadyExempt: Boolean) {
        val direct = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri(context))
        val list = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        if (alreadyExempt) context.startFirst(list, appDetails(context)) else context.startFirst(direct, list, appDetails(context))
    }

    fun notificationSettings(context: Context) {
        context.startFirst(
            Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
            appDetails(context),
        )
    }

    fun appInfo(context: Context) {
        context.startFirst(appDetails(context))
    }

    fun openUrl(context: Context, url: String) {
        context.startFirst(Intent(Intent.ACTION_VIEW, url.toUri()).addCategory(Intent.CATEGORY_BROWSABLE))
    }

    /** API 33+: lets the system offer to place the capture tile in Quick Settings. */
    fun requestAddTile(context: Context, label: String, onResult: (Boolean) -> Unit) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return onResult(false)
        val manager = context.getSystemService(StatusBarManager::class.java) ?: return onResult(false)
        val icon = context.packageManager.getServiceIconOrNull(ComponentName(context.packageName, TILE_SERVICE))
            ?: Icon.createWithResource(context, android.R.drawable.stat_sys_download)
        manager.requestAddTileService(
            ComponentName(context.packageName, TILE_SERVICE),
            label,
            icon,
            ContextCompat.getMainExecutor(context),
        ) { result ->
            onResult(
                result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED ||
                    result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ALREADY_ADDED,
            )
        }
    }

    private fun PackageManager.getServiceIconOrNull(component: ComponentName): Icon? = runCatching {
        val info = getServiceInfo(component, 0)
        if (info.icon != 0) Icon.createWithResource(component.packageName, info.icon) else null
    }.getOrNull()

    private fun packageUri(context: Context) = "package:${context.packageName}".toUri()

    private fun appDetails(context: Context) = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri(context))

    private fun Context.startFirst(vararg intents: Intent) {
        for (intent in intents) {
            try {
                startActivity(intent)
                return
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (e: SecurityException) {
                Log.w(TAG, "Refused to open ${intent.action}", e)
                continue
            }
        }
        Log.w(TAG, "No screen available for ${intents.firstOrNull()?.action}")
    }
}
