package app.shunt.feature.intake

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.shunt.model.Format
import app.shunt.model.TaskKind
import app.shunt.ui.LocalShuntColors
import app.shunt.ui.tabular

@Composable
internal fun BatchView(session: ProbeSession, onRemove: (ProbeItem) -> Unit, modifier: Modifier = Modifier) {
    val items = session.items
    val ready = items.filter { it.phase is ProbePhase.Ready }
    val probing = items.count { it.phase is ProbePhase.Probing }
    val failed = items.count { it.phase is ProbePhase.Failed }
    Column(modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 24.dp)) {
            Text(
                pluralStringResource(R.plurals.intake_batch_title, items.size, items.size),
                style = MaterialTheme.typography.headlineSmall,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                stringResource(R.string.intake_batch_summary, ready.size, probing, failed),
                style = MaterialTheme.typography.bodyMedium.tabular,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.height(8.dp))
        LazyColumn(
            modifier = Modifier.weight(1f, fill = false),
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        ) {
            items(items, key = { it.key }) { item ->
                BatchRow(
                    item = item,
                    onOpen = { session.focusedKey = item.key },
                    onRetry = { session.retry(item) },
                    onRemove = { onRemove(item) },
                )
            }
            item(key = "wifi") {
                SwitchRow(
                    title = stringResource(R.string.intake_option_wifi_only_all),
                    supporting = stringResource(R.string.intake_option_wifi_only_summary),
                    checked = items.isNotEmpty() && items.all { it.wifiOnly },
                    onCheckedChange = session::setWifiOnlyForAll,
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
        }
        val blocked = ready.firstOrNull { it.problem != null }
        val message = session.submitError
            ?: if (failed > 0 && probing == 0) pluralStringResource(R.plurals.intake_batch_failed_skipped, failed, failed) else null
        ActionBar(
            primary = if (probing > 0) stringResource(R.string.intake_batch_waiting, probing)
            else pluralStringResource(R.plurals.intake_action_download_all, ready.size, ready.size),
            secondary = stringResource(R.string.intake_action_add_all_paused),
            enabled = probing == 0 && ready.isNotEmpty() && !session.submitting,
            busy = session.submitting,
            message = message,
            onPrimary = { if (blocked != null) session.focusedKey = blocked.key else session.submit(ready, startNow = true) },
            onSecondary = { if (blocked != null) session.focusedKey = blocked.key else session.submit(ready, startNow = false) },
        )
    }
}

@Composable
private fun BatchRow(item: ProbeItem, onOpen: () -> Unit, onRetry: () -> Unit, onRemove: () -> Unit) {
    val phase = item.phase
    val result = item.result
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(enabled = phase is ProbePhase.Ready, onClickLabel = stringResource(R.string.intake_action_review), onClick = onOpen)
            .heightIn(min = 64.dp)
            .padding(start = 12.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
            when (phase) {
                is ProbePhase.Probing -> CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.5.dp)
                else -> FileTypeTile(fileIcon(item.effectiveFileName, result?.kind))
            }
        }
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                item.effectiveFileName,
                style = MaterialTheme.typography.bodyLarge,
                maxLines = 1,
                overflow = TextOverflow.MiddleEllipsis,
            )
            when (phase) {
                is ProbePhase.Probing -> Text(
                    stringResource(if (item.isMagnet) R.string.intake_probing_magnet else R.string.intake_probing),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                is ProbePhase.Failed -> Text(
                    stringResource(errorTitle(phase.code)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                is ProbePhase.Ready -> {
                    val r = phase.result
                    val size = if (r.totalBytes >= 0) Format.bytes(r.totalBytes) else stringResource(R.string.intake_value_unknown)
                    val capability = when {
                        r.kind == TaskKind.TORRENT -> stringResource(R.string.intake_kind_torrent)
                        r.resumable -> stringResource(R.string.intake_badge_resume_ready)
                        else -> stringResource(R.string.intake_badge_single_stream)
                    }
                    val colors = LocalShuntColors.current
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            size,
                            style = MaterialTheme.typography.bodySmall.tabular,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(" · ", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Text(
                            capability,
                            style = MaterialTheme.typography.bodySmall,
                            color = when {
                                r.kind == TaskKind.TORRENT -> MaterialTheme.colorScheme.onSurfaceVariant
                                r.resumable -> colors.success
                                else -> colors.warning
                            },
                        )
                    }
                }
            }
        }
        if (phase is ProbePhase.Failed) {
            IconButton(onClick = onRetry) {
                Icon(Icons.Outlined.Refresh, contentDescription = stringResource(R.string.intake_action_retry))
            }
        }
        IconButton(onClick = onRemove) {
            Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.intake_action_remove_item, item.effectiveFileName))
        }
    }
}
