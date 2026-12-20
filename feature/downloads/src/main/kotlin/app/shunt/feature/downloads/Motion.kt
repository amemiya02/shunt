package app.shunt.feature.downloads

import android.provider.Settings
import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalInspectionMode

/**
 * True when the user turned animations off (Developer options or Accessibility "Remove animations").
 * Finite Compose animations already honour this; looping ones (shimmer) need an explicit static fallback.
 */
@Composable
internal fun rememberReducedMotion(): Boolean {
    val context = LocalContext.current
    val inspection = LocalInspectionMode.current
    return remember(context, inspection) {
        if (inspection) {
            false
        } else {
            runCatching {
                Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) == 0f
            }.getOrDefault(false)
        }
    }
}

internal val ColorScheme.isDark: Boolean get() = surface.luminance() < 0.5f
