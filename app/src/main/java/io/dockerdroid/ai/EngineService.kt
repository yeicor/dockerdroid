package io.dockerdroid.ai

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import java.util.concurrent.Executors

class EngineService : Service() {
    companion object {
        private const val CHANNEL_ID = "dockerdroid_engine"
        private const val NOTIFICATION_ID = 1001
        const val ACTION_START = "io.dockerdroid.ai.action.START_ENGINE"
        const val ACTION_STOP = "io.dockerdroid.ai.action.STOP_ENGINE"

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
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onCreate() {
        super.onCreate()
        EngineController.init(applicationContext)
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification("Starting rootd + real Docker daemon via su…"))
        when (intent?.action) {
            ACTION_STOP -> {
                executor.execute {
                    EngineController.stopBlocking()
                    mainHandler.post {
                        stopForeground(true)
                        stopSelf()
                    }
                }
            }
            else -> {
                executor.execute {
                    EngineController.startBlocking()
                    val status = EngineController.status.value
                    val text = when (status) {
                        is EngineStatus.Running -> "Running · Docker ${status.handshake.version} · API ${status.handshake.listenAddr}"
                        is EngineStatus.Error -> "Engine failed to start · check root access and diagnostics in the app"
                        else -> "Starting…"
                    }
                    mainHandler.post {
                        val nm = getSystemService(NotificationManager::class.java)
                        nm.notify(NOTIFICATION_ID, buildNotification(text))
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        EngineController.stopFast()
        executor.shutdownNow()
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

    private fun buildNotification(text: String): Notification {
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle("DockerDroid AI")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
    }
}
