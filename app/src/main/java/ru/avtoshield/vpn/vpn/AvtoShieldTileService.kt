package ru.avtoshield.vpn.vpn

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import ru.avtoshield.vpn.AvtoShieldApp
import ru.avtoshield.vpn.MainActivity

class AvtoShieldTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        val app = application as AvtoShieldApp
        val running = app.brain.vpnRunning.value
        if (running) {
            startService(Intent(this, AvtoShieldVpnService::class.java).setAction(AvtoShieldVpnService.ACTION_STOP))
        } else {
            val prep = AvtoShieldVpnService.consent(this)
            if (prep != null) {
                val main = Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    val pi = PendingIntent.getActivity(this, 0, main, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                    startActivityAndCollapse(pi)
                } else {
                    // The PendingIntent overload is only available from API 34.
                    @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
                    startActivityAndCollapse(main)
                }
            } else {
                startForegroundService(Intent(this, AvtoShieldVpnService::class.java).setAction(AvtoShieldVpnService.ACTION_START))
            }
        }
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val app = application as AvtoShieldApp
        val running = app.brain.vpnRunning.value
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = app.brain.connection.state.value.title(app.brain.hasServers)
        tile.updateTile()
    }
}
