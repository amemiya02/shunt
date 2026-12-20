package app.shunt.feature.intake

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.shunt.feature.intake.sniffer.SnifferClassifier
import app.shunt.model.Format
import app.shunt.model.ProbeResult
import app.shunt.model.StreamVariant
import app.shunt.model.TaskKind
import app.shunt.ui.tabular
import kotlinx.coroutines.delay

private val SheetPadding = 24.dp

/** One link: probing, failed, or ready for review. [onBack] is set when shown as a batch detail. */
@Composable
internal fun ItemView(
    session: ProbeSession,
    item: ProbeItem,
    onBack: (() -> Unit)?,
    onRemove: (ProbeItem) -> Unit,
    onChangeDirectory: (ProbeItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        if (onBack != null) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = stringResource(R.string.intake_action_back_to_list))
                }
                val index = session.items.indexOf(item) + 1
                Text(
                    stringResource(R.string.intake_batch_position, index, session.items.size),
                    style = MaterialTheme.typography.labelLarge.tabular,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        when (val phase = item.phase) {
            is ProbePhase.Probing -> ProbingView(item, phase, onCancel = { onRemove(item) })
            is ProbePhase.Failed -> FailedView(item, phase, onRetry = { session.retry(item) }, onDiscard = { onRemove(item) })
            is ProbePhase.Ready -> ReadyView(
                session = session,
                item = item,
                result = phase.result,
                onChangeDirectory = { onChangeDirectory(item) },
                submitLabelSuffix = onBack != null,
            )
        }
    }
}

@Composable
internal fun ProbingView(item: ProbeItem, phase: ProbePhase.Probing, onCancel: () -> Unit, modifier: Modifier = Modifier) {
    val host = SnifferClassifier.hostOf(item.intake.request.url)
    Column(modifier = modifier.fillMaxWidth().padding(horizontal = SheetPadding).padding(bottom = SheetPadding)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.5.dp)
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    stringResource(if (item.isMagnet) R.string.intake_probing_magnet else R.string.intake_probing),
                    style = MaterialTheme.typography.titleMedium,
                )
                Text(
                    text = item.fileName.ifBlank { host },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.MiddleEllipsis,
                )
            }
            TextButton(onClick = onCancel) { Text(stringResource(R.string.intake_action_cancel)) }
        }
        if (item.isMagnet) MagnetWait(phase.startedAtMillis)
    }
}

/** Metadata for a magnet comes from peers and can take up to [MAGNET_METADATA_WAIT_SECONDS]. */
@Composable
private fun MagnetWait(startedAtMillis: Long) {
    var now by remember { mutableLongStateOf(android.os.SystemClock.elapsedRealtime()) }
    LaunchedEffect(startedAtMillis) {
        while (true) {
            now = android.os.SystemClock.elapsedRealtime()
            delay(1000)
        }
    }
    val elapsed = ((now - startedAtMillis) / 1000).coerceAtLeast(0)
    val fraction = (elapsed.toFloat() / MAGNET_METADATA_WAIT_SECONDS).coerceIn(0f, 1f)
    Spacer(Modifier.height(20.dp))
    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
    Spacer(Modifier.height(8.dp))
    Row(Modifier.fillMaxWidth()) {
        Text(
            stringResource(
                if (elapsed < MAGNET_METADATA_WAIT_SECONDS) R.string.intake_magnet_wait else R.string.intake_magnet_slow,
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            text = String.format(java.util.Locale.US, "%d:%02d", elapsed / 60, elapsed % 60),
            style = MaterialTheme.typography.labelLarge.tabular,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
internal fun FailedView(
    item: ProbeItem,
    phase: ProbePhase.Failed,
    onRetry: () -> Unit,
    onDiscard: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth().padding(horizontal = SheetPadding).padding(bottom = SheetPadding)) {
        Surface(
            color = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
            shape = RoundedCornerShape(16.dp),
        ) {
            Row(Modifier.fillMaxWidth().padding(16.dp)) {
                Icon(Icons.Outlined.ErrorOutline, contentDescription = null)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(errorTitle(phase.code)), style = MaterialTheme.typography.titleMedium)
                    if (!phase.message.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        Text(phase.message, style = MaterialTheme.typography.bodyMedium)
                    }
                    Spacer(Modifier.height(8.dp))
                    Text(
                        item.intake.request.url,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                    )
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedButton(onClick = onDiscard, modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.intake_action_discard))
            }
            Button(onClick = onRetry, modifier = Modifier.weight(1f)) {
                Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.intake_action_retry))
            }
        }
    }
}

@Composable
internal fun ColumnScope.ReadyView(
    session: ProbeSession,
    item: ProbeItem,
    result: ProbeResult,
    onChangeDirectory: () -> Unit,
    submitLabelSuffix: Boolean,
) {
    val torrent = result.kind == TaskKind.TORRENT
    val streamed = result.kind == TaskKind.HLS || result.kind == TaskKind.DASH
    val tree = item.tree
    val rows = remember(tree, item.expandedFolders) { tree?.let { TorrentTree.flatten(it, item.expandedFolders) }.orEmpty() }

    LazyColumn(
        modifier = Modifier.weight(1f, fill = false),
        contentPadding = PaddingValues(start = SheetPadding, end = SheetPadding, bottom = 8.dp),
    ) {
        item(key = "header") { ReadyHeader(item, result) }
        item(key = "location") {
            Spacer(Modifier.height(12.dp))
            SaveLocationRow(path = session.directoryOf(item), onClick = onChangeDirectory)
        }
        if (streamed && result.variants.size > 1) {
            item(key = "quality-label") { SectionLabel(stringResource(R.string.intake_section_quality)) }
            items(result.variants, key = { "variant-" + it.id }) { variant ->
                VariantRow(variant, selected = variant.id == item.variantId, onSelect = { item.variantId = variant.id })
            }
        }
        if (torrent && tree != null) {
            item(key = "files-label") {
                TorrentFilesHeader(
                    files = result.torrentFiles,
                    selected = item.selectedFiles,
                    onSelectAll = { item.selectedFiles = result.torrentFiles.mapTo(HashSet()) { it.index } },
                    onSelectNone = { item.selectedFiles = emptySet() },
                )
            }
            items(rows, key = { "node-" + it.node.path }) { row ->
                TorrentRowView(
                    row = row,
                    selected = item.selectedFiles,
                    expanded = row.node.path in item.expandedFolders,
                    onToggleSelection = { node ->
                        item.selectedFiles = when (node) {
                            is TorrentNode.Folder -> TorrentTree.toggleFolder(node, item.selectedFiles)
                            is TorrentNode.File -> TorrentTree.toggleFile(node.entry.index, item.selectedFiles)
                        }
                    },
                    onToggleExpanded = { folder ->
                        item.expandedFolders =
                            if (folder.path in item.expandedFolders) item.expandedFolders - folder.path
                            else item.expandedFolders + folder.path
                    },
                )
            }
        }
        item(key = "options-label") { SectionLabel(stringResource(R.string.intake_section_options)) }
        if (!torrent) {
            item(key = "connections") {
                ConnectionsControl(
                    value = item.connections,
                    enabled = result.resumable || streamed,
                    onValueChange = { item.connections = it },
                )
            }
        }
        item(key = "wifi") {
            SwitchRow(
                title = stringResource(R.string.intake_option_wifi_only),
                supporting = stringResource(R.string.intake_option_wifi_only_summary),
                checked = item.wifiOnly,
                onCheckedChange = { item.wifiOnly = it },
            )
        }
        if (torrent) {
            item(key = "sequential") {
                SwitchRow(
                    title = stringResource(R.string.intake_option_sequential),
                    supporting = stringResource(R.string.intake_option_sequential_summary),
                    checked = item.sequential,
                    onCheckedChange = { item.sequential = it },
                )
            }
        }
        if (result.kind == TaskKind.HTTP) {
            item(key = "checksum") {
                Spacer(Modifier.height(8.dp))
                ChecksumField(text = item.checksumText, parsed = item.checksum, onTextChange = { item.checksumText = it })
            }
        }
    }
    val problem = item.problem
    ActionBar(
        primary = stringResource(if (submitLabelSuffix) R.string.intake_action_download_this else R.string.intake_action_download_now),
        secondary = stringResource(R.string.intake_action_add_paused),
        enabled = problem == null && !session.submitting,
        busy = session.submitting,
        message = session.submitError ?: problem?.let { stringResource(problemText(it)) },
        onPrimary = { session.submit(listOf(item), startNow = true) },
        onSecondary = { session.submit(listOf(item), startNow = false) },
    )
}

private fun problemText(problem: ItemProblem): Int = when (problem) {
    ItemProblem.NAME_BLANK -> R.string.intake_problem_name
    ItemProblem.CHECKSUM_INVALID -> R.string.intake_problem_checksum
    ItemProblem.NOTHING_SELECTED -> R.string.intake_problem_nothing_selected
}

@Composable
private fun ReadyHeader(item: ProbeItem, result: ProbeResult) {
    val torrent = result.kind == TaskKind.TORRENT
    val host = SnifferClassifier.hostOf(result.request.url)
    Column(Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            FileTypeTile(fileIcon(item.effectiveFileName, result.kind))
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                if (torrent) {
                    Text(result.fileName, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        stringResource(R.string.intake_kind_torrent),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    CapabilityBadge(resumable = result.resumable)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(if (result.resumable) R.string.intake_badge_resume_ready_summary else R.string.intake_badge_single_stream_summary),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        if (!torrent) {
            Spacer(Modifier.height(16.dp))
            OutlinedTextField(
                value = item.fileName,
                onValueChange = item::editFileName,
                modifier = Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.intake_field_file_name)) },
                singleLine = true,
                isError = item.problem == ItemProblem.NAME_BLANK,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
            )
        }
        Spacer(Modifier.height(16.dp))
        val unknown = stringResource(R.string.intake_value_unknown)
        val cells = when (result.kind) {
            TaskKind.TORRENT -> listOf(
                stringResource(R.string.intake_metric_selected) to Format.bytes(TorrentTree.selectedBytes(result.torrentFiles, item.selectedFiles)),
                stringResource(R.string.intake_metric_total) to if (result.totalBytes >= 0) Format.bytes(result.totalBytes) else unknown,
                stringResource(R.string.intake_metric_files) to "${item.selectedFiles.size} / ${result.torrentFiles.size}",
            )
            TaskKind.HLS, TaskKind.DASH -> listOf(
                stringResource(R.string.intake_metric_size) to if (result.totalBytes >= 0) Format.bytes(result.totalBytes) else unknown,
                stringResource(R.string.intake_metric_format) to result.kind.name,
                stringResource(R.string.intake_metric_source) to host,
            )
            TaskKind.HTTP -> listOf(
                stringResource(R.string.intake_metric_size) to if (result.totalBytes >= 0) Format.bytes(result.totalBytes) else unknown,
                stringResource(R.string.intake_metric_type) to typeLabel(item.effectiveFileName).ifEmpty {
                    result.mimeType?.substringAfter('/')?.substringBefore(';')?.uppercase() ?: "—"
                },
                stringResource(R.string.intake_metric_source) to host,
            )
        }
        TelemetryStrip(cells)
    }
}

@Composable
private fun SaveLocationRow(path: String, onClick: () -> Unit) {
    val changeLabel = stringResource(R.string.intake_action_change)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClickLabel = changeLabel, onClick = onClick)
            .heightIn(min = 56.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.intake_field_save_to),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(path, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
        }
        Spacer(Modifier.width(12.dp))
        Text(changeLabel, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
    }
}

@Composable
private fun VariantRow(variant: StreamVariant, selected: Boolean, onSelect: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect)
            .heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(variant.label, style = MaterialTheme.typography.bodyLarge)
            val resolution = resolutionLabel(variant.width, variant.height)
            if (resolution.isNotEmpty()) {
                Text(
                    resolution,
                    style = MaterialTheme.typography.bodySmall.tabular,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Text(
            bitrateLabel(variant.bandwidth),
            style = MaterialTheme.typography.labelLarge.tabular,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun ConnectionsControl(value: Int, enabled: Boolean, onValueChange: (Int) -> Unit) {
    val label = stringResource(R.string.intake_option_connections)
    val state = pluralStringResource(R.plurals.intake_connections_value, value, value)
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
            Text(
                text = if (enabled) value.toString() else "1",
                style = MaterialTheme.typography.titleMedium.tabular,
                color = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        IntSlider(
            value = if (enabled) value else MIN_CONNECTIONS,
            range = MIN_CONNECTIONS..MAX_CONNECTIONS,
            onValueChange = onValueChange,
            enabled = enabled,
            modifier = Modifier.semantics {
                contentDescription = label
                stateDescription = state
            },
        )
        Text(
            stringResource(if (enabled) R.string.intake_option_connections_summary else R.string.intake_option_connections_single),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
    }
}

@Composable
internal fun SwitchRow(title: String, supporting: String?, checked: Boolean, onCheckedChange: (Boolean) -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .toggleable(value = checked, role = Role.Switch, onValueChange = onCheckedChange)
            .heightIn(min = 56.dp)
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            if (supporting != null) {
                Text(supporting, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.width(16.dp))
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun ChecksumField(text: String, parsed: ChecksumInput, onTextChange: (String) -> Unit) {
    OutlinedTextField(
        value = text,
        onValueChange = onTextChange,
        modifier = Modifier.fillMaxWidth(),
        label = { Text(stringResource(R.string.intake_field_checksum)) },
        placeholder = { Text("sha256:… / md5:…") },
        singleLine = true,
        isError = parsed is ChecksumInput.Invalid,
        textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, imeAction = ImeAction.Done, autoCorrectEnabled = false),
        supportingText = {
            Text(
                when (parsed) {
                    ChecksumInput.Empty -> stringResource(R.string.intake_checksum_hint)
                    is ChecksumInput.Valid -> stringResource(R.string.intake_checksum_detected, parsed.algorithm.label)
                    is ChecksumInput.Invalid -> stringResource(
                        when (parsed.reason) {
                            ChecksumInput.Reason.NOT_HEX -> R.string.intake_checksum_not_hex
                            ChecksumInput.Reason.WRONG_LENGTH -> R.string.intake_checksum_length
                            ChecksumInput.Reason.UNSUPPORTED_ALGORITHM -> R.string.intake_checksum_algorithm
                        },
                    )
                },
            )
        },
    )
}

/** Pinned under the scrolling content so the primary action is always reachable. */
@Composable
internal fun ActionBar(
    primary: String,
    secondary: String,
    enabled: Boolean,
    busy: Boolean,
    message: String?,
    onPrimary: () -> Unit,
    onSecondary: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier.fillMaxWidth()) {
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        if (message != null) {
            Text(
                message,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(start = SheetPadding, end = SheetPadding, top = 12.dp),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = SheetPadding, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            OutlinedButton(onClick = onSecondary, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                Text(secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Button(onClick = onPrimary, enabled = enabled, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) {
                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = LocalContentColor.current,
                    )
                } else {
                    Text(primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
    }
}
