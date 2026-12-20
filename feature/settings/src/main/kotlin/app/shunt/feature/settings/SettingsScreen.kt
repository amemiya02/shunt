package app.shunt.feature.settings

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.os.Build
import android.webkit.WebSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LargeTopAppBar
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.rememberTopAppBarState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.core.app.ActivityCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.shunt.model.Shunt
import app.shunt.model.ShuntSettings
import app.shunt.model.UpdateInfo
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Everything the settings rows can ask for; [SettingsScreen] wires it to the platform, previews to no-ops. */
internal interface SettingsActions {
    fun update(transform: (ShuntSettings) -> ShuntSettings)
    fun grantStorage()
    fun requestNotifications()
    fun openBatteryOptimisation()
    fun openAppInfo()
    fun openUrl(url: String)
    fun addTile()
    fun openSniffer()
    fun checkForUpdate()
    fun installUpdate(info: UpdateInfo)
    /** The WebView's user agent, i.e. what this phone's browser sends; null when WebView is unavailable. */
    fun deviceUserAgent(): String?
}

internal enum class SettingsDialog { DOWNLOAD_ROOT, DOWNLOAD_LIMIT, UPLOAD_LIMIT, USER_AGENT, PROXY, LICENSES }

/** Settings bound to [Shunt.settings], plus device status and the update checker. Draws its own top app bar. */
@Composable
fun SettingsScreen(modifier: Modifier = Modifier, onOpenSniffer: () -> Unit = {}) {
    val context = LocalContext.current
    val settings by Shunt.settings.settings.collectAsStateWithLifecycle()
    var status by remember { mutableStateOf(SystemStatus.read(context)) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { status = SystemStatus.read(context) }

    val updates = retain { UpdateChecker(Shunt.updater) }
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    val tileAdded = stringResource(R.string.settings_tile_added)
    val tileLabel = stringResource(R.string.settings_tile_name)

    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        status = SystemStatus.read(context)
        // Denied without the dialog showing means "don't ask again": only the system screen can change it now.
        if (!granted && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val activity = context.findActivity()
            if (activity != null && !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.POST_NOTIFICATIONS)) {
                SystemScreens.notificationSettings(context)
            }
        }
    }
    val storagePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        status = SystemStatus.read(context)
        if (!granted) SystemScreens.appInfo(context)
    }

    val currentOnOpenSniffer by rememberUpdatedState(onOpenSniffer)
    val actions = remember(context) {
        object : SettingsActions {
            override fun update(transform: (ShuntSettings) -> ShuntSettings) {
                // A write that already started must land even if the user leaves the screen right away.
                scope.launch(start = CoroutineStart.UNDISPATCHED) {
                    withContext(NonCancellable) { Shunt.settings.update(transform) }
                }
            }

            override fun grantStorage() {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    SystemScreens.allFilesAccess(context)
                } else {
                    storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                }
            }

            override fun requestNotifications() {
                val needsRuntimeGrant = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                if (needsRuntimeGrant) {
                    notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    SystemScreens.notificationSettings(context)
                }
            }

            override fun openBatteryOptimisation() = SystemScreens.batteryOptimisation(context, status.ignoringBatteryOptimizations)
            override fun openAppInfo() = SystemScreens.appInfo(context)
            override fun openUrl(url: String) = SystemScreens.openUrl(context, url)
            override fun addTile() = SystemScreens.requestAddTile(context, tileLabel) { added ->
                if (added) scope.launch { snackbar.showSnackbar(tileAdded) }
            }

            override fun openSniffer() = currentOnOpenSniffer()
            override fun checkForUpdate() = updates.check()
            override fun installUpdate(info: UpdateInfo) = updates.install(info)
            override fun deviceUserAgent(): String? = runCatching { WebSettings.getDefaultUserAgent(context) }.getOrNull()
        }
    }

    SettingsContent(
        settings = settings,
        status = status,
        updates = updates,
        actions = actions,
        snackbar = snackbar,
        repositoryUrl = REPOSITORY_URL,
        appFolder = remember { context.getExternalFilesDir(null)?.absolutePath },
        modifier = modifier,
    )
}

internal val REPOSITORY_URL = "https://github.com/" + BuildConfig.GITHUB_REPO

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsContent(
    settings: ShuntSettings,
    status: SystemStatus,
    updates: UpdateChecker,
    actions: SettingsActions,
    snackbar: SnackbarHostState,
    repositoryUrl: String,
    appFolder: String?,
    modifier: Modifier = Modifier,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior(rememberTopAppBarState())
    var dialog by rememberSaveable { mutableStateOf<SettingsDialog?>(null) }
    Scaffold(
        modifier = modifier.fillMaxSize().nestedScroll(scrollBehavior.nestedScrollConnection),
        topBar = {
            LargeTopAppBar(title = { Text(stringResource(R.string.settings_title)) }, scrollBehavior = scrollBehavior)
        },
        snackbarHost = { SnackbarHost(snackbar) },
    ) { padding ->
        LazyColumn(contentPadding = padding) {
            storageSection(settings, status, actions, onEditRoot = { dialog = SettingsDialog.DOWNLOAD_ROOT })
            transfersSection(
                settings, actions,
                onEditDownloadLimit = { dialog = SettingsDialog.DOWNLOAD_LIMIT },
                onEditUploadLimit = { dialog = SettingsDialog.UPLOAD_LIMIT },
            )
            networkSection(
                settings, actions,
                onEditUserAgent = { dialog = SettingsDialog.USER_AGENT },
                onEditProxy = { dialog = SettingsDialog.PROXY },
            )
            torrentSection(settings, actions)
            appearanceSection(settings, status, actions)
            backgroundSection(status, actions)
            browserSection(status, actions, repositoryUrl)
            aboutSection(settings, status, updates, actions, repositoryUrl, onOpenLicenses = { dialog = SettingsDialog.LICENSES })
        }
    }

    when (dialog) {
        SettingsDialog.DOWNLOAD_ROOT -> DownloadRootDialog(
            current = settings.downloadRoot,
            appFolder = appFolder,
            onDismiss = { dialog = null },
            onConfirm = { root ->
                actions.update { it.copy(downloadRoot = root) }
                dialog = null
            },
        )
        SettingsDialog.DOWNLOAD_LIMIT -> SpeedLimitDialog(
            title = stringResource(R.string.settings_download_limit),
            currentKbps = settings.maxDownloadKbps,
            onDismiss = { dialog = null },
            onConfirm = { kbps ->
                actions.update { it.copy(maxDownloadKbps = kbps) }
                dialog = null
            },
        )
        SettingsDialog.UPLOAD_LIMIT -> SpeedLimitDialog(
            title = stringResource(R.string.settings_upload_limit),
            currentKbps = settings.maxUploadKbps,
            onDismiss = { dialog = null },
            onConfirm = { kbps ->
                actions.update { it.copy(maxUploadKbps = kbps) }
                dialog = null
            },
        )
        SettingsDialog.USER_AGENT -> UserAgentDialog(settings.userAgent, actions, onDismiss = { dialog = null })
        SettingsDialog.PROXY -> ProxyDialog(settings.proxy, actions, onDismiss = { dialog = null })
        SettingsDialog.LICENSES -> LicensesDialog(
            onDismiss = { dialog = null },
            onOpenSource = { actions.openUrl(repositoryUrl) },
        )
        null -> Unit
    }
}

@Composable
private fun UserAgentDialog(current: String, actions: SettingsActions, onDismiss: () -> Unit) {
    val tooLong = pluralStringResource(R.plurals.settings_user_agent_too_long, UserAgents.MAX_LENGTH, UserAgents.MAX_LENGTH)
    val control = stringResource(R.string.settings_user_agent_control)
    val deviceAgent = remember { actions.deviceUserAgent() }
    TextSettingDialog(
        title = stringResource(R.string.settings_user_agent),
        initial = current,
        label = stringResource(R.string.settings_user_agent_field),
        supporting = stringResource(R.string.settings_user_agent_hint),
        placeholder = stringResource(R.string.settings_value_default),
        monospace = true,
        validate = { value ->
            when (UserAgents.issueOf(value.trim())) {
                UserAgentIssue.CONTROL_CHARACTERS -> control
                UserAgentIssue.TOO_LONG -> tooLong
                null -> null
            }
        },
        suggestions = buildList {
            add(Suggestion(stringResource(R.string.settings_value_default), ""))
            if (deviceAgent != null) add(Suggestion(stringResource(R.string.settings_user_agent_device), deviceAgent))
        },
        onDismiss = onDismiss,
        onConfirm = { value ->
            actions.update { it.copy(userAgent = value) }
            onDismiss()
        },
    )
}

@Composable
private fun ProxyDialog(current: String, actions: SettingsActions, onDismiss: () -> Unit) {
    val messages = mapOf(
        ProxyCheck.Reason.MISSING_SCHEME to stringResource(R.string.settings_proxy_missing_scheme),
        ProxyCheck.Reason.UNSUPPORTED_SCHEME to stringResource(R.string.settings_proxy_unsupported_scheme, ProxyValidator.schemes.joinToString(", ")),
        ProxyCheck.Reason.MISSING_HOST to stringResource(R.string.settings_proxy_missing_host),
        ProxyCheck.Reason.INVALID_HOST to stringResource(R.string.settings_proxy_invalid_host),
        ProxyCheck.Reason.MISSING_PORT to stringResource(R.string.settings_proxy_missing_port),
        ProxyCheck.Reason.INVALID_PORT to stringResource(R.string.settings_proxy_invalid_port),
        ProxyCheck.Reason.UNEXPECTED_PATH to stringResource(R.string.settings_proxy_path),
    )
    TextSettingDialog(
        title = stringResource(R.string.settings_proxy),
        initial = current,
        label = stringResource(R.string.settings_proxy_field),
        supporting = stringResource(R.string.settings_proxy_hint),
        placeholder = "socks5://127.0.0.1:1080",
        keyboardType = KeyboardType.Uri,
        validate = { value -> (ProxyValidator.check(value) as? ProxyCheck.Invalid)?.let { messages[it.reason] } },
        normalize = { value ->
            when (val check = ProxyValidator.check(value)) {
                is ProxyCheck.Valid -> check.normalized
                else -> ""
            }
        },
        suggestions = listOf(
            Suggestion(stringResource(R.string.settings_proxy_direct), ""),
            Suggestion("SOCKS5 · 127.0.0.1:1080", "socks5://127.0.0.1:1080"),
            Suggestion("HTTP · 127.0.0.1:8080", "http://127.0.0.1:8080"),
        ),
        onDismiss = onDismiss,
        onConfirm = { value ->
            actions.update { it.copy(proxy = value) }
            onDismiss()
        },
    )
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
