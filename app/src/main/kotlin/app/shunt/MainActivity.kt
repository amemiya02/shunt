package app.shunt

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.DownloadDone
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.DownloadDone
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.TravelExplore
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.shunt.feature.downloads.DownloadsFilter
import app.shunt.feature.downloads.DownloadsPane
import app.shunt.feature.intake.SmartProbeSheet
import app.shunt.feature.intake.sniffer.SnifferScreen
import app.shunt.feature.settings.SettingsScreen
import app.shunt.model.Shunt
import app.shunt.ui.ShuntTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setContent {
            val settings by Shunt.settings.settings.collectAsStateWithLifecycle()
            ShuntTheme(settings) { ShuntRoot() }
        }
    }
}

private enum class Destination(val label: Int, val icon: ImageVector, val selectedIcon: ImageVector) {
    TRANSFERS(R.string.nav_transfers, Icons.Outlined.Download, Icons.Rounded.Download),
    COMPLETED(R.string.nav_completed, Icons.Outlined.DownloadDone, Icons.Rounded.DownloadDone),
    SNIFFER(R.string.nav_sniffer, Icons.Outlined.TravelExplore, Icons.Rounded.TravelExplore),
    SETTINGS(R.string.nav_settings, Icons.Outlined.Settings, Icons.Rounded.Settings),
}

@Composable
private fun ShuntRoot() {
    var destination by rememberSaveable { mutableStateOf(Destination.TRANSFERS) }
    var probeOpen by rememberSaveable { mutableStateOf(false) }
    var refreshTaskId by rememberSaveable { mutableStateOf<String?>(null) }
    val wide = LocalConfiguration.current.screenWidthDp >= 840

    NotificationPermission()

    val refreshing = refreshTaskId
    if (refreshing != null) {
        BackHandler { refreshTaskId = null }
        SnifferScreen(
            initialUrl = null,
            refreshTaskId = refreshing,
            onClose = { refreshTaskId = null },
            modifier = Modifier.fillMaxSize(),
        )
        return
    }

    NavigationSuiteScaffold(
        navigationSuiteItems = {
            Destination.entries.forEach { item ->
                val selected = item == destination
                item(
                    selected = selected,
                    onClick = { destination = item },
                    icon = { Icon(if (selected) item.selectedIcon else item.icon, contentDescription = null) },
                    label = { Text(stringResource(item.label)) },
                )
            }
        },
    ) {
        BackHandler(enabled = destination != Destination.TRANSFERS) { destination = Destination.TRANSFERS }
        when (destination) {
            Destination.TRANSFERS, Destination.COMPLETED -> DownloadsPane(
                filter = if (destination == Destination.TRANSFERS) DownloadsFilter.ACTIVE else DownloadsFilter.COMPLETED,
                wide = wide,
                onAdd = { probeOpen = true },
                onRefreshLink = { refreshTaskId = it },
                modifier = Modifier.fillMaxSize(),
            )
            Destination.SNIFFER -> SnifferScreen(
                initialUrl = null,
                refreshTaskId = null,
                onClose = { destination = Destination.TRANSFERS },
                modifier = Modifier.fillMaxSize(),
            )
            Destination.SETTINGS -> SettingsScreen(
                modifier = Modifier.fillMaxSize(),
                onOpenSniffer = { destination = Destination.SNIFFER },
            )
        }
    }

    if (probeOpen) SmartProbeSheet(initial = emptyList(), onDismiss = { probeOpen = false })
}

/** Ask once per launch; transfers work without it, only the progress notification is lost. */
@Composable
private fun NotificationPermission() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    val context = androidx.compose.ui.platform.LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {}
    var asked by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted && !asked) {
            asked = true
            launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
}
