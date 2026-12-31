package pt.tiago.zerodroid.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import pt.tiago.zerodroid.CrashLog
import pt.tiago.zerodroid.data.ZeroDroidConnection

/**
 * Keeps the process, and so the daemon connection, alive while a turn started on this
 * phone runs or one of its approvals or questions waits. The daemon cancels a turn when its
 * connection closes, so without this (and a partial wake lock) a turn dies as soon as
 * Samsung freezes or dozes the app.
 *
 * Type: `dataSync`. The work is a user-initiated network exchange (the user sent a
 * prompt and the app receives its streamed result), which is what `dataSync` covers on
 * Android 14+. It needs no Play-declared special use, and the service stops itself as
 * soon as no turn, approval, or question is in flight, so it stays far below Android 15's
 * six-hour daily allowance; [onTimeout] stops it cleanly if that is ever reached.
 */
class TurnKeepAliveService : Service() {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ServiceCompat.startForeground(
            this, Notifications.ONGOING_ID,
            Notifications.ongoing(this, ZeroDroidConnection.chats.running.value.values.toList()),
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0,
        )
        acquireWakeLock()
        scope.launch {
            while (isActive) {
                delay(WAKE_LOCK_RENEW_MS)
                acquireWakeLock()
            }
        }
        scope.launch {
            combine(
                ZeroDroidConnection.chats.running,
                ZeroDroidConnection.approvals.pendingCount,
                ZeroDroidConnection.elicitation.pendingCount,
            ) { running, pendingApprovals, pendingQuestions ->
                ongoingUpdate(running.values.toList(), pendingApprovals, pendingQuestions)
            }.collect { text ->
                // Nothing in flight: the service is stopping, so leave the notification alone.
                if (text == null) return@collect
                // Updating our own foreground notification; without the permission it is simply not shown.
                getSystemService(android.app.NotificationManager::class.java)
                    ?.notify(Notifications.ONGOING_ID, Notifications.ongoing(this@TurnKeepAliveService, text))
            }
        }
        scope.launch {
            ZeroDroidConnection.holdForeground.collect { hold -> if (!hold) stopSelf() }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    override fun onTimeout(startId: Int, fgsType: Int) {
        runCatching { CrashLog.record(this, "fgs", "TurnKeepAliveService timed out (type=$fgsType)") }
        releaseWakeLock()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        releaseWakeLock()
        // Remove the ongoing notification explicitly: an update posted just before the stop
        // would otherwise outlive the service as a plain, undismissable notification.
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        NotificationManagerCompat.from(this).cancel(Notifications.ONGOING_ID)
        super.onDestroy()
    }

    private fun acquireWakeLock() {
        runCatching {
            val pm = getSystemService(PowerManager::class.java) ?: return
            val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "zerodroid:turn_keep_alive").apply {
                setReferenceCounted(false)
                acquire(WAKE_LOCK_TIMEOUT_MS)
            }
            val previous = wakeLock
            wakeLock = wl
            if (previous != null && previous.isHeld) {
                runCatching { previous.release() }
            }
        }.onFailure { t ->
            runCatching { CrashLog.record(this, "fgs", "wake lock acquire failed: ${t.javaClass.simpleName}: ${t.message}") }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            val wl = wakeLock
            wakeLock = null
            if (wl != null && wl.isHeld) wl.release()
        }
    }

    companion object {
        // Matches Android 15+'s dataSync foreground-service timeout ceiling; renewed every 5h on API 29-34.
        private const val WAKE_LOCK_TIMEOUT_MS = 6 * 60 * 60 * 1000L
        private const val WAKE_LOCK_RENEW_MS = 5 * 60 * 60 * 1000L

        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, TurnKeepAliveService::class.java)) }
                .onFailure { t ->
                    runCatching {
                        CrashLog.record(context, "fgs", "TurnKeepAliveService.start failed: ${t.javaClass.simpleName}: ${t.message}")
                    }
                }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, TurnKeepAliveService::class.java))
        }
    }
}
