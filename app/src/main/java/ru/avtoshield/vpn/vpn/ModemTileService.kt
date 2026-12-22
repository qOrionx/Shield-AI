package ru.avtoshield.vpn.vpn

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import ru.avtoshield.vpn.AvtoShieldApp
import ru.avtoshield.vpn.engine.ModemTuner
import kotlin.concurrent.thread

/** Looks for the fastest LTE band where the phone is now. */
class ModemTileService : TileService() {
    private val modem get() = (application as AvtoShieldApp).modem
    private var watching: Job? = null

    override fun onStartListening() {
        thread(name = "modem-state") { modem.refresh() }
        watching = CoroutineScope(Dispatchers.Main).launch { modem.state.collect(::show) }
    }

    override fun onStopListening() { watching?.cancel() }

    override fun onClick() {
        thread(name = "modem") { modem.search() }
    }

    private fun show(state: ModemTuner.State) {
        val tile = qsTile ?: return
        tile.state = if (state.searching || state.locked > 0) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.subtitle = when {
            state.searching -> "Ищу, до минуты"
            state.locked > 0 -> state.bands.firstOrNull { it.number == state.locked }
                ?.let { "${it.megahertz ?: it.number} МГц, ${it.mbps.toInt()} Мбит/с" } ?: "Диапазон ${state.locked}"
            else -> "Все диапазоны"
        }
        tile.updateTile()
    }

    companion object {
        /** The tile is offered only on phones where it can work. */
        fun offer(context: Context, available: Boolean) = context.packageManager.setComponentEnabledSetting(
            ComponentName(context, ModemTileService::class.java),
            if (available) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP)
    }
}
