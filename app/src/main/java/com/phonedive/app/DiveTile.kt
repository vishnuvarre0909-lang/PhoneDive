package com.phonedive.app

import android.accessibilityservice.AccessibilityService
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService

/** Quick Settings tile: tap it and speak. Tap it during a task to stop. */
class DiveTile : TileService() {

    override fun onStartListening() {
        val running = DiveService.instance?.isRunning == true
        qsTile?.apply {
            state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            subtitle = when {
                running -> "Tap to stop"
                DiveService.instance == null -> "Set up"
                else -> "Tap and speak"
            }
            updateTile()
        }
    }

    override fun onClick() {
        if (isLocked) unlockAndRun { go() } else go()
    }

    private fun go() {
        val svc = DiveService.instance
        when {
            svc == null -> openApp()
            svc.isRunning -> { svc.stopTask(); onStartListening() }
            else -> {
                // Close the quick settings panel, then listen
                svc.performGlobalAction(
                    if (Build.VERSION.SDK_INT >= 31) AccessibilityService.GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE
                    else AccessibilityService.GLOBAL_ACTION_BACK
                )
                svc.listenNow(350)
            }
        }
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    private fun openApp() {
        val i = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(PendingIntent.getActivity(this, 0, i, PendingIntent.FLAG_IMMUTABLE))
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(i)
        }
    }
}
