package app.shunt.system.host

import android.app.Service
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.Intent
import android.os.IBinder
import app.shunt.system.ShuntRuntime

/** `dataSync` foreground service host (API 26–33, and the fallback on 34+). */
class TransferService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val host = ShuntRuntime.current?.host
        if (host == null) stopSelf() else host.onServiceStarted(this)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        ShuntRuntime.current?.host?.onServiceTimeout(this) ?: stopSelf()
    }

    override fun onDestroy() {
        ShuntRuntime.current?.host?.onServiceDestroyed(this)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

/** User-initiated data transfer job host (API 34+). */
class TransferJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean =
        ShuntRuntime.current?.host?.onJobStarted(this, params) ?: false

    override fun onStopJob(params: JobParameters): Boolean =
        ShuntRuntime.current?.host?.onJobStopped(params) ?: false
}
