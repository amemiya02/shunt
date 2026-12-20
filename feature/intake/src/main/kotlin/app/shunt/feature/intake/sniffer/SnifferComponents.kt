package app.shunt.feature.intake.sniffer

import android.content.ClipData
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.InsertDriveFile
import androidx.compose.material.icons.outlined.Android
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.Autorenew
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Hub
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.Stream
import androidx.compose.material.icons.outlined.VideoFile
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.shunt.feature.intake.FileTypeTile
import app.shunt.feature.intake.R
import app.shunt.model.DownloadTask
import app.shunt.model.Format
import app.shunt.model.Links
import app.shunt.ui.tabular
import kotlinx.coroutines.launch

@Composable
internal fun AddressBar(
    currentUrl: String,
    loading: Boolean,
    autoFocus: Boolean,
    onSubmit: (AddressInput) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val field = rememberTextFieldState(currentUrl)
    var focused by remember { mutableStateOf(false) }
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val addressLabel = stringResource(R.string.intake_sniffer_address)

    LaunchedEffect(currentUrl, focused) {
        if (!focused && field.text.toString() != currentUrl) field.setTextAndPlaceCursorAtEnd(currentUrl)
    }
    LaunchedEffect(Unit) {
        if (autoFocus) focusRequester.requestFocus()
    }

    Surface(color = MaterialTheme.colorScheme.surface, modifier = modifier) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .windowInsetsPadding(TopAppBarDefaults.windowInsets)
                .height(64.dp)
                .padding(start = 4.dp, end = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = onClose) {
                Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.intake_sniffer_close))
            }
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(48.dp)
                    .clip(RoundedCornerShape(24.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                    .padding(start = 16.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    if (currentUrl.startsWith("https://", ignoreCase = true) && !focused) Icons.Outlined.Lock else Icons.Outlined.Public,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                    if (field.text.isEmpty()) {
                        Text(
                            stringResource(R.string.intake_sniffer_address_hint),
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                    BasicTextField(
                        state = field,
                        lineLimits = TextFieldLineLimits.SingleLine,
                        textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                        cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                        keyboardOptions = KeyboardOptions(
                            keyboardType = KeyboardType.Uri,
                            imeAction = ImeAction.Go,
                            autoCorrectEnabled = false,
                        ),
                        onKeyboardAction = {
                            SnifferUrls.parse(field.text.toString())?.let(onSubmit)
                            focusManager.clearFocus()
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .focusRequester(focusRequester)
                            .onFocusChanged { state ->
                                if (state.isFocused && !focused) field.edit { selection = TextRange(0, length) }
                                focused = state.isFocused
                            }
                            .semantics { contentDescription = addressLabel },
                    )
                }
                if (focused && field.text.isNotEmpty()) {
                    IconButton(onClick = { field.clearText() }) {
                        Icon(Icons.Outlined.Cancel, contentDescription = stringResource(R.string.intake_sniffer_clear_address), modifier = Modifier.size(20.dp))
                    }
                } else if (loading) {
                    CircularProgressIndicator(modifier = Modifier.padding(12.dp).size(18.dp), strokeWidth = 2.dp)
                }
            }
        }
    }
}

@Composable
internal fun RefreshBanner(task: DownloadTask?, expanded: Boolean, onToggle: () -> Unit, onPaste: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Autorenew, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(16.dp))
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.intake_refresh_title), style = MaterialTheme.typography.titleSmall)
                    Text(
                        task?.fileName ?: stringResource(R.string.intake_refresh_missing_task),
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (task == null) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.MiddleEllipsis,
                    )
                }
                IconButton(onClick = onToggle) {
                    Icon(
                        if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = stringResource(if (expanded) R.string.intake_refresh_hide_help else R.string.intake_refresh_show_help),
                    )
                }
            }
            AnimatedVisibility(visible = expanded && task != null) {
                Column(Modifier.padding(start = 40.dp, end = 12.dp)) {
                    Spacer(Modifier.height(4.dp))
                    Text(stringResource(R.string.intake_refresh_instructions), style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(6.dp))
                    Text(
                        stringResource(R.string.intake_refresh_webview_limits),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(onClick = onPaste, modifier = Modifier.padding(top = 4.dp)) {
                        Icon(Icons.Outlined.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.intake_refresh_paste))
                    }
                }
            }
        }
    }
}

@Composable
internal fun RefreshCandidateCard(
    candidate: SniffedResource?,
    busy: Boolean,
    result: RefreshResult?,
    onUse: (SniffedResource) -> Unit,
    onReject: (SniffedResource) -> Unit,
    onDismissResult: () -> Unit,
    modifier: Modifier = Modifier,
) {
    when {
        result is RefreshResult.Mismatch || result is RefreshResult.Failed -> ElevatedCard(
            modifier = modifier.fillMaxWidth(),
            colors = CardDefaults.elevatedCardColors(
                containerColor = MaterialTheme.colorScheme.errorContainer,
                contentColor = MaterialTheme.colorScheme.onErrorContainer,
            ),
        ) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    stringResource(if (result is RefreshResult.Mismatch) R.string.intake_refresh_mismatch else R.string.intake_refresh_failed),
                    style = MaterialTheme.typography.titleSmall,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    when (result) {
                        is RefreshResult.Mismatch -> result.reason
                        is RefreshResult.Failed -> result.message
                    },
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(4.dp))
                Text(stringResource(R.string.intake_refresh_keep_going), style = MaterialTheme.typography.bodySmall)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = onDismissResult) { Text(stringResource(R.string.intake_action_ok)) }
                }
            }
        }
        candidate != null -> ElevatedCard(modifier = modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    FileTypeTile(kindIcon(candidate.kind))
                    Spacer(Modifier.width(16.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.intake_refresh_candidate),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(candidate.fileName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                        Text(
                            captureDetails(candidate),
                            style = MaterialTheme.typography.bodySmall.tabular,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End, verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { onReject(candidate) }, enabled = !busy) { Text(stringResource(R.string.intake_refresh_not_this)) }
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = { onUse(candidate) }, enabled = !busy) {
                        if (busy) {
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = LocalContentColor.current)
                        } else {
                            Text(stringResource(R.string.intake_refresh_use))
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CapturesSheet(
    captures: List<SniffedResource>,
    refreshMode: Boolean,
    onSelect: (SniffedResource) -> Unit,
    onClear: () -> Unit,
    onDismiss: () -> Unit,
) {
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden)) {
        Row(Modifier.fillMaxWidth().padding(start = 24.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.intake_sniffer_found_title), style = MaterialTheme.typography.titleLarge)
                Text(
                    pluralStringResource(R.plurals.intake_sniffer_found, captures.size, captures.size),
                    style = MaterialTheme.typography.bodyMedium.tabular,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            TextButton(onClick = onClear, enabled = captures.isNotEmpty()) { Text(stringResource(R.string.intake_sniffer_clear)) }
        }
        Spacer(Modifier.height(8.dp))
        val useLabel = stringResource(R.string.intake_refresh_use)
        LazyColumn(Modifier.fillMaxWidth()) {
            items(captures, key = { it.id }) { capture ->
                ListItem(
                    onClick = { onSelect(capture) },
                    supportingContent = {
                        Text(captureDetails(capture), style = MaterialTheme.typography.bodySmall.tabular, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    },
                    leadingContent = { FileTypeTile(kindIcon(capture.kind)) },
                    trailingContent = if (refreshMode) {
                        { Text(useLabel, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary) }
                    } else {
                        null
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                ) {
                    Text(capture.fileName, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
internal fun PasteLinkDialog(onDismiss: () -> Unit, onSubmit: (String) -> Unit) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var text by rememberSaveable { mutableStateOf("") }
    val link = remember(text) { Links.extract(text).firstOrNull() }
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.ContentPaste, contentDescription = null) },
        title = { Text(stringResource(R.string.intake_refresh_paste_title)) },
        text = {
            Column {
                Text(stringResource(R.string.intake_refresh_paste_body), style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(16.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.intake_refresh_paste_field)) },
                    singleLine = true,
                    isError = text.isNotBlank() && link == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                    trailingIcon = {
                        IconButton(onClick = {
                            scope.launch {
                                val clip: ClipData? = clipboard.getClipEntry()?.clipData
                                val pasted = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString()
                                if (!pasted.isNullOrBlank()) text = pasted
                            }
                        }) {
                            Icon(Icons.Outlined.ContentPaste, contentDescription = stringResource(R.string.intake_action_paste))
                        }
                    },
                    supportingText = if (text.isNotBlank() && link == null) {
                        { Text(stringResource(R.string.intake_refresh_paste_invalid)) }
                    } else {
                        null
                    },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { link?.let(onSubmit) }, enabled = link != null) { Text(stringResource(R.string.intake_refresh_use)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.intake_action_cancel)) }
        },
    )
}

internal fun kindIcon(kind: ResourceKind): ImageVector = when (kind) {
    ResourceKind.VIDEO -> Icons.Outlined.VideoFile
    ResourceKind.AUDIO -> Icons.Outlined.AudioFile
    ResourceKind.HLS, ResourceKind.DASH -> Icons.Outlined.Stream
    ResourceKind.ARCHIVE -> Icons.Outlined.FolderZip
    ResourceKind.APP -> Icons.Outlined.Android
    ResourceKind.DOCUMENT -> Icons.Outlined.Description
    ResourceKind.TORRENT -> Icons.Outlined.Hub
    ResourceKind.FILE -> Icons.AutoMirrored.Outlined.InsertDriveFile
}

@StringRes
private fun kindLabel(kind: ResourceKind): Int = when (kind) {
    ResourceKind.VIDEO -> R.string.intake_kind_video
    ResourceKind.AUDIO -> R.string.intake_kind_audio
    ResourceKind.HLS -> R.string.intake_kind_hls
    ResourceKind.DASH -> R.string.intake_kind_dash
    ResourceKind.ARCHIVE -> R.string.intake_kind_archive
    ResourceKind.APP -> R.string.intake_kind_app
    ResourceKind.DOCUMENT -> R.string.intake_kind_document
    ResourceKind.TORRENT -> R.string.intake_kind_torrent
    ResourceKind.FILE -> R.string.intake_kind_file
}

@Composable
private fun captureDetails(capture: SniffedResource): String = buildList {
    add(stringResource(kindLabel(capture.kind)))
    add(capture.host)
    if (capture.contentLength > 0) add(Format.bytes(capture.contentLength))
}.joinToString(" · ")
