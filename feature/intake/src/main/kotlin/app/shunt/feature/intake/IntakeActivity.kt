package app.shunt.feature.intake

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import app.shunt.model.IntakeParser
import app.shunt.model.IntakeRequest
import app.shunt.model.IntakeSource
import app.shunt.model.RequestContext
import app.shunt.model.Shunt
import app.shunt.ui.ShuntTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

/**
 * Translucent host for [SmartProbeSheet] over whatever app handed Shunt a link (share sheet, browser
 * "open with", magnet/torrent handlers, `shunt://add`, text selection, Quick Settings tile, shortcut).
 * Finishes as soon as the sheet goes away.
 */
class IntakeActivity : ComponentActivity() {
    private var requests by mutableStateOf<List<IntakeRequest>?>(null)
    private var awaitingClipboard = false

    override fun onCreate(savedInstanceState: Bundle?) {
        val transparent = Color.Transparent.toArgb()
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(transparent, transparent),
            navigationBarStyle = SystemBarStyle.auto(transparent, transparent),
        )
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_OPEN, 0, 0)
            overrideActivityTransition(Activity.OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }

        val restored = savedInstanceState?.getStringArrayList(KEY_CLIPBOARD_URLS)
        when {
            intent?.action == IntakeParser.ACTION_CAPTURE_CLIPBOARD && restored != null ->
                requests = restored.map { IntakeRequest(RequestContext(it), source = IntakeSource.CLIPBOARD) }
            intent?.action == IntakeParser.ACTION_CAPTURE_CLIPBOARD -> awaitingClipboard = true
            else -> {
                val parsed = IntakeParser.fromIntent(intent)
                if (parsed.isEmpty()) {
                    toast(R.string.intake_nothing_to_download)
                    finish()
                    return
                }
                requests = parsed
            }
        }

        lifecycleScope.launch(Dispatchers.Default) { IntakeShortcuts.publish(applicationContext) }

        setContent {
            val settings by Shunt.settings.settings.collectAsStateWithLifecycle()
            ShuntTheme(settings) {
                val current = requests
                if (current != null) {
                    SmartProbeSheet(
                        initial = current,
                        onDismiss = { finish() },
                        onSubmitted = { count ->
                            Toast.makeText(
                                applicationContext,
                                resources.getQuantityString(R.plurals.intake_added_toast, count, count),
                                Toast.LENGTH_SHORT,
                            ).show()
                        },
                    )
                }
            }
        }
    }

    /** Android 10+ only lets the focused app read the clipboard, so wait for focus before reading it. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || !awaitingClipboard) return
        awaitingClipboard = false
        val found = IntakeParser.fromText(clipboardText(), IntakeSource.CLIPBOARD)
        if (found.isEmpty()) {
            toast(R.string.intake_clipboard_empty)
            finish()
        } else {
            requests = found
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (intent?.action == IntakeParser.ACTION_CAPTURE_CLIPBOARD) {
            requests?.let { list -> outState.putStringArrayList(KEY_CLIPBOARD_URLS, ArrayList(list.map { it.request.url })) }
        }
    }

    override fun finish() {
        super.finish()
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    private fun clipboardText(): String {
        val clip = getSystemService(ClipboardManager::class.java)?.primaryClip ?: return ""
        return (0 until clip.itemCount).joinToString("\n") { clip.getItemAt(it).coerceToText(this)?.toString().orEmpty() }
    }

    private fun toast(message: Int) = Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show()

    companion object {
        private const val KEY_CLIPBOARD_URLS = "clipboard_urls"

        /** Opens the sheet with whatever links are on the clipboard (tile, launcher shortcut). */
        fun captureIntent(context: Context): Intent =
            Intent(context, IntakeActivity::class.java).setAction(IntakeParser.ACTION_CAPTURE_CLIPBOARD)
    }
}
