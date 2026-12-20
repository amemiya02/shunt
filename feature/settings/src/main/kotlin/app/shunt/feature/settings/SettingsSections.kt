package app.shunt.feature.settings

import androidx.annotation.ArrayRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.Category
import androidx.compose.material.icons.outlined.CellTower
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.Contrast
import androidx.compose.material.icons.outlined.DarkMode
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Gavel
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Lan
import androidx.compose.material.icons.outlined.Layers
import androidx.compose.material.icons.outlined.LightMode
import androidx.compose.material.icons.outlined.NetworkCheck
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.SdStorage
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material.icons.outlined.TravelExplore
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material.icons.outlined.Wallpaper
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material.icons.outlined.Wifi
import androidx.compose.material.icons.outlined.Hive
import androidx.compose.material.icons.outlined.TipsAndUpdates
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.shunt.model.Format
import app.shunt.model.ShuntSettings
import app.shunt.model.ThemeMode
import app.shunt.ui.LocalShuntColors
import app.shunt.ui.tabular

internal fun LazyListScope.storageSection(
    settings: ShuntSettings,
    status: SystemStatus,
    actions: SettingsActions,
    onEditRoot: () -> Unit,
) {
    val granted = status.allFilesAccess ?: status.legacyStorage ?: false
    item(key = "storage") { SectionHeader(stringResource(R.string.settings_section_storage)) }
    item(key = "storage-access") {
        StatusItem(
            title = stringResource(if (status.allFilesAccess != null) R.string.settings_all_files else R.string.settings_storage_permission),
            summary = stringResource(if (granted) R.string.settings_status_granted else R.string.settings_status_not_granted),
            ok = granted,
            actionLabel = stringResource(if (granted) R.string.settings_action_manage else R.string.settings_action_grant),
            icon = Icons.Outlined.SdStorage,
            onClick = actions::grantStorage,
        )
    }
    item(key = "storage-mode") {
        Footnote(stringResource(if (granted) R.string.settings_storage_mode_shared else R.string.settings_storage_mode_app))
    }
    item(key = "storage-root") {
        ValueItem(
            title = stringResource(R.string.settings_root),
            value = settings.downloadRoot.ifEmpty {
                stringResource(if (granted) R.string.settings_root_default_shared else R.string.settings_root_default_app)
            },
            onClick = onEditRoot,
            icon = Icons.Outlined.Folder,
        )
    }
    item(key = "storage-categorize") {
        SwitchItem(
            title = stringResource(R.string.settings_categorize),
            summary = stringResource(R.string.settings_categorize_summary),
            checked = settings.categorize,
            onCheckedChange = { value -> actions.update { it.copy(categorize = value) } },
            icon = Icons.Outlined.Category,
        )
    }
}

internal fun LazyListScope.transfersSection(
    settings: ShuntSettings,
    actions: SettingsActions,
    onEditDownloadLimit: () -> Unit,
    onEditUploadLimit: () -> Unit,
) {
    item(key = "transfers") { SectionHeader(stringResource(R.string.settings_section_transfers)) }
    item(key = "transfers-concurrent") {
        SliderItem(
            title = stringResource(R.string.settings_max_tasks),
            value = settings.maxConcurrentTasks,
            range = 1..10,
            stateLabel = R.plurals.settings_tasks_value,
            onValueChange = { value -> actions.update { it.copy(maxConcurrentTasks = value) } },
            icon = Icons.Outlined.Layers,
            summary = stringResource(R.string.settings_max_tasks_summary),
        )
    }
    item(key = "transfers-connections") {
        SliderItem(
            title = stringResource(R.string.settings_connections),
            value = settings.defaultConnections,
            range = 1..32,
            stateLabel = R.plurals.settings_connections_value,
            onValueChange = { value -> actions.update { it.copy(defaultConnections = value) } },
            icon = Icons.Outlined.SwapVert,
            summary = stringResource(R.string.settings_connections_summary),
        )
    }
    item(key = "transfers-download-limit") {
        ValueItem(
            title = stringResource(R.string.settings_download_limit),
            value = SpeedLimits.format(settings.maxDownloadKbps) ?: stringResource(R.string.settings_speed_unlimited),
            onClick = onEditDownloadLimit,
            icon = Icons.Outlined.Download,
        )
    }
    item(key = "transfers-upload-limit") {
        ValueItem(
            title = stringResource(R.string.settings_upload_limit),
            value = (SpeedLimits.format(settings.maxUploadKbps) ?: stringResource(R.string.settings_speed_unlimited)) +
                " · " + stringResource(R.string.settings_upload_limit_summary),
            onClick = onEditUploadLimit,
            icon = Icons.Outlined.Upload,
        )
    }
}

internal fun LazyListScope.networkSection(
    settings: ShuntSettings,
    actions: SettingsActions,
    onEditUserAgent: () -> Unit,
    onEditProxy: () -> Unit,
) {
    item(key = "network") { SectionHeader(stringResource(R.string.settings_section_network)) }
    item(key = "network-wifi") {
        SwitchItem(
            title = stringResource(R.string.settings_wifi_only),
            summary = stringResource(R.string.settings_wifi_only_summary),
            checked = settings.wifiOnlyByDefault,
            onCheckedChange = { value -> actions.update { it.copy(wifiOnlyByDefault = value) } },
            icon = Icons.Outlined.Wifi,
        )
    }
    item(key = "network-metered") {
        SwitchItem(
            title = stringResource(R.string.settings_pause_metered),
            summary = stringResource(R.string.settings_pause_metered_summary),
            checked = settings.pauseOnMetered,
            onCheckedChange = { value -> actions.update { it.copy(pauseOnMetered = value) } },
            icon = Icons.Outlined.CellTower,
        )
    }
    item(key = "network-ua") {
        ValueItem(
            title = stringResource(R.string.settings_user_agent),
            value = settings.userAgent.ifEmpty { stringResource(R.string.settings_value_default) },
            onClick = onEditUserAgent,
            icon = Icons.Outlined.Public,
            valueMaxLines = 1,
        )
    }
    item(key = "network-proxy") {
        ValueItem(
            title = stringResource(R.string.settings_proxy),
            value = settings.proxy.ifEmpty { stringResource(R.string.settings_proxy_direct) },
            onClick = onEditProxy,
            icon = Icons.Outlined.Lan,
            valueMaxLines = 1,
        )
    }
}

internal fun LazyListScope.torrentSection(settings: ShuntSettings, actions: SettingsActions) {
    item(key = "torrent") { SectionHeader(stringResource(R.string.settings_section_torrent)) }
    item(key = "torrent-seed") {
        SwitchItem(
            title = stringResource(R.string.settings_seed),
            summary = stringResource(R.string.settings_seed_summary),
            checked = settings.seedAfterDownload,
            onCheckedChange = { value -> actions.update { it.copy(seedAfterDownload = value) } },
            icon = Icons.Outlined.Upload,
        )
    }
    item(key = "torrent-peers") {
        SliderItem(
            title = stringResource(R.string.settings_torrent_connections),
            value = settings.torrentMaxConnections,
            range = 10..500,
            step = 10,
            stateLabel = R.plurals.settings_peers_value,
            onValueChange = { value -> actions.update { it.copy(torrentMaxConnections = value) } },
            icon = Icons.Outlined.Hub,
            summary = stringResource(R.string.settings_torrent_connections_summary),
        )
    }
    item(key = "torrent-dht") {
        SwitchItem(
            title = stringResource(R.string.settings_dht),
            summary = stringResource(R.string.settings_dht_summary),
            checked = settings.torrentDht,
            onCheckedChange = { value -> actions.update { it.copy(torrentDht = value) } },
            icon = Icons.Outlined.Hive,
        )
    }
}

internal fun LazyListScope.appearanceSection(settings: ShuntSettings, status: SystemStatus, actions: SettingsActions) {
    item(key = "appearance") { SectionHeader(stringResource(R.string.settings_section_appearance)) }
    item(key = "appearance-theme") {
        Column(Modifier.fillMaxWidth()) {
            ListItem(leadingContent = { Icon(Icons.Outlined.Palette, contentDescription = null) }) {
                Text(stringResource(R.string.settings_theme))
            }
            val modes = listOf(
                Triple(ThemeMode.SYSTEM, R.string.settings_theme_system, Icons.Outlined.Contrast),
                Triple(ThemeMode.LIGHT, R.string.settings_theme_light, Icons.Outlined.LightMode),
                Triple(ThemeMode.DARK, R.string.settings_theme_dark, Icons.Outlined.DarkMode),
            )
            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(start = 56.dp, end = 16.dp, bottom = 8.dp)) {
                modes.forEachIndexed { index, (mode, label, icon) ->
                    val selected = settings.themeMode == mode
                    SegmentedButton(
                        selected = selected,
                        onClick = { actions.update { it.copy(themeMode = mode) } },
                        shape = SegmentedButtonDefaults.itemShape(index, modes.size),
                        icon = { SegmentedButtonDefaults.Icon(active = selected) { Icon(icon, contentDescription = null, modifier = Modifier.size(SegmentedButtonDefaults.IconSize)) } },
                    ) {
                        Text(stringResource(label), maxLines = 1)
                    }
                }
            }
        }
    }
    if (status.dynamicColorSupported) {
        item(key = "appearance-dynamic") {
            SwitchItem(
                title = stringResource(R.string.settings_dynamic_color),
                summary = stringResource(R.string.settings_dynamic_color_summary),
                checked = settings.dynamicColor,
                onCheckedChange = { value -> actions.update { it.copy(dynamicColor = value) } },
                icon = Icons.Outlined.Wallpaper,
            )
        }
    }
    item(key = "appearance-amoled") {
        SwitchItem(
            title = stringResource(R.string.settings_amoled),
            summary = stringResource(R.string.settings_amoled_summary),
            checked = settings.amoledBlack,
            onCheckedChange = { value -> actions.update { it.copy(amoledBlack = value) } },
            icon = Icons.Outlined.DarkMode,
        )
    }
}

internal fun LazyListScope.backgroundSection(status: SystemStatus, actions: SettingsActions) {
    item(key = "background") { SectionHeader(stringResource(R.string.settings_section_background)) }
    item(key = "background-notifications") {
        StatusItem(
            title = stringResource(R.string.settings_notifications),
            summary = stringResource(if (status.notificationsEnabled) R.string.settings_notifications_on else R.string.settings_notifications_off),
            ok = status.notificationsEnabled,
            actionLabel = stringResource(if (status.notificationsEnabled) R.string.settings_action_manage else R.string.settings_action_allow),
            icon = Icons.Outlined.Notifications,
            onClick = actions::requestNotifications,
        )
    }
    item(key = "background-battery") {
        StatusItem(
            title = stringResource(R.string.settings_battery),
            summary = stringResource(if (status.ignoringBatteryOptimizations) R.string.settings_battery_unrestricted else R.string.settings_battery_optimised),
            ok = status.ignoringBatteryOptimizations,
            actionLabel = stringResource(if (status.ignoringBatteryOptimizations) R.string.settings_action_manage else R.string.settings_action_allow),
            icon = Icons.Outlined.BatteryChargingFull,
            onClick = actions::openBatteryOptimisation,
        )
    }
    item(key = "background-vendor") { KeepAliveCard(status, actions) }
}

internal fun LazyListScope.browserSection(status: SystemStatus, actions: SettingsActions, repositoryUrl: String) {
    item(key = "browser") { SectionHeader(stringResource(R.string.settings_section_browser)) }
    item(key = "browser-howto") {
        NumberedCard(
            title = stringResource(R.string.settings_browser_howto_title),
            steps = stringArrayResource(R.array.settings_browser_howto),
            icon = Icons.Outlined.Share,
        )
    }
    item(key = "browser-bridge") {
        ValueItem(
            title = stringResource(R.string.settings_bridge),
            value = stringResource(R.string.settings_bridge_summary),
            onClick = { actions.openUrl("$repositoryUrl/tree/main/bridge-extension") },
            icon = Icons.Outlined.Extension,
            trailing = { Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = stringResource(R.string.settings_opens_browser)) },
            valueMaxLines = 3,
        )
    }
    item(key = "browser-tile") {
        ValueItem(
            title = stringResource(R.string.settings_tile),
            value = stringResource(R.string.settings_tile_summary),
            onClick = if (status.canRequestTile) actions::addTile else null,
            icon = Icons.Outlined.TipsAndUpdates,
            trailing = if (status.canRequestTile) {
                { Text(stringResource(R.string.settings_action_add), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
            } else {
                null
            },
            valueMaxLines = 3,
        )
    }
    item(key = "browser-sniffer") {
        ValueItem(
            title = stringResource(R.string.settings_sniffer),
            value = stringResource(R.string.settings_sniffer_summary),
            onClick = actions::openSniffer,
            icon = Icons.Outlined.TravelExplore,
            valueMaxLines = 3,
        )
    }
}

internal fun LazyListScope.aboutSection(
    settings: ShuntSettings,
    status: SystemStatus,
    updates: UpdateChecker,
    actions: SettingsActions,
    repositoryUrl: String,
    onOpenLicenses: () -> Unit,
) {
    item(key = "about") { SectionHeader(stringResource(R.string.settings_section_about)) }
    item(key = "about-version") {
        ListItem(
            leadingContent = { Icon(Icons.Outlined.Info, contentDescription = null) },
            supportingContent = {
                Text("${status.versionName} (${status.versionCode})", style = MaterialTheme.typography.bodyMedium.tabular)
            },
        ) {
            Text(stringResource(R.string.settings_version))
        }
    }
    item(key = "about-auto-update") {
        SwitchItem(
            title = stringResource(R.string.settings_auto_update),
            summary = stringResource(R.string.settings_auto_update_summary),
            checked = settings.checkUpdates,
            onCheckedChange = { value -> actions.update { it.copy(checkUpdates = value) } },
            icon = Icons.Outlined.Sync,
        )
    }
    item(key = "about-update") { UpdateRow(updates, actions) }
    item(key = "about-licenses") {
        ValueItem(
            title = stringResource(R.string.settings_licenses),
            value = stringResource(R.string.settings_licenses_summary),
            onClick = onOpenLicenses,
            icon = Icons.Outlined.Gavel,
        )
    }
    item(key = "about-source") {
        ValueItem(
            title = stringResource(R.string.settings_source),
            value = repositoryUrl.removePrefix("https://"),
            onClick = { actions.openUrl(repositoryUrl) },
            icon = Icons.Outlined.Code,
            trailing = { Icon(Icons.AutoMirrored.Outlined.OpenInNew, contentDescription = stringResource(R.string.settings_opens_browser)) },
        )
    }
    item(key = "about-end") { Spacer(Modifier.height(24.dp)) }
}

/** A permission or system state: a check when fine, otherwise the action that fixes it. */
@Composable
private fun StatusItem(title: String, summary: String, ok: Boolean, actionLabel: String, icon: ImageVector, onClick: () -> Unit) {
    val colors = LocalShuntColors.current
    ListItem(
        onClick = onClick,
        leadingContent = { Icon(icon, contentDescription = null) },
        supportingContent = { Text(summary) },
        trailingContent = {
            if (ok) {
                Icon(Icons.Outlined.CheckCircle, contentDescription = stringResource(R.string.settings_status_ok), tint = colors.success)
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Warning, contentDescription = null, tint = colors.warning, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(actionLabel, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                }
            }
        },
    ) {
        Text(title)
    }
}

@Composable
private fun NumberedCard(title: String, steps: Array<String>, icon: ImageVector, footer: @Composable (() -> Unit)? = null) {
    OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Text(title, style = MaterialTheme.typography.titleSmall)
            }
            Spacer(Modifier.height(12.dp))
            steps.forEachIndexed { index, step ->
                Row(Modifier.padding(vertical = 4.dp)) {
                    Text(
                        "${index + 1}",
                        style = MaterialTheme.typography.labelLarge.tabular,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.width(24.dp),
                    )
                    Text(step, style = MaterialTheme.typography.bodyMedium)
                }
            }
            footer?.invoke()
        }
    }
}

@Composable
private fun KeepAliveCard(status: SystemStatus, actions: SettingsActions) {
    val vendor = status.vendor
    NumberedCard(
        title = stringResource(vendorTitle(vendor)),
        steps = stringArrayResource(vendorSteps(vendor)),
        icon = Icons.Outlined.NetworkCheck,
    ) {
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = actions::openAppInfo) { Text(stringResource(R.string.settings_keepalive_app_info)) }
            TextButton(onClick = { actions.openUrl(vendor.guideUrl()) }) { Text(stringResource(R.string.settings_keepalive_more)) }
        }
    }
}

@StringRes
private fun vendorTitle(vendor: Vendor): Int = when (vendor) {
    Vendor.XIAOMI -> R.string.settings_keepalive_xiaomi
    Vendor.OPPO -> R.string.settings_keepalive_oppo
    Vendor.VIVO -> R.string.settings_keepalive_vivo
    Vendor.HUAWEI -> R.string.settings_keepalive_huawei
    Vendor.SAMSUNG -> R.string.settings_keepalive_samsung
    Vendor.OTHER -> R.string.settings_keepalive_other
}

@ArrayRes
private fun vendorSteps(vendor: Vendor): Int = when (vendor) {
    Vendor.XIAOMI -> R.array.settings_keepalive_xiaomi_steps
    Vendor.OPPO -> R.array.settings_keepalive_oppo_steps
    Vendor.VIVO -> R.array.settings_keepalive_vivo_steps
    Vendor.HUAWEI -> R.array.settings_keepalive_huawei_steps
    Vendor.SAMSUNG -> R.array.settings_keepalive_samsung_steps
    Vendor.OTHER -> R.array.settings_keepalive_other_steps
}

@Composable
private fun UpdateRow(updates: UpdateChecker, actions: SettingsActions) {
    when (val state = updates.state) {
        UpdateState.Idle -> ValueItem(
            title = stringResource(R.string.settings_update_check),
            value = stringResource(R.string.settings_update_check_summary),
            onClick = actions::checkForUpdate,
            icon = Icons.Outlined.SystemUpdate,
        )
        UpdateState.Checking -> ListItem(
            leadingContent = { Icon(Icons.Outlined.SystemUpdate, contentDescription = null) },
            trailingContent = { CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.5.dp) },
        ) {
            Text(stringResource(R.string.settings_update_checking))
        }
        UpdateState.UpToDate -> ValueItem(
            title = stringResource(R.string.settings_update_check),
            value = stringResource(R.string.settings_update_latest),
            onClick = actions::checkForUpdate,
            icon = Icons.Outlined.SystemUpdate,
            trailing = { Icon(Icons.Outlined.CheckCircle, contentDescription = null, tint = LocalShuntColors.current.success) },
        )
        is UpdateState.Failed -> ValueItem(
            title = stringResource(if (state.info == null) R.string.settings_update_check_failed else R.string.settings_update_install_failed),
            value = state.message,
            onClick = { if (state.info != null) actions.installUpdate(state.info) else actions.checkForUpdate() },
            icon = Icons.Outlined.Warning,
            trailing = { Text(stringResource(R.string.settings_action_retry), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) },
            valueMaxLines = 3,
        )
        is UpdateState.Available -> UpdateCard(state, actions)
        is UpdateState.Downloading -> UpdateProgressCard(state, updates.progress)
        is UpdateState.HandedToInstaller -> ValueItem(
            title = stringResource(R.string.settings_update_installer, state.info.versionName),
            value = stringResource(R.string.settings_update_installer_summary),
            onClick = { actions.installUpdate(state.info) },
            icon = Icons.Outlined.SystemUpdate,
        )
    }
}

@Composable
private fun UpdateCard(state: UpdateState.Available, actions: SettingsActions) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val info = state.info
    OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text(stringResource(R.string.settings_update_available, info.versionName), style = MaterialTheme.typography.titleMedium)
            if (info.sizeBytes > 0) {
                Text(
                    Format.bytes(info.sizeBytes),
                    style = MaterialTheme.typography.bodyMedium.tabular,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (info.notes.isNotBlank()) {
                Spacer(Modifier.height(12.dp))
                Text(
                    info.notes.trim(),
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = if (expanded) Int.MAX_VALUE else 6,
                    overflow = TextOverflow.Ellipsis,
                )
                TextButton(onClick = { expanded = !expanded }) {
                    Text(stringResource(if (expanded) R.string.settings_update_less else R.string.settings_update_more))
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) {
                OutlinedButton(onClick = { actions.openUrl(info.pageUrl) }) { Text(stringResource(R.string.settings_update_page)) }
                Button(onClick = { actions.installUpdate(info) }) { Text(stringResource(R.string.settings_update_install)) }
            }
        }
    }
}

@Composable
private fun UpdateProgressCard(state: UpdateState.Downloading, progress: Float) {
    OutlinedCard(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    stringResource(R.string.settings_update_downloading, state.info.versionName),
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    "${(progress * 100).toInt()}%",
                    style = MaterialTheme.typography.labelLarge.tabular,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Spacer(Modifier.height(12.dp))
            LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            if (state.info.sizeBytes > 0) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "${Format.bytes((state.info.sizeBytes * progress).toLong())} / ${Format.bytes(state.info.sizeBytes)}",
                    style = MaterialTheme.typography.bodySmall.tabular,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.settings_update_verify_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}
