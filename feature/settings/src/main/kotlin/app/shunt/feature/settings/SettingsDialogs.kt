package app.shunt.feature.settings

import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.shunt.ui.tabular

/** One labelled quick value offered under a text field. */
internal data class Suggestion(val label: String, val value: String)

/**
 * Edits a single text setting. [validate] returns an error message or null; [normalize] turns accepted input
 * into the stored form.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun TextSettingDialog(
    title: String,
    initial: String,
    label: String,
    supporting: String?,
    validate: (String) -> String?,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    normalize: (String) -> String = { it.trim() },
    suggestions: List<Suggestion> = emptyList(),
    placeholder: String? = null,
    monospace: Boolean = false,
    keyboardType: KeyboardType = KeyboardType.Text,
) {
    var text by rememberSaveable { mutableStateOf(initial) }
    val error = validate(text)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text(label) },
                    placeholder = placeholder?.let { { Text(it) } },
                    isError = error != null,
                    singleLine = !monospace,
                    maxLines = if (monospace) 4 else 1,
                    textStyle = if (monospace) MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace) else MaterialTheme.typography.bodyLarge,
                    keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = ImeAction.Done, autoCorrectEnabled = false),
                    supportingText = (error ?: supporting)?.let { { Text(it) } },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (suggestions.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        suggestions.forEach { suggestion ->
                            AssistChip(onClick = { text = suggestion.value }, label = { Text(suggestion.label) })
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(normalize(text)) }, enabled = error == null) {
                Text(stringResource(R.string.settings_action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_action_cancel)) }
        },
    )
}

@Composable
internal fun SpeedLimitDialog(title: String, currentKbps: Int, onDismiss: () -> Unit, onConfirm: (Int) -> Unit) {
    val isPreset = currentKbps in SpeedLimits.presets
    var selected by rememberSaveable { mutableIntStateOf(if (isPreset) currentKbps else CUSTOM) }
    var custom by rememberSaveable { mutableStateOf(if (isPreset) "" else currentKbps.toString()) }
    val customValue = SpeedLimits.parseCustom(custom)
    val unlimited = stringResource(R.string.settings_speed_unlimited)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(Modifier.selectableGroup().verticalScroll(rememberScrollState())) {
                SpeedLimits.presets.forEach { kbps ->
                    ChoiceRow(
                        label = SpeedLimits.format(kbps) ?: unlimited,
                        selected = selected == kbps,
                        onSelect = { selected = kbps },
                    )
                }
                ChoiceRow(
                    label = stringResource(R.string.settings_speed_custom),
                    selected = selected == CUSTOM,
                    onSelect = { selected = CUSTOM },
                )
                if (selected == CUSTOM) {
                    OutlinedTextField(
                        value = custom,
                        onValueChange = { value -> custom = value.filter(Char::isDigit).take(8) },
                        label = { Text(stringResource(R.string.settings_speed_custom_field)) },
                        suffix = { Text("KB/s") },
                        singleLine = true,
                        isError = custom.isNotEmpty() && customValue == null,
                        supportingText = { Text(customValue?.let { SpeedLimits.format(it) } ?: stringResource(R.string.settings_speed_custom_hint)) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                        textStyle = MaterialTheme.typography.bodyLarge.tabular,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = { onConfirm(if (selected == CUSTOM) customValue ?: 0 else selected) },
                enabled = selected != CUSTOM || customValue != null,
            ) { Text(stringResource(R.string.settings_action_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_action_cancel)) }
        },
    )
}

private const val CUSTOM = -1

@Composable
private fun ChoiceRow(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onSelect),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(16.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge.tabular)
    }
}

/** Download root: quick choices, the system folder picker, or a typed path. Empty means the default. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DownloadRootDialog(current: String, appFolder: String?, onDismiss: () -> Unit, onConfirm: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(current) }
    var pickerFailed by rememberSaveable { mutableStateOf(false) }
    @Suppress("DEPRECATION")
    val primary = remember { Environment.getExternalStorageDirectory().absolutePath }
    val issue = if (text.isBlank()) null else StoragePaths.issueOf(text)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            val path = if (uri.authority == StoragePaths.EXTERNAL_STORAGE_AUTHORITY) {
                runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull()?.let { StoragePaths.documentIdToPath(it, primary) }
            } else {
                null
            }
            pickerFailed = path == null
            if (path != null) text = path
        }
    }
    val choices = buildList {
        add(Suggestion(stringResource(R.string.settings_root_choice_default), ""))
        add(Suggestion("Download/Shunt", "$primary/${Environment.DIRECTORY_DOWNLOADS}/Shunt"))
        add(Suggestion("Download", "$primary/${Environment.DIRECTORY_DOWNLOADS}"))
        if (appFolder != null) add(Suggestion(stringResource(R.string.settings_root_choice_app), appFolder))
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_root_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        pickerFailed = false
                    },
                    label = { Text(stringResource(R.string.settings_root_field)) },
                    placeholder = { Text(stringResource(R.string.settings_root_choice_default)) },
                    singleLine = true,
                    isError = issue != null || pickerFailed,
                    supportingText = {
                        Text(
                            when {
                                pickerFailed -> stringResource(R.string.settings_root_picker_unsupported)
                                issue != null -> stringResource(pathIssueText(issue))
                                text.isBlank() -> stringResource(R.string.settings_root_default_hint)
                                else -> stringResource(R.string.settings_root_custom_hint)
                            },
                        )
                    },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done, autoCorrectEnabled = false),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    choices.forEach { choice ->
                        AssistChip(
                            onClick = {
                                text = choice.value
                                pickerFailed = false
                            },
                            label = { Text(choice.label) },
                        )
                    }
                    AssistChip(onClick = { picker.launch(null) }, label = { Text(stringResource(R.string.settings_root_browse)) })
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(if (text.isBlank()) "" else StoragePaths.normalize(text)) }, enabled = issue == null) {
                Text(stringResource(R.string.settings_action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_action_cancel)) }
        },
    )
}

internal fun pathIssueText(issue: PathIssue): Int = when (issue) {
    PathIssue.EMPTY -> R.string.settings_path_empty
    PathIssue.NOT_ABSOLUTE -> R.string.settings_path_not_absolute
    PathIssue.INVALID_CHARACTERS -> R.string.settings_path_invalid
    PathIssue.SYSTEM_DIRECTORY -> R.string.settings_path_system
}

private data class License(val component: String, val license: String)

private val licenses = listOf(
    License("Shunt", "GPL-3.0"),
    License("AndroidX, Jetpack Compose, Material Icons", "Apache-2.0"),
    License("Kotlin, kotlinx.coroutines, kotlinx.serialization", "Apache-2.0"),
    License("libtorrent4j", "MIT"),
    License("libtorrent", "BSD-3-Clause"),
    License("JNA", "Apache-2.0 / LGPL-2.1"),
    License("UniFFI", "MPL-2.0"),
    License("tokio, reqwest, serde, url, roxmltree, RustCrypto", "MIT / Apache-2.0"),
    License("rustls", "Apache-2.0 / ISC / MIT"),
    License("ring", "Apache-2.0 AND ISC"),
    License("webpki-root-certs", "CDLA-Permissive-2.0"),
)

@Composable
internal fun LicensesDialog(onDismiss: () -> Unit, onOpenSource: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_licenses_title)) },
        text = {
            LazyColumn {
                item {
                    Text(
                        stringResource(R.string.settings_licenses_body),
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.padding(bottom = 12.dp),
                    )
                }
                items(licenses) { entry ->
                    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        Text(entry.component, style = MaterialTheme.typography.bodyLarge)
                        Text(entry.license, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onOpenSource) { Text(stringResource(R.string.settings_licenses_full)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.settings_action_close)) }
        },
    )
}
