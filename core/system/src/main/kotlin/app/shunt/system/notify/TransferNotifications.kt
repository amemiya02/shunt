package app.shunt.system.notify

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.shunt.model.DownloadTask
import app.shunt.model.Format
import app.shunt.system.FileOpener
import app.shunt.system.R
import app.shunt.system.TransferActionReceiver
import app.shunt.system.core.TransferActivity

/** The ongoing "Transfers" notification shared by the job / service host, plus per-task completion notices. */
class TransferNotifications(context: Context) {
    private val app = context.applicationContext
    private val manager = app.getSystemService(NotificationManager::class.java)

    fun createChannels() {
        manager.createNotificationChannels(
            listOf(
                NotificationChannel(CHANNEL_TRANSFERS, app.getString(R.string.system_channel_transfers), NotificationManager.IMPORTANCE_LOW).apply {
                    description = app.getString(R.string.system_channel_transfers_desc)
                    setShowBadge(false)
                },
                NotificationChannel(CHANNEL_COMPLETED, app.getString(R.string.system_channel_completed), NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = app.getString(R.string.system_channel_completed_desc)
                },
                NotificationChannel(CHANNEL_UPDATES, app.getString(R.string.system_channel_updates), NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = app.getString(R.string.system_channel_updates_desc)
                },
            ),
        )
    }

    fun ongoing(activity: TransferActivity): Notification {
        val res = app.resources
        val title: String
        val parts = ArrayList<String>()
        when {
            activity.running > 0 -> {
                title = activity.focusName?.let { app.getString(R.string.system_notif_downloading_one, it) }
                    ?: res.getQuantityString(R.plurals.system_notif_downloading, activity.running, activity.running)
                activity.progress?.let { parts += app.getString(R.string.system_notif_percent, (it * 100).toInt()) }
                parts += app.getString(R.string.system_notif_down, Format.speed(activity.downloadBps))
            }
            activity.postprocessing > 0 -> {
                title = activity.focusName?.let { app.getString(R.string.system_notif_processing_one, it) }
                    ?: res.getQuantityString(R.plurals.system_notif_processing, activity.postprocessing, activity.postprocessing)
            }
            activity.waitingNetwork > 0 && activity.queued == 0 -> title = app.getString(R.string.system_notif_waiting_network)
            activity.queued > 0 || activity.waitingNetwork > 0 -> title = app.getString(R.string.system_notif_queue_title)
            activity.seeding == 0 && activity.streaming > 0 ->
                title = res.getQuantityString(R.plurals.system_notif_streaming, activity.streaming, activity.streaming)
            else -> title = res.getQuantityString(R.plurals.system_notif_seeding, activity.seeding, activity.seeding)
        }
        if (activity.queued > 0) parts += res.getQuantityString(R.plurals.system_notif_queued, activity.queued, activity.queued)
        if (activity.waitingNetwork > 0 && (activity.running > 0 || activity.queued > 0)) {
            parts += res.getQuantityString(R.plurals.system_notif_waiting_count, activity.waitingNetwork, activity.waitingNetwork)
        }
        if (activity.seeding > 0 && activity.running > 0) {
            parts += res.getQuantityString(R.plurals.system_notif_seeding, activity.seeding, activity.seeding)
        }
        if (activity.uploadBps > 0) parts += app.getString(R.string.system_notif_up, Format.speed(activity.uploadBps))

        val builder = NotificationCompat.Builder(app, CHANNEL_TRANSFERS)
            .setSmallIcon(R.drawable.system_ic_stat_download)
            .setContentTitle(title)
            .setContentText(parts.joinToString(" · "))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(launchAppIntent())
            .addAction(R.drawable.system_ic_action_pause, app.getString(R.string.system_action_pause_all), actionIntent(TransferActionReceiver.ACTION_PAUSE_ALL))
        if (activity.paused > 0) {
            builder.addAction(R.drawable.system_ic_action_resume, app.getString(R.string.system_action_resume_all), actionIntent(TransferActionReceiver.ACTION_RESUME_ALL))
        }
        when {
            activity.running > 0 -> {
                val progress = activity.progress
                if (progress != null) builder.setProgress(PROGRESS_MAX, (progress * PROGRESS_MAX).toInt(), false) else builder.setProgress(0, 0, true)
            }
            activity.postprocessing > 0 -> builder.setProgress(0, 0, true)
        }
        return builder.build()
    }

    fun updateOngoing(activity: TransferActivity) = post(null, ONGOING_ID, ongoing(activity))

    fun completed(task: DownloadTask) {
        val open = FileOpener.viewIntent(app, task)
        val content = if (open != null) {
            PendingIntent.getActivity(app, task.id.hashCode(), open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        } else {
            launchAppIntent()
        }
        val sizeText = if (task.totalBytes > 0) Format.bytes(task.totalBytes) else ""
        val notification = NotificationCompat.Builder(app, CHANNEL_COMPLETED)
            .setSmallIcon(R.drawable.system_ic_stat_done)
            .setContentTitle(app.getString(R.string.system_notif_completed_title))
            .setContentText(if (sizeText.isEmpty()) task.fileName else app.getString(R.string.system_notif_completed_text, task.fileName, sizeText))
            .setCategory(NotificationCompat.CATEGORY_STATUS)
            .setAutoCancel(true)
            .setContentIntent(content)
            .build()
        post(task.id, COMPLETED_ID, notification)
    }

    fun cancelCompleted(taskId: String) = manager.cancel(taskId, COMPLETED_ID)

    /** Asks the user to confirm a staged app update when the app is not on screen to show the dialog itself. */
    fun installReady(versionName: String, confirm: Intent) {
        val pending = PendingIntent.getActivity(
            app, UPDATE_ID, confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(app, CHANNEL_UPDATES)
            .setSmallIcon(R.drawable.system_ic_stat_update)
            .setContentTitle(app.getString(R.string.system_update_ready_title))
            .setContentText(app.getString(R.string.system_update_ready_text, versionName))
            .setAutoCancel(true)
            .setContentIntent(pending)
            .build()
        post(null, UPDATE_ID, notification)
    }

    fun cancelInstallReady() = manager.cancel(UPDATE_ID)

    private fun post(tag: String?, id: Int, notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        try {
            manager.notify(tag, id, notification)
        } catch (e: SecurityException) {
            // Notifications revoked between the check and the call; nothing to show.
        }
    }

    private fun launchAppIntent(): PendingIntent? {
        val launch = app.packageManager.getLaunchIntentForPackage(app.packageName) ?: return null
        return PendingIntent.getActivity(app, 0, launch, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
    }

    private fun actionIntent(action: String): PendingIntent = PendingIntent.getBroadcast(
        app,
        action.hashCode(),
        Intent(app, TransferActionReceiver::class.java).setAction(action),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    companion object {
        const val CHANNEL_TRANSFERS = "transfers"
        const val CHANNEL_COMPLETED = "completed"
        const val CHANNEL_UPDATES = "updates"
        const val ONGOING_ID = 0x5348_0001
        const val COMPLETED_ID = 0x5348_0002
        const val UPDATE_ID = 0x5348_0003
        private const val PROGRESS_MAX = 1000
    }
}
