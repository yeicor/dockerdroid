package com.github.yeicor.dockerdroid

import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.TileService

/** Keeps Android surfaces (widget, Quick Settings tile) in sync with engine state. */
object EngineIntegrations {
    private val mainHandler = Handler(Looper.getMainLooper())

    fun notifyStatusChanged(context: Context) {
        val ctx = context.applicationContext
        EngineWidgetProvider.requestRefresh(ctx)
        mainHandler.post {
            runCatching {
                TileService.requestListeningState(
                    ctx,
                    ComponentName(ctx, EngineTileService::class.java),
                )
            }
        }
    }
}
