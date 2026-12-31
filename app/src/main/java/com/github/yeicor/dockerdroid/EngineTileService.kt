package com.github.yeicor.dockerdroid

import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/**
 * Quick Settings tile: starts the Docker engine when inactive and opens the
 * app's Stop confirmation dialog when the engine is running.
 */
class EngineTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        EngineController.init(applicationContext)
        updateTile()
    }

    override fun onClick() {
        super.onClick()
        EngineController.init(applicationContext)
        when (EngineController.status.value) {
            is EngineStatus.Running, is EngineStatus.Starting -> {
                val intent = Intent(this, MainActivity::class.java).apply {
                    action = EngineService.ACTION_CONFIRM_STOP
                    putExtra(EngineService.EXTRA_CONFIRM_STOP, true)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_CLEAR_TOP or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP
                }
                @Suppress("DEPRECATION")
                startActivityAndCollapse(intent)
            }
            else -> {
                if (isLocked) {
                    unlockAndRun { EngineService.start(applicationContext) }
                } else {
                    EngineService.start(applicationContext)
                }
                updateTile()
            }
        }
    }

    private fun updateTile() {
        val tile = qsTile ?: return
        val status = EngineController.status.value
        val active = status is EngineStatus.Running || status is EngineStatus.Starting
        tile.state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        val summary = when (status) {
            is EngineStatus.Running -> "Running"
            is EngineStatus.Starting -> "Starting"
            is EngineStatus.Stopping -> "Stopping"
            is EngineStatus.Error -> "Error"
            EngineStatus.Stopped -> "Stopped"
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = summary
        }
        tile.contentDescription = if (active) {
            "DockerDroid engine $summary"
        } else {
            "Start DockerDroid engine"
        }
        tile.updateTile()
    }
}
