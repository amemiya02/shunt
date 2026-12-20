package app.shunt.system.host

import app.shunt.system.core.TransferActivity
import app.shunt.system.platform.TransferLocks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Reacts to queue activity: acquires / releases the [ExecutionHost], holds the wake & Wi-Fi locks while
 * bytes move, and refreshes the ongoing notification at most once a second (the system throttles faster updates).
 *
 * A host that the platform refused is not retried in a loop: the next attempt waits for a new reason —
 * work appearing, the app becoming visible, or a running host being stopped by the system.
 */
internal class TransferSupervisor(
    private val scope: CoroutineScope,
    private val activity: StateFlow<TransferActivity>,
    /** The controller has restored persisted tasks; until then [activity] is empty and must not release a host. */
    private val ready: StateFlow<Boolean>,
    private val visible: StateFlow<Boolean>,
    private val host: ExecutionHost,
    private val locks: TransferLocks,
) {
    private data class Inputs(val needsHost: Boolean, val visible: Boolean, val state: ExecutionHost.State, val ready: Boolean)

    fun start() {
        scope.launch(Dispatchers.Main.immediate) {
            var previous = Inputs(needsHost = false, visible = false, state = ExecutionHost.State.INACTIVE, ready = false)
            var blocked = false
            var attempted = false
            combine(activity.map { it.needsHost }.distinctUntilChanged(), visible, host.state, ready, ::Inputs)
                .distinctUntilChanged()
                .collect { now ->
                    if (!now.ready) return@collect
                    if ((now.needsHost && !previous.needsHost) || (now.visible && !previous.visible)) blocked = false
                    if (previous.state == ExecutionHost.State.ACTIVE && now.state == ExecutionHost.State.INACTIVE) blocked = false
                    if (attempted && previous.state == ExecutionHost.State.STARTING && now.state == ExecutionHost.State.INACTIVE) blocked = true
                    if (now.state == ExecutionHost.State.ACTIVE) attempted = false
                    previous = now
                    when {
                        !now.needsHost -> if (now.state != ExecutionHost.State.INACTIVE) host.release()
                        now.state == ExecutionHost.State.INACTIVE && !blocked -> {
                            attempted = true
                            if (!host.acquire()) blocked = true
                        }
                    }
                }
        }
        scope.launch(Dispatchers.Main.immediate) {
            // StateFlow conflates, so sleeping after each update delivers only the latest state once a second.
            activity.collect { current ->
                locks.hold(current.bytesMoving)
                host.refreshNotification(current)
                delay(NOTIFICATION_INTERVAL_MS)
            }
        }
    }

    private companion object {
        const val NOTIFICATION_INTERVAL_MS = 1_000L
    }
}
