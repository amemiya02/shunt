package app.shunt.feature.settings

import androidx.annotation.PluralsRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderState
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.shunt.ui.tabular

@Composable
internal fun SectionHeader(title: String, modifier: Modifier = Modifier) {
    Text(
        text = title.uppercase(),
        style = MaterialTheme.typography.labelMedium.copy(letterSpacing = 1.4.sp),
        color = MaterialTheme.colorScheme.primary,
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 28.dp, bottom = 4.dp)
            .semantics { heading() },
    )
}

@Composable
internal fun SwitchItem(
    title: String,
    summary: String?,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    icon: ImageVector? = null,
    enabled: Boolean = true,
) {
    ListItem(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        leadingContent = icon?.let { { Icon(it, contentDescription = null) } },
        supportingContent = summary?.let { { Text(it) } },
        trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
    ) {
        Text(title)
    }
}

/** A row that shows a current value and opens an editor (dialog, system screen, link) when tapped. */
@Composable
internal fun ValueItem(
    title: String,
    value: String?,
    onClick: (() -> Unit)?,
    icon: ImageVector? = null,
    trailing: (@Composable () -> Unit)? = null,
    valueMaxLines: Int = 2,
) {
    val supporting: (@Composable () -> Unit)? = value?.let {
        { Text(it, maxLines = valueMaxLines, overflow = TextOverflow.Ellipsis) }
    }
    val leading: (@Composable () -> Unit)? = icon?.let { { Icon(it, contentDescription = null) } }
    if (onClick != null) {
        ListItem(onClick = onClick, leadingContent = leading, supportingContent = supporting, trailingContent = trailing) { Text(title) }
    } else {
        ListItem(leadingContent = leading, supportingContent = supporting, trailingContent = trailing) { Text(title) }
    }
}

/**
 * Integer setting on a slider with its value printed at the end of the row. Ranges with many stops slide
 * continuously and snap to [step], so the track is not drowned in tick marks. The value is committed once
 * the gesture ends, not on every frame of the drag.
 */
@Composable
internal fun SliderItem(
    title: String,
    value: Int,
    range: IntRange,
    @PluralsRes stateLabel: Int,
    onValueChange: (Int) -> Unit,
    icon: ImageVector? = null,
    summary: String? = null,
    step: Int = 1,
) {
    val stops = (range.last - range.first) / step
    val discrete = stops in 1..MAX_TICKED_STOPS
    val state = remember(range, step) {
        SliderState(
            value = value.toFloat(),
            steps = if (discrete) stops - 1 else 0,
            trackRange = range.first.toFloat()..range.last.toFloat(),
        )
    }
    // Settings writes land asynchronously; hold the chosen value until it comes back so the thumb doesn't jump.
    var pending by remember { mutableStateOf<Int?>(null) }
    LaunchedEffect(value) { pending = null }
    SideEffect {
        if (pending == null && !state.isDragging && snapToStep(state.value, range, step) != value) state.value = value.toFloat()
    }
    val shown = pending ?: value
    val stateText = pluralStringResource(stateLabel, shown, shown)
    Column(Modifier.fillMaxWidth()) {
        ListItem(
            leadingContent = icon?.let { { Icon(it, contentDescription = null) } },
            supportingContent = summary?.let { { Text(it) } },
            trailingContent = {
                Text(
                    shown.toString(),
                    style = MaterialTheme.typography.titleMedium.tabular,
                    color = MaterialTheme.colorScheme.primary,
                )
            },
        ) {
            Text(title)
        }
        Slider(
            state = state,
            onValueChange = { raw ->
                state.value = raw
                pending = snapToStep(raw, range, step)
            },
            onValueChangeFinished = {
                val target = pending
                if (target == null || target == value) {
                    pending = null
                } else {
                    state.value = target.toFloat()
                    onValueChange(target)
                }
            },
            colors = if (stops > MAX_VISIBLE_TICKS) {
                SliderDefaults.colors(activeTickColor = Color.Transparent, inactiveTickColor = Color.Transparent)
            } else {
                SliderDefaults.colors()
            },
            modifier = Modifier
                .padding(start = if (icon != null) 56.dp else 16.dp, end = 16.dp)
                .semantics {
                    contentDescription = title
                    stateDescription = stateText
                },
        )
        Spacer(Modifier.height(8.dp))
    }
}

private const val MAX_TICKED_STOPS = 40
private const val MAX_VISIBLE_TICKS = 12

/** Explanatory copy under a group of rows, aligned with the list text. */
@Composable
internal fun Footnote(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    )
}
