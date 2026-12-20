package app.shunt.feature.intake

import android.content.ClipData
import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentPaste
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.shunt.model.IntakeRequest
import app.shunt.model.IntakeSource
import app.shunt.model.Links
import app.shunt.model.RequestContext
import app.shunt.model.Shunt
import kotlinx.coroutines.launch

/**
 * Smart Probe: the new-download bottom sheet. Each request is probed; the user reviews name, folder,
 * connections and the like, then submits. `initial == null` (or empty) opens an empty sheet with a link field.
 */
@Composable
fun SmartProbeSheet(initial: List<IntakeRequest>?, onDismiss: () -> Unit) {
    SmartProbeSheet(initial = initial, onDismiss = onDismiss, onSubmitted = {})
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SmartProbeSheet(initial: List<IntakeRequest>?, onDismiss: () -> Unit, onSubmitted: (Int) -> Unit) {
    val appContext = LocalContext.current.applicationContext
    val requests = initial.orEmpty()
    val session = retain(requests) {
        val controller = Shunt.controller
        ProbeSession(
            controller = controller,
            defaults = Shunt.settings.settings.value,
            directoryResolver = controller::directoryFor,
            prepare = TorrentImporter(appContext)::prepare,
        )
    }
    LaunchedEffect(session) { session.startOnce(requests) }

    val sheetState = rememberBottomSheetState(
        initialValue = SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        confirmValueChange = { it != SheetValue.Hidden || !session.submitting },
    )
    val scope = rememberCoroutineScope()
    val currentOnDismiss by rememberUpdatedState(onDismiss)
    val currentOnSubmitted by rememberUpdatedState(onSubmitted)
    val close: () -> Unit = {
        scope.launch { sheetState.hide() }.invokeOnCompletion { currentOnDismiss() }
    }

    LaunchedEffect(session.submittedCount) {
        val count = session.submittedCount ?: return@LaunchedEffect
        currentOnSubmitted(count)
        sheetState.hide()
        currentOnDismiss()
    }

    var entryText by rememberSaveable { mutableStateOf("") }
    var directoryFor by remember { mutableStateOf<ProbeItem?>(null) }

    val torrentPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) session.add(listOf(IntakeRequest(RequestContext(uri.toString()), source = IntakeSource.MANUAL)))
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState) {
        ProbeSheetContent(
            session = session,
            entryText = entryText,
            onEntryTextChange = { entryText = it },
            onSubmitLinks = { links ->
                session.add(links.map { IntakeRequest(RequestContext(it), source = IntakeSource.MANUAL) })
            },
            onPickTorrent = { torrentPicker.launch(arrayOf("application/x-bittorrent", "application/octet-stream")) },
            onRemove = { item ->
                session.remove(item)
                if (session.items.isEmpty() && !session.startedEmpty) close()
            },
            onChangeDirectory = { directoryFor = it },
        )
    }

    directoryFor?.let { item ->
        DirectoryDialog(
            current = session.directoryOf(item),
            defaultPath = Shunt.controller.directoryFor(item.effectiveFileName),
            onDismiss = { directoryFor = null },
            onConfirm = { path ->
                item.directoryOverride = path
                directoryFor = null
            },
        )
    }
}

private enum class SheetMode { ENTRY, SINGLE, DETAIL, BATCH }

@Composable
internal fun ProbeSheetContent(
    session: ProbeSession,
    entryText: String,
    onEntryTextChange: (String) -> Unit,
    onSubmitLinks: (List<String>) -> Unit,
    onPickTorrent: () -> Unit,
    onRemove: (ProbeItem) -> Unit,
    onChangeDirectory: (ProbeItem) -> Unit,
    modifier: Modifier = Modifier,
) {
    val items = session.items
    val focused = session.focused
    val mode = when {
        items.isEmpty() -> SheetMode.ENTRY
        items.size == 1 -> SheetMode.SINGLE
        focused != null -> SheetMode.DETAIL
        else -> SheetMode.BATCH
    }
    AnimatedContent(
        targetState = mode,
        transitionSpec = { fadeIn() togetherWith fadeOut() },
        modifier = modifier.fillMaxWidth(),
        label = "probe-sheet-mode",
    ) { target ->
        when (target) {
            SheetMode.ENTRY -> EntryView(
                text = entryText,
                onTextChange = onEntryTextChange,
                onSubmit = onSubmitLinks,
                onPickTorrent = onPickTorrent,
            )
            SheetMode.SINGLE -> items.firstOrNull()?.let { item ->
                ItemView(session, item, onBack = null, onRemove = onRemove, onChangeDirectory = onChangeDirectory)
            }
            SheetMode.DETAIL -> (session.focused ?: items.firstOrNull())?.let { item ->
                ItemView(
                    session, item,
                    onBack = { session.focusedKey = null },
                    onRemove = onRemove,
                    onChangeDirectory = onChangeDirectory,
                )
            }
            SheetMode.BATCH -> BatchView(session, onRemove = onRemove)
        }
    }
}

@Composable
internal fun EntryView(
    text: String,
    onTextChange: (String) -> Unit,
    onSubmit: (List<String>) -> Unit,
    onPickTorrent: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    val links = remember(text) { Links.extract(text) }
    Column(modifier = modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(bottom = 24.dp)) {
        Text(stringResource(R.string.intake_entry_title), style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(4.dp))
        Text(
            stringResource(R.string.intake_entry_subtitle),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(20.dp))
        OutlinedTextField(
            value = text,
            onValueChange = onTextChange,
            modifier = Modifier.fillMaxWidth(),
            label = { Text(stringResource(R.string.intake_entry_field)) },
            placeholder = { Text(stringResource(R.string.intake_entry_placeholder)) },
            minLines = 3,
            maxLines = 8,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            trailingIcon = {
                IconButton(onClick = {
                    scope.launch {
                        val pasted = clipboard.getClipEntry()?.clipData?.text(context).orEmpty()
                        if (pasted.isNotBlank()) onTextChange(if (text.isBlank()) pasted else text.trimEnd() + "\n" + pasted)
                    }
                }) {
                    Icon(Icons.Outlined.ContentPaste, contentDescription = stringResource(R.string.intake_action_paste))
                }
            },
            supportingText = {
                Text(
                    if (links.isEmpty()) stringResource(R.string.intake_entry_hint)
                    else pluralStringResource(R.plurals.intake_entry_found, links.size, links.size),
                )
            },
        )
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = onPickTorrent) {
                Icon(Icons.Outlined.FileOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.intake_action_open_torrent))
            }
            Spacer(Modifier.weight(1f))
            Button(onClick = { onSubmit(links) }, enabled = links.isNotEmpty()) {
                Text(stringResource(R.string.intake_action_continue))
            }
        }
    }
}

private fun ClipData.text(context: Context): String = buildString {
    for (i in 0 until itemCount) {
        val item = getItemAt(i).coerceToText(context)?.toString().orEmpty()
        if (item.isNotBlank()) {
            if (isNotEmpty()) append('\n')
            append(item)
        }
    }
}
