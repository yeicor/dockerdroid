package com.github.yeicor.dockerdroid

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.Executors

class EngineService : Service() {
    companion object {
        private const val CHANNEL_ID = "dockerdroid_engine"
        private const val NOTIFICATION_ID = 1001
        private const val INFO_REFRESH_MS = 15_000L
        const val ACTION_START = "com.github.yeicor.dockerdroid.action.START_ENGINE"
        const val ACTION_STOP = "com.github.yeicor.dockerdroid.action.STOP_ENGINE"
        const val ACTION_RESTART = "com.github.yeicor.dockerdroid.action.RESTART_ENGINE"
        const val ACTION_CONFIRM_STOP = "com.github.yeicor.dockerdroid.action.CONFIRM_STOP"
        const val EXTRA_CONFIRM_STOP = "com.github.yeicor.dockerdroid.extra.CONFIRM_STOP"

        fun start(ctx: Context) {
            val intent = Intent(ctx, EngineService::class.java).setAction(ACTION_START)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            } catch (_: Throwable) {
                // If the OS refuses a foreground service start, still try to run
                // the daemon while the activity remains alive.
                EngineController.startAsync()
            }
        }

        fun stop(ctx: Context) {
            val intent = Intent(ctx, EngineService::class.java).setAction(ACTION_STOP)
            try {
                ctx.startService(intent)
            } catch (_: Throwable) {
                EngineController.stopAsync()
            }
        }

        fun restart(ctx: Context) {
            val intent = Intent(ctx, EngineService::class.java).setAction(ACTION_RESTART)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            } catch (_: Throwable) {
                EngineController.restartAsync()
            }
        }
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val infoExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile
    private var stopping = false
    @Volatile
    private var destroyed = false
    private var infoFetchInFlight = false

    private val infoRefresh = object : Runnable {
        override fun run() {
            if (destroyed || stopping) return
            mainHandler.postDelayed(this, INFO_REFRESH_MS)
            val running = EngineController.status.value as? EngineStatus.Running ?: return
            if (infoFetchInFlight) return
            infoFetchInFlight = true
            infoExecutor.execute {
                val info = runCatching { EngineApi(running.handshake).info() }.getOrNull()
                if (info != null) EngineController.cachedInfo = info
                mainHandler.post {
                    infoFetchInFlight = false
                    if (destroyed || stopping || info == null) return@post
                    val current = EngineController.status.value
                    if (current is EngineStatus.Running &&
                        current.handshake.pid == running.handshake.pid &&
                        current.handshake.listenAddr == running.handshake.listenAddr
                    ) {
                        notifyStatus(current)
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        EngineController.init(applicationContext)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                val stopStartId = startId
                stopping = true
                mainHandler.removeCallbacks(infoRefresh)
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification("Stopping containers, dockerd and rootd…"),
                )
                executor.execute {
                    EngineController.stopBlocking()
                    mainHandler.post {
                        // A start command can arrive before this callback runs
                        // (for example backup/restore stopping and quickly
                        // restarting the engine). Don't tear down the newer
                        // start request, and use the stop's own startId so a
                        // later startService keeps the service alive.
                        if (destroyed || !stopping) return@post
                        stopForeground(true)
                        stopSelf(stopStartId)
                    }
                }
            }
            ACTION_RESTART -> {
                stopping = false
                mainHandler.removeCallbacks(infoRefresh)
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification("Restarting containers, dockerd and rootd…"),
                )
                executor.execute {
                    EngineController.stopBlocking()
                    EngineController.startBlocking()
                    val status = EngineController.status.value
                    mainHandler.post {
                        if (destroyed || stopping) return@post
                        notifyStatus(status)
                        if (status is EngineStatus.Running) {
                            mainHandler.removeCallbacks(infoRefresh)
                            mainHandler.postDelayed(infoRefresh, INFO_REFRESH_MS)
                        }
                    }
                }
            }
            else -> {
                stopping = false
                mainHandler.removeCallbacks(infoRefresh)
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(
                        "Starting rootd + real Docker daemon via su…",
                        showStopAction = true,
                    ),
                )
                executor.execute {
                    EngineController.startBlocking()
                    val status = EngineController.status.value
                    mainHandler.post {
                        if (destroyed || stopping) return@post
                        notifyStatus(status)
                        if (status is EngineStatus.Running) {
                            mainHandler.removeCallbacks(infoRefresh)
                            mainHandler.postDelayed(infoRefresh, INFO_REFRESH_MS)
                        }
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        destroyed = true
        stopping = true
        mainHandler.removeCallbacks(infoRefresh)
        EngineController.stopFast()
        executor.shutdownNow()
        infoExecutor.shutdownNow()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Container engine",
                NotificationManager.IMPORTANCE_LOW
            )
            ch.description = "Keeps rootd and the real Docker daemon (dockerd/containerd) running"
            nm.createNotificationChannel(ch)
        }
    }

    private fun pendingFlags(): Int =
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

    private fun notifyStatus(status: EngineStatus) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotificationFor(status))
    }

    private fun statusText(status: EngineStatus): String = when (status) {
        is EngineStatus.Running -> {
            val version = knownVersion(status.handshake.version)?.substringBefore(" (")
            val engineLabel = version?.let {
                if (it.startsWith("Docker", ignoreCase = true)) it else "Docker $it"
            }
            val info = EngineController.cachedInfo
            val summary = if (info != null) {
                val total = info.runningContainers + info.stoppedContainers
                "Running · ${info.runningContainers}/$total " +
                    "${if (total == 1) "container" else "containers"}"
            } else {
                "Running"
            }
            if (engineLabel != null) "$summary · $engineLabel" else summary
        }
        is EngineStatus.Error -> "Start failed · open app for diagnostics"
        is EngineStatus.Starting -> "Starting…"
        is EngineStatus.Stopping -> "Stopping…"
        EngineStatus.Stopped -> "Stopped"
    }

    private fun buildNotificationFor(status: EngineStatus): Notification = when (status) {
        is EngineStatus.Running -> buildNotification(
            statusText(status),
            showStopAction = true,
            showOpenCodeAction = true,
        )
        is EngineStatus.Starting -> buildNotification(statusText(status), showStopAction = true)
        is EngineStatus.Error -> buildNotification(statusText(status), showRetryAction = true)
        is EngineStatus.Stopping, EngineStatus.Stopped -> buildNotification(statusText(status))
    }

    private fun buildNotification(
        text: String,
        showStopAction: Boolean = false,
        showOpenCodeAction: Boolean = false,
        showRetryAction: Boolean = false,
    ): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }

        val launchFlags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        val contentIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java).apply {
                flags = launchFlags
            },
            pendingFlags(),
        )
        builder
            .setContentTitle("DockerDroid")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(contentIntent)
            .setSmallIcon(R.drawable.ic_stat_engine)
            .setColor(0xFF6CB6FF.toInt())
            .setCategory(Notification.CATEGORY_SERVICE)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setOngoing(true)

        if (showOpenCodeAction) {
            val openCodeIntent = Intent(this, MainActivity::class.java).apply {
                action = MainActivity.ACTION_SHORTCUT_OPENCODE
                data = Uri.parse("dockerdroid://opencode")
                flags = launchFlags
            }
            val openCodePending = PendingIntent.getActivity(this, 3, openCodeIntent, pendingFlags())
            val openCodeAction = Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat_code),
                "Assistant",
                openCodePending,
            ).build()
            builder.addAction(openCodeAction)
        }
        if (showRetryAction) {
            val retryIntent = Intent(this, EngineService::class.java).setAction(ACTION_START)
            val retryPending = PendingIntent.getForegroundService(this, 4, retryIntent, pendingFlags())
            val retryAction = Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat_retry),
                "Retry",
                retryPending,
            ).build()
            builder.addAction(retryAction)
        }
        if (showStopAction) {
            val stopIntent = Intent(this, MainActivity::class.java).apply {
                action = ACTION_CONFIRM_STOP
                data = Uri.parse("dockerdroid://stop-engine")
                putExtra(EXTRA_CONFIRM_STOP, true)
                flags = launchFlags
            }
            val stopPending = PendingIntent.getActivity(this, 2, stopIntent, pendingFlags())
            val stopAction = Notification.Action.Builder(
                Icon.createWithResource(this, R.drawable.ic_stat_stop),
                "Stop",
                stopPending,
            ).build()
            builder.addAction(stopAction)
        }
        return builder.build()
    }
}
