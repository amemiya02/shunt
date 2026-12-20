package app.shunt.system

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** "Pause all" / "Resume all" from the ongoing notification. */
class TransferActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val controller = ShuntRuntime.current?.controller ?: return
        when (intent.action) {
            ACTION_PAUSE_ALL -> controller.pauseAll()
            ACTION_RESUME_ALL -> controller.resumeAll()
        }
    }

    companion object {
        const val ACTION_PAUSE_ALL = "app.shunt.system.action.PAUSE_ALL"
        const val ACTION_RESUME_ALL = "app.shunt.system.action.RESUME_ALL"
    }
}
