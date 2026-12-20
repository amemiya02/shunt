package app.shunt.system.update

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentSender
import android.content.pm.PackageInstaller
import android.os.Build
import app.shunt.model.ErrorCode
import app.shunt.model.ShuntException
import app.shunt.system.R
import app.shunt.system.ShuntRuntime

/** Receives [PackageInstaller] session status for self-updates. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_STATUS) return
        val sessionId = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                val confirm = confirmIntent(intent)
                val updater = ShuntRuntime.current?.updater
                if (confirm == null || updater == null) {
                    InstallSessions.fail(sessionId, ShuntException(ErrorCode.UNKNOWN, context.getString(R.string.system_msg_update_failed, "no confirmation")))
                } else {
                    updater.requestUserAction(sessionId, confirm)
                }
            }
            PackageInstaller.STATUS_SUCCESS -> InstallSessions.succeed(sessionId)
            else -> {
                val detail = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "status $status"
                val code = if (status == PackageInstaller.STATUS_FAILURE_ABORTED) ErrorCode.CANCELLED else ErrorCode.UNKNOWN
                InstallSessions.fail(sessionId, ShuntException(code, context.getString(R.string.system_msg_update_failed, detail)))
            }
        }
    }

    private fun confirmIntent(intent: Intent): Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
    } else {
        @Suppress("DEPRECATION")
        intent.getParcelableExtra(Intent.EXTRA_INTENT)
    }

    companion object {
        private const val ACTION_STATUS = "app.shunt.system.action.INSTALL_STATUS"

        /** Mutable because the installer fills in the status extras; explicit, so that is safe on API 34+. */
        internal fun statusSender(context: Context, sessionId: Int): IntentSender {
            val intent = Intent(context, UpdateInstallReceiver::class.java).setAction(ACTION_STATUS).setPackage(context.packageName)
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0)
            return PendingIntent.getBroadcast(context, sessionId, intent, flags).intentSender
        }
    }
}
