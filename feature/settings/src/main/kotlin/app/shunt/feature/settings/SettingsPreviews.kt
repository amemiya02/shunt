package app.shunt.feature.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewLightDark
import app.shunt.model.ShuntSettings
import app.shunt.model.UpdateInfo
import app.shunt.ui.ShuntTheme

private object PreviewActions : SettingsActions {
    override fun update(transform: (ShuntSettings) -> ShuntSettings) = Unit
    override fun grantStorage() = Unit
    override fun requestNotifications() = Unit
    override fun openBatteryOptimisation() = Unit
    override fun openAppInfo() = Unit
    override fun openUrl(url: String) = Unit
    override fun addTile() = Unit
    override fun openSniffer() = Unit
    override fun checkForUpdate() = Unit
    override fun installUpdate(info: UpdateInfo) = Unit
    override fun deviceUserAgent(): String? = null
}

private val previewUpdate = UpdateInfo(
    versionName = "1.4.0",
    notes = "• Faster resume for HLS streams\n• Torrent file picker remembers folders\n• Fixes for HyperOS background limits",
    apkUrl = "https://example.com/shunt-1.4.0.apk",
    sizeBytes = 18_400_000,
    pageUrl = "https://example.com/releases/1.4.0",
)

@Composable
private fun SettingsPreview(
    settings: ShuntSettings = ShuntSettings(dynamicColor = false),
    status: SystemStatus = SystemStatus.sample(),
    update: UpdateState = UpdateState.Idle,
    progress: Float = 0f,
) {
    val updates = remember { UpdateChecker(null).apply { show(update, progress) } }
    ShuntTheme(settings) {
        Surface(color = MaterialTheme.colorScheme.surface) {
            SettingsContent(
                settings = settings,
                status = status,
                updates = updates,
                actions = PreviewActions,
                snackbar = remember { SnackbarHostState() },
                repositoryUrl = "https://github.com/amemiya02/shunt",
                appFolder = "/storage/emulated/0/Android/data/app.shunt/files",
            )
        }
    }
}

@PreviewLightDark
@Composable
private fun SettingsTopPreview() = SettingsPreview()

@Preview(name = "Granted · pure black", heightDp = 2400)
@Composable
private fun SettingsFullPreview() = SettingsPreview(
    settings = ShuntSettings(dynamicColor = false, amoledBlack = true, themeMode = app.shunt.model.ThemeMode.DARK, proxy = "socks5://127.0.0.1:1080"),
    status = SystemStatus.sample(Vendor.SAMSUNG).copy(allFilesAccess = true, notificationsEnabled = true, ignoringBatteryOptimizations = true),
    update = UpdateState.Available(previewUpdate),
)

@Preview(name = "Downloading update", heightDp = 2400)
@Composable
private fun SettingsDownloadingPreview() = SettingsPreview(
    status = SystemStatus.sample(Vendor.HUAWEI),
    update = UpdateState.Downloading(previewUpdate),
    progress = 0.42f,
)

@PreviewLightDark
@Composable
private fun SpeedLimitDialogPreview() = ShuntTheme(ShuntSettings(dynamicColor = false)) {
    Column { SpeedLimitDialog(title = "Download speed limit", currentKbps = 1500, onDismiss = {}, onConfirm = {}) }
}
