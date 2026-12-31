package com.github.yeicor.dockerdroid

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.widget.RemoteViews
import java.util.concurrent.Executors

/**
 * Home-screen widget with live engine state and one-tap access to start/stop,
 * the Assistant and the SAF file browser. Stop still routes through the in-app
 * confirmation dialog so the widget cannot silently kill running containers.
 */
class EngineWidgetProvider : AppWidgetProvider() {
    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray,
    ) {
        refreshAll(context)
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        if (intent.action == ACTION_REFRESH_WIDGET) {
            refreshAll(context)
        }
    }

    companion object {
        const val ACTION_REFRESH_WIDGET = "com.github.yeicor.dockerdroid.action.REFRESH_WIDGET"

        private val executor = Executors.newSingleThreadExecutor()
        private val mainHandler = Handler(Looper.getMainLooper())
        private val pendingFlags =
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        private val launchFlags =
            Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP

        private val okColor = 0xFF8CE99A.toInt()
        private val warnColor = 0xFFFFD43B.toInt()
        private val errorColor = 0xFFFF8A80.toInt()
        private val dimColor = 0xFF9FB3C8.toInt()

        fun requestRefresh(context: Context) {
            val ctx = context.applicationContext
            try {
                ctx.sendBroadcast(
                    Intent(ctx, EngineWidgetProvider::class.java).setAction(ACTION_REFRESH_WIDGET)
                )
            } catch (_: Exception) {
                // Best-effort refresh; the widget updates on its next cycle.
            }
        }

        private fun refreshAll(context: Context) {
            val ctx = context.applicationContext
            val manager = AppWidgetManager.getInstance(ctx)
            val ids = manager.getAppWidgetIds(ComponentName(ctx, EngineWidgetProvider::class.java))
            if (ids.isEmpty()) return

            val status = EngineController.status.value
            val cached = EngineController.cachedInfo
            render(ctx, manager, ids, status, cached)

            val running = status as? EngineStatus.Running ?: return
            executor.execute {
                val info = runCatching { EngineApi(running.handshake).info() }.getOrNull() ?: return@execute
                EngineController.cachedInfo = info
                mainHandler.post {
                    val current = EngineController.status.value
                    if (current is EngineStatus.Running &&
                        current.handshake.pid == running.handshake.pid &&
                        current.handshake.listenAddr == running.handshake.listenAddr
                    ) {
                        val latestIds = manager.getAppWidgetIds(
                            ComponentName(ctx, EngineWidgetProvider::class.java)
                        )
                        if (latestIds.isNotEmpty()) {
                            render(ctx, manager, latestIds, current, info)
                        }
                    }
                }
            }
        }

        private fun render(
            context: Context,
            manager: AppWidgetManager,
            ids: IntArray,
            status: EngineStatus,
            info: EngineInfo?,
        ) {
            val label: String
            val summary: String
            val color: Int
            when (status) {
                is EngineStatus.Running -> {
                    label = "Running"
                    color = okColor
                    summary = if (info != null) {
                        val total = info.runningContainers + info.stoppedContainers
                        "${info.runningContainers}/$total " +
                            "${if (total == 1) "container" else "containers"} · " +
                            "${formatCount(info.images, "image")} · ${formatCount(info.volumes, "volume")}"
                    } else {
                        "Engine running · tap for details"
                    }
                }
                is EngineStatus.Starting -> {
                    label = "Starting…"
                    color = warnColor
                    summary = "Starting rootd + dockerd…"
                }
                is EngineStatus.Stopping -> {
                    label = "Stopping…"
                    color = warnColor
                    summary = "Stopping containers and daemon…"
                }
                is EngineStatus.Error -> {
                    label = "Error"
                    color = errorColor
                    summary = "Start failed · open app for diagnostics"
                }
                EngineStatus.Stopped -> {
                    label = "Stopped"
                    color = dimColor
                    summary = "Tap Start to launch the Docker engine"
                }
            }

            val views = RemoteViews(context.packageName, R.layout.widget_engine)
            views.setTextViewText(R.id.widget_status, label)
            views.setTextColor(R.id.widget_status, color)
            views.setTextColor(R.id.widget_dot, color)
            views.setTextViewText(R.id.widget_summary, summary)
            views.setOnClickPendingIntent(R.id.widget_root, openAppPending(context))
            views.setOnClickPendingIntent(R.id.widget_opencode, openCodePending(context))
            views.setOnClickPendingIntent(R.id.widget_files, browseFilesPending(context))

            when (status) {
                is EngineStatus.Running, is EngineStatus.Starting -> {
                    views.setTextViewText(R.id.widget_toggle, "Stop")
                    views.setOnClickPendingIntent(R.id.widget_toggle, stopConfirmPending(context))
                }
                is EngineStatus.Stopping -> {
                    views.setTextViewText(R.id.widget_toggle, "Stopping…")
                    views.setOnClickPendingIntent(R.id.widget_toggle, openAppPending(context))
                }
                else -> {
                    views.setTextViewText(R.id.widget_toggle, "Start")
                    views.setOnClickPendingIntent(R.id.widget_toggle, startEnginePending(context))
                }
            }
            ids.forEach { id -> manager.updateAppWidget(id, views) }
        }

        private fun openAppPending(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply { flags = launchFlags }
            return PendingIntent.getActivity(context, 20, intent, pendingFlags)
        }

        private fun openCodePending(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                action = MainActivity.ACTION_SHORTCUT_OPENCODE
                flags = launchFlags
            }
            return PendingIntent.getActivity(context, 21, intent, pendingFlags)
        }

        private fun browseFilesPending(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                action = MainActivity.ACTION_SHORTCUT_BROWSE_FILES
                flags = launchFlags
            }
            return PendingIntent.getActivity(context, 22, intent, pendingFlags)
        }

        private fun stopConfirmPending(context: Context): PendingIntent {
            val intent = Intent(context, MainActivity::class.java).apply {
                action = EngineService.ACTION_CONFIRM_STOP
                putExtra(EngineService.EXTRA_CONFIRM_STOP, true)
                flags = launchFlags
            }
            return PendingIntent.getActivity(context, 23, intent, pendingFlags)
        }

        private fun startEnginePending(context: Context): PendingIntent {
            val intent = Intent(context, EngineService::class.java)
                .setAction(EngineService.ACTION_START)
            return PendingIntent.getForegroundService(context, 24, intent, pendingFlags)
        }
    }
}
