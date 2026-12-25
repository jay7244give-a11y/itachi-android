package com.itachi.android.hands

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.itachi.android.ItachiApp
import com.itachi.android.MainActivity

/**
 * Innovation #1: Android Quick Settings Tile so the user can summon ITACHI Cockpit from
 * the notification shade over any app without running a 24/7 overlay service.
 */
class ItachiTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val halted = runCatching { (application as? ItachiApp)?.container?.guardian?.isHalted == true }.getOrDefault(false)
        qsTile?.let { tile ->
            tile.state = if (halted) Tile.STATE_INACTIVE else Tile.STATE_ACTIVE
            tile.label = if (halted) "ITACHI (已急停)" else "ITACHI 驾驶舱"
            tile.updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        val intent = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(this, 101, intent, PendingIntent.FLAG_IMMUTABLE)
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }
}
