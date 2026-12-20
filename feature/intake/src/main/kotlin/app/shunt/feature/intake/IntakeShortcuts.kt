package app.shunt.feature.intake

import android.content.Context
import android.util.Log
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat

/** Launcher shortcut that captures links from the clipboard, published dynamically. */
object IntakeShortcuts {
    const val CAPTURE_ID = "capture_clipboard"
    private const val TAG = "IntakeShortcuts"

    /** Idempotent; call off the main thread (e.g. at app start). Re-publishes only when the labels changed (locale). */
    fun publish(context: Context) {
        val shortLabel = context.getString(R.string.intake_shortcut_short)
        val longLabel = context.getString(R.string.intake_shortcut_long)
        try {
            val existing = ShortcutManagerCompat.getDynamicShortcuts(context).firstOrNull { it.id == CAPTURE_ID }
            if (existing != null && existing.shortLabel.toString() == shortLabel && existing.longLabel?.toString() == longLabel) return
            val shortcut = ShortcutInfoCompat.Builder(context, CAPTURE_ID)
                .setShortLabel(shortLabel)
                .setLongLabel(longLabel)
                .setIcon(IconCompat.createWithResource(context, R.drawable.intake_shortcut_capture))
                .setIntent(IntakeActivity.captureIntent(context))
                .build()
            ShortcutManagerCompat.pushDynamicShortcut(context, shortcut)
        } catch (e: IllegalStateException) {
            // Thrown while the user is still locked or when the launcher rate-limits us; the next start retries.
            Log.w(TAG, "Could not publish the capture shortcut", e)
        }
    }
}
