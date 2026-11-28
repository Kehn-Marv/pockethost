package dev.pockethost.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import dev.pockethost.MainActivity
import dev.pockethost.PocketHostApp
import dev.pockethost.R
import dev.pockethost.core.lifecycle.WorkloadState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.launch

/**
 * The foreground service behind Hosting Mode.
 *
 * It uses the `specialUse` type because keeping user-deployed long-lived workloads alive fits none
 * of Android's predefined categories (and `dataSync` is capped at 6 hours a day on Android 15+). It
 * is started only by an explicit user action (or at boot if the user opted in), shows a persistent
 * notification describing exactly what is running, and offers a one-tap stop action.
 */
class HostingService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var notifierJob: Job? = null
    private var wakeLock: PowerManager.WakeLock? = null
    @Volatile private var stoppingByUser = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Must call startForeground promptly after startForegroundService().
        startAsForeground(buildNotification("Starting…", emptyList()))

        if (intent?.action == ACTION_STOP) {
            stoppingByUser = true
            scope.launch {
                runCatching { app().graph.hosting.disable("Stopped from the notification") }
                stopSelf()
            }
            return START_NOT_STICKY
        }

        scope.launch {
            val graph = runCatching { app().graph }.getOrElse {
                Log.e(TAG, "graph unavailable", it)
                stopSelf()
                return@launch
            }
            if (!graph.hosting.enabled.value) {
                // Recreated by the system after the user turned hosting off: do not resurrect it.
                stopSelf()
                return@launch
            }
            updateWakeLock(graph.hosting.keepCpuAwake)
            startNotifier()
            graph.hosting.onServiceStarted()
        }
        // The OS may recreate a killed service; we re-check the user's intent above when it does.
        return START_STICKY
    }

    @OptIn(FlowPreview::class)
    private fun startNotifier() {
        if (notifierJob?.isActive == true) return
        val graph = app().graph
        notifierJob = scope.launch {
            combine(graph.supervisor.snapshots, graph.connectivity.state) { snaps, net -> snaps to net }
                .debounce(500)
                .collect { (snaps, net) ->
                    val names = graph.store.projects().associate { it.id to it.name }
                    val lines = snaps.values
                        .filter { it.state.isActive || it.state == WorkloadState.RETRY_WAIT || it.state == WorkloadState.FAILED }
                        .mapNotNull { s -> names[s.projectId]?.let { "$it · ${label(s.state)}" } }
                    val running = snaps.values.count { it.state.isServing }
                    val troubled = snaps.values.count { it.state == WorkloadState.DEGRADED || it.state == WorkloadState.FAILED || it.state == WorkloadState.RETRY_WAIT }
                    val netLabel = if (net.isOnline) "online" else net.reachability.name.lowercase().replace('_', ' ')
                    val title = when {
                        running == 0 && lines.isEmpty() -> "Hosting on · nothing running"
                        troubled > 0 -> "Hosting $running · $troubled need attention"
                        else -> "Hosting $running ${if (running == 1) "workload" else "workloads"}"
                    }
                    val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.notify(NOTIF_ID, buildNotification("$title · $netLabel", lines))
                }
        }
    }

    private fun label(s: WorkloadState) = when (s) {
        WorkloadState.RUNNING -> "running"
        WorkloadState.DEGRADED -> "unhealthy"
        WorkloadState.RETRY_WAIT -> "restarting"
        WorkloadState.STARTING, WorkloadState.PREPARING -> "starting"
        WorkloadState.STOPPING -> "stopping"
        WorkloadState.PAUSED -> "paused"
        WorkloadState.FAILED -> "failed"
        else -> s.name.lowercase()
    }

    private fun buildNotification(title: String, lines: List<String>): android.app.Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, HostingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_hosting)
            .setContentTitle(title)
            .setContentText(lines.firstOrNull() ?: "Tap to open PocketHost")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, "Stop hosting", stop)
        if (lines.size > 1) {
            val style = NotificationCompat.InboxStyle()
            lines.take(6).forEach { style.addLine(it) }
            builder.setStyle(style)
        }
        return builder.build()
    }

    private fun startAsForeground(notification: android.app.Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateWakeLock(wanted: Boolean) {
        if (wanted && wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PocketHost:hosting").apply {
                setReferenceCounted(false)
                acquire()
            }
        } else if (!wanted) {
            wakeLock?.takeIf { it.isHeld }?.release()
            wakeLock = null
        }
    }

    override fun onDestroy() {
        wakeLock?.takeIf { it.isHeld }?.release()
        wakeLock = null
        notifierJob?.cancel()
        runCatching { app().graph.hosting.onServiceStopped(byUser = stoppingByUser) }
        scope.cancel()
        super.onDestroy()
    }

    private fun app() = application as PocketHostApp

    companion object {
        private const val TAG = "PocketHost/Hosting"
        const val CHANNEL_ID = "hosting"
        const val NOTIF_ID = 1001
        const val ACTION_STOP = "dev.pockethost.action.STOP_HOSTING"

        fun ensureChannel(context: Context) {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(CHANNEL_ID, context.getString(R.string.hosting_channel_name), NotificationManager.IMPORTANCE_LOW).apply {
                        description = context.getString(R.string.hosting_channel_description)
                        setShowBadge(false)
                    },
                )
            }
        }

        /** Starts the service. Returns false if Android refused (for example from the background). */
        fun start(context: Context): Boolean = try {
            context.startForegroundService(Intent(context, HostingService::class.java))
            true
        } catch (t: Throwable) {
            Log.w(TAG, "could not start hosting service", t)
            false
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, HostingService::class.java))
        }
    }
}
