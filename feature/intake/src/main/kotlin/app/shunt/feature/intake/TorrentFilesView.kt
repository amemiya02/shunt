package app.shunt.feature.intake

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TriStateCheckbox
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.shunt.model.Format
import app.shunt.model.TorrentFileEntry
import app.shunt.ui.tabular

@Composable
internal fun TorrentFilesHeader(
    files: List<TorrentFileEntry>,
    selected: Set<Int>,
    onSelectAll: () -> Unit,
    onSelectNone: () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        SectionLabel(stringResource(R.string.intake_section_files))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                text = pluralStringResource(R.plurals.intake_files_selected, files.size, selected.size, files.size),
                style = MaterialTheme.typography.bodyMedium.tabular,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(onClick = onSelectAll, enabled = selected.size < files.size) {
                Text(stringResource(R.string.intake_action_select_all))
            }
            TextButton(onClick = onSelectNone, enabled = selected.isNotEmpty()) {
                Text(stringResource(R.string.intake_action_select_none))
            }
        }
    }
}

@Composable
internal fun TorrentRowView(
    row: TorrentRow,
    selected: Set<Int>,
    expanded: Boolean,
    onToggleSelection: (TorrentNode) -> Unit,
    onToggleExpanded: (TorrentNode.Folder) -> Unit,
) {
    val indent = (row.depth * 20).dp
    when (val node = row.node) {
        is TorrentNode.Folder -> {
            val state = when (TorrentTree.selectionOf(node, selected)) {
                TreeSelection.ALL -> ToggleableState.On
                TreeSelection.NONE -> ToggleableState.Off
                TreeSelection.PARTIAL -> ToggleableState.Indeterminate
            }
            val expandLabel = stringResource(if (expanded) R.string.intake_action_collapse else R.string.intake_action_expand)
            val expandedState = stringResource(if (expanded) R.string.intake_state_expanded else R.string.intake_state_collapsed)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(onClickLabel = expandLabel) { onToggleExpanded(node) }
                    .semantics { stateDescription = expandedState }
                    .padding(start = indent),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TriStateCheckbox(state = state, onClick = { onToggleSelection(node) })
                Icon(
                    Icons.Outlined.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp).rotate(if (expanded) 0f else -90f),
                )
                Spacer(Modifier.width(4.dp))
                Icon(Icons.Outlined.Folder, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(node.name, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.MiddleEllipsis)
                    Text(
                        pluralStringResource(R.plurals.intake_folder_files, node.fileCount, node.fileCount),
                        style = MaterialTheme.typography.bodySmall.tabular,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                SizeText(node.size)
            }
        }
        is TorrentNode.File -> {
            val checked = node.entry.index in selected
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .toggleable(value = checked, role = Role.Checkbox) { onToggleSelection(node) }
                    .padding(start = indent),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Checkbox(checked = checked, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                Icon(
                    fileIcon(node.name),
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 24.dp).size(20.dp),
                )
                Spacer(Modifier.width(12.dp))
                Text(
                    node.name,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                SizeText(node.size)
            }
        }
    }
}

@Composable
private fun SizeText(bytes: Long) {
    Spacer(Modifier.width(12.dp))
    Text(
        Format.bytes(bytes),
        style = MaterialTheme.typography.labelLarge.tabular,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}
