package app.shunt.feature.intake

import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Restore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.shunt.ui.LocalShuntColors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

internal enum class FolderStatus { WRITABLE, WILL_CREATE, NOT_WRITABLE }

/** Lets the user type a folder path, pick one with the system picker, or go back to the default. */
@Composable
internal fun DirectoryDialog(current: String, defaultPath: String, onDismiss: () -> Unit, onConfirm: (String?) -> Unit) {
    var text by rememberSaveable { mutableStateOf(current) }
    var pickerFailed by rememberSaveable { mutableStateOf(false) }
    var status by rememberSaveable { mutableStateOf<FolderStatus?>(null) }
    val issue = StoragePaths.issueOf(text)

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        if (uri != null) {
            val path = treeUriToPath(uri)
            pickerFailed = path == null
            if (path != null) text = path
        }
    }

    LaunchedEffect(text, issue) {
        status = null
        if (issue != null) return@LaunchedEffect
        delay(250)
        status = withContext(Dispatchers.IO) { folderStatus(StoragePaths.normalize(text)) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Outlined.FolderOpen, contentDescription = null) },
        title = { Text(stringResource(R.string.intake_directory_title)) },
        text = {
            Column {
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        pickerFailed = false
                    },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.intake_directory_field)) },
                    singleLine = true,
                    isError = issue != null || pickerFailed,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
                    supportingText = {
                        val message = when {
                            pickerFailed -> stringResource(R.string.intake_directory_picker_unsupported)
                            issue != null -> stringResource(pathIssueText(issue))
                            status == FolderStatus.WILL_CREATE -> stringResource(R.string.intake_directory_will_create)
                            status == FolderStatus.NOT_WRITABLE -> stringResource(R.string.intake_directory_not_writable)
                            else -> null
                        }
                        if (message != null) {
                            Text(
                                message,
                                color = if (status == FolderStatus.NOT_WRITABLE && issue == null && !pickerFailed) {
                                    LocalShuntColors.current.warning
                                } else {
                                    Color.Unspecified
                                },
                            )
                        }
                    },
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { picker.launch(null) }) {
                        Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.intake_directory_browse))
                    }
                    TextButton(onClick = { onConfirm(null) }, enabled = StoragePaths.normalize(text) != StoragePaths.normalize(defaultPath)) {
                        Icon(Icons.Outlined.Restore, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.intake_directory_default))
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(StoragePaths.normalize(text)) }, enabled = issue == null) {
                Text(stringResource(R.string.intake_action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.intake_action_cancel)) }
        },
    )
}

internal fun pathIssueText(issue: PathIssue): Int = when (issue) {
    PathIssue.EMPTY -> R.string.intake_path_empty
    PathIssue.NOT_ABSOLUTE -> R.string.intake_path_not_absolute
    PathIssue.INVALID_CHARACTERS -> R.string.intake_path_invalid
    PathIssue.SYSTEM_DIRECTORY -> R.string.intake_path_system
}

/** SAF only hands out content URIs; the engines write to real paths, so map external-storage trees back. */
internal fun treeUriToPath(uri: Uri): String? {
    if (uri.authority != StoragePaths.EXTERNAL_STORAGE_AUTHORITY) return null
    val documentId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
    @Suppress("DEPRECATION")
    val primary = Environment.getExternalStorageDirectory().absolutePath
    return StoragePaths.documentIdToPath(documentId, primary)
}

private fun folderStatus(path: String): FolderStatus {
    val dir = File(path)
    if (dir.isDirectory) return if (dir.canWrite()) FolderStatus.WRITABLE else FolderStatus.NOT_WRITABLE
    var parent = dir.parentFile
    while (parent != null && !parent.exists()) parent = parent.parentFile
    return if (parent != null && parent.canWrite()) FolderStatus.WILL_CREATE else FolderStatus.NOT_WRITABLE
}
