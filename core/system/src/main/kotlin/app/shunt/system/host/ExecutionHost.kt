package app.shunt.system.host

import android.annotation.SuppressLint
import android.app.Service
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.util.Log
import androidx.annotation.MainThread
import androidx.annotation.RequiresApi
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.shunt.system.core.TransferActivity
import app.shunt.system.notify.TransferNotifications
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Keeps the process allowed to transfer in the background.
 *
 * API 34+: a user-initiated data transfer job ([TransferJobService]); it can only be scheduled while the app
 * is visible, so a refusal falls back to the foreground service. API 26–33: a `dataSync` foreground service
 * ([TransferService]). Both show the same ongoing notification. All methods run on the main thread.
 */
internal class ExecutionHost(
    context: Context,
    private val notifications: TransferNotifications,
    private val activity: () -> TransferActivity,
    /** False until the controller has loaded persisted tasks; [activity] is meaningless before that. */
    private val controllerReady: () -> Boolean,
    private val scope: CoroutineScope,
    private val flushEngines: suspend () -> Unit,
    private val onUserStopped: () -> Unit,
) {
    enum class State { INACTIVE, STARTING, ACTIVE }

    private val app = context.applicationContext
    private val _state = MutableStateFlow(State.INACTIVE)
    val state: StateFlow<State> = _state.asStateFlow()

    private var runningJob: Pair<JobService, JobParameters>? = null
    private var service: Service? = null
    private var serviceRequested = false

    /** Starts a host if none is up or pending. Returns false when the platform refused every option. */
    @MainThread
    fun acquire(): Boolean {
        if (_state.value != State.INACTIVE) return true
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && scheduleJob()) return true
        return startService()
    }

    /** Ends the host: nothing is left to transfer. */
    @MainThread
    fun release() {
        val job = runningJob
        if (job != null) {
            runningJob = null
            job.first.jobFinished(job.second, false)
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            app.getSystemService(JobScheduler::class.java).cancel(JOB_ID)
        }
        service?.let { stopService(it) }
        service = null
        // A service that was asked to start but has not called startForeground yet stops itself when it does.
        _state.value = if (serviceRequested) State.STARTING else State.INACTIVE
    }

    @MainThread
    fun refreshNotification(current: TransferActivity) {
        if (_state.value == State.ACTIVE) notifications.updateOngoing(current)
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun scheduleJob(): Boolean {
        val scheduler = app.getSystemService(JobScheduler::class.java)
        if (scheduler.getPendingJob(JOB_ID) != null) {
            _state.value = State.STARTING
            return true
        }
        val remaining = activity().remainingBytes
        val info = JobInfo.Builder(JOB_ID, ComponentName(app, TransferJobService::class.java))
            .setUserInitiated(true)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setEstimatedNetworkBytes(if (remaining > 0) remaining else UNKNOWN_BYTES, UNKNOWN_BYTES)
            .build()
        val scheduled = try {
            scheduler.schedule(info) == JobScheduler.RESULT_SUCCESS
        } catch (e: RuntimeException) {
            Log.w(TAG, "User-initiated job rejected", e)
            false
        }
        if (scheduled) _state.value = State.STARTING
        return scheduled
    }

    private fun startService(): Boolean = try {
        serviceRequested = true
        ContextCompat.startForegroundService(app, Intent(app, TransferService::class.java))
        _state.value = State.STARTING
        true
    } catch (e: IllegalStateException) {
        // ForegroundServiceStartNotAllowedException (API 31+) or a background-start restriction.
        Log.i(TAG, "Foreground service not allowed now", e)
        serviceRequested = false
        false
    } catch (e: SecurityException) {
        Log.w(TAG, "Foreground service refused", e)
        serviceRequested = false
        false
    }

    // region callbacks from the job / service (main thread)

    @MainThread
    fun onJobStarted(job: JobService, params: JobParameters): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return false
        val current = activity()
        // A job rescheduled after process death starts before restore finishes: keep it, and let the supervisor
        // release it once restored tasks show there is nothing to do.
        if (!current.needsHost && controllerReady()) return false
        job.setNotification(params, TransferNotifications.ONGOING_ID, notifications.ongoing(current), JobService.JOB_END_NOTIFICATION_POLICY_REMOVE)
        runningJob = job to params
        service?.let { stopService(it) }
        service = null
        _state.value = State.ACTIVE
        return true
    }

    /** Returns whether the job should be rescheduled. */
    @MainThread
    fun onJobStopped(params: JobParameters): Boolean {
        if (runningJob?.second?.jobId != params.jobId) return false
        runningJob = null
        _state.value = if (service != null) State.ACTIVE else State.INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && params.stopReason == JobParameters.STOP_REASON_USER) {
            onUserStopped()
            return false
        }
        scope.launch { flushEngines() }
        return activity().needsHost
    }

    /** Called from [TransferService.onStartCommand]; promotes the service to the foreground or stops it. */
    @MainThread
    fun onServiceStarted(started: Service) {
        serviceRequested = false
        val current = activity()
        try {
            ServiceCompat.startForeground(
                started,
                TransferNotifications.ONGOING_ID,
                notifications.ongoing(current),
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
            )
        } catch (e: RuntimeException) {
            // ForegroundServiceStartNotAllowedException, or the dataSync time budget is already exhausted.
            Log.w(TAG, "startForeground refused", e)
            started.stopSelf()
            if (runningJob == null) _state.value = State.INACTIVE
            return
        }
        if (!current.needsHost || runningJob != null) {
            stopService(started)
            if (runningJob == null) _state.value = State.INACTIVE
            return
        }
        service = started
        _state.value = State.ACTIVE
    }

    /** API 35 dataSync budget exhausted: flush within the grace period and stop. */
    @MainThread
    fun onServiceTimeout(timedOut: Service) {
        if (service === timedOut) service = null
        if (runningJob == null) _state.value = State.INACTIVE
        scope.launch(Dispatchers.Main.immediate) {
            withTimeoutOrNull(TIMEOUT_FLUSH_MS) { withContext(Dispatchers.Default) { flushEngines() } }
            stopService(timedOut)
        }
    }

    @MainThread
    fun onServiceDestroyed(destroyed: Service) {
        if (service === destroyed) {
            service = null
            if (runningJob == null) _state.value = State.INACTIVE
        }
    }

    // endregion

    private fun stopService(target: Service) {
        ServiceCompat.stopForeground(target, ServiceCompat.STOP_FOREGROUND_REMOVE)
        target.stopSelf()
    }

    companion object {
        private const val TAG = "ShuntHost"
        const val JOB_ID = 0x5348
        private const val TIMEOUT_FLUSH_MS = 1_800L
        // Only read on API 34+ (scheduleJob); the constant is inlined at compile time.
        @SuppressLint("InlinedApi")
        private const val UNKNOWN_BYTES = JobInfo.NETWORK_BYTES_UNKNOWN.toLong()
    }
}
