package ru.avtoshield.vpn.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.os.SystemClock
import android.util.SizeF
import android.view.View
import android.widget.RemoteViews
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import ru.avtoshield.vpn.AvtoShieldApp
import ru.avtoshield.vpn.MainActivity
import ru.avtoshield.vpn.R
import ru.avtoshield.vpn.model.NetworkMode
import ru.avtoshield.vpn.ui.volume
import ru.avtoshield.vpn.vpn.AvtoShieldVpnService
import ru.avtoshield.vpn.vpn.VpnState

/** One widget for every size: the launcher picks the layout that fits, so resizing needs no work on our side. */
class ShieldWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = ids.forEach { WidgetUpdater.restart(context, it) }
    override fun onAppWidgetOptionsChanged(context: Context, manager: AppWidgetManager, id: Int, options: Bundle) =
        WidgetUpdater.show(context, intArrayOf(id))
    override fun onDeleted(context: Context, ids: IntArray) = WidgetOptions.forget(context, ids)
}

/** What a widget shows. Equal snapshots are never drawn twice. */
data class WidgetData(
    val state: VpnState = VpnState.OFF, val server: String = "", val sinceMs: Long = 0L, val latencyMs: Long = 0L,
    val hasServers: Boolean = true, val whitelist: Boolean = false, val network: String = "", val down: String = "0 Б/с", val up: String = "0 Б/с", val total: String = "0 Б"
) {
    fun value(info: WidgetInfo) = when (info) {
        WidgetInfo.TIME -> ""
        WidgetInfo.SPEED_DOWN -> down
        WidgetInfo.SPEED_UP -> up
        WidgetInfo.TRAFFIC -> total
        WidgetInfo.LATENCY -> if (latencyMs > 0) "$latencyMs мс" else "—"
        WidgetInfo.MODE -> if (whitelist) "Белые" else "Нет"
        WidgetInfo.NETWORK -> network.removeSuffix(" сеть").ifBlank { "—" }
    }

    /** The value where there is no room for a caption. */
    fun brief(info: WidgetInfo) = when (info) {
        WidgetInfo.SPEED_DOWN -> "↓ $down"
        WidgetInfo.SPEED_UP -> "↑ $up"
        WidgetInfo.MODE -> if (whitelist) "Белые списки" else "Без списков"
        else -> value(info)
    }
}

object WidgetUpdater {
    private const val LIVE_MS = 3_000L
    private val changed = kotlinx.coroutines.flow.MutableStateFlow(0)
    private val drawn = HashMap<Int, Pair<WidgetData, WidgetOptions>>()

    private fun ids(context: Context) =
        AppWidgetManager.getInstance(context).getAppWidgetIds(ComponentName(context, ShieldWidget::class.java))

    @OptIn(FlowPreview::class)
    fun watch(app: AvtoShieldApp, scope: CoroutineScope) {
        scope.launch {
            val brain = app.brain
            combine(brain.connection.state, brain.activeServer, brain.networkMode, brain.networkLabel,
                merge(changed, brain.servers.map { brain.hasServers }.distinctUntilChanged())) { state, _, _, _, _ -> state }
                .debounce(150)
                .collectLatest { state ->
                    val ids = ids(app)
                    if (ids.isEmpty()) return@collectLatest
                    var data = snapshot(app)
                    draw(app, ids, data)
                    // Speed is refreshed only while somebody may see it.
                    if (!state.active || ids.none { id -> WidgetOptions.of(app, id).shown.any { it.live } }) return@collectLatest
                    val power = app.getSystemService(PowerManager::class.java)
                    var before = app.goCore.traffic()
                    var at = SystemClock.elapsedRealtime()
                    while (true) {
                        delay(LIVE_MS)
                        if (!power.isInteractive) continue
                        val now = SystemClock.elapsedRealtime()
                        val current = app.goCore.traffic()
                        fun rate(bytes: Long) = volume(bytes.coerceAtLeast(0) * 1000 / (now - at).coerceAtLeast(1)) + "/с"
                        data = snapshot(app).copy(down = rate(current.first - before.first), up = rate(current.second - before.second),
                            total = volume(current.first + current.second))
                        before = current
                        at = now
                        draw(app, ids(app), data)
                    }
                }
        }
    }

    fun show(context: Context, ids: IntArray) {
        val app = context.applicationContext as? AvtoShieldApp ?: return
        synchronized(drawn) { ids.forEach { drawn.remove(it) } }
        draw(app, ids, snapshot(app))
    }

    /** A new widget or new contents: whether the speed must be measured is decided again. */
    fun restart(context: Context, id: Int) {
        show(context, intArrayOf(id))
        changed.value++
    }

    fun snapshot(app: AvtoShieldApp): WidgetData {
        val brain = app.brain
        val state = brain.connection.state.value
        val server = brain.activeServer.value
        val bytes = if (state.active) app.goCore.traffic().let { it.first + it.second } else 0L
        return WidgetData(state, server?.label.orEmpty().trim(), brain.connection.sinceMs, server?.let { brain.latencyOf(it) } ?: 0L,
            brain.hasServers, brain.networkMode.value == NetworkMode.WHITELIST, brain.networkLabel.value, total = volume(bytes))
    }

    private fun draw(context: Context, ids: IntArray, data: WidgetData) {
        val manager = AppWidgetManager.getInstance(context)
        for (id in ids) {
            val options = WidgetOptions.of(context, id)
            // Values that this widget does not show must not cause a redraw.
            val seen = data.copy(
                down = if (WidgetInfo.SPEED_DOWN in options.shown) data.down else "",
                up = if (WidgetInfo.SPEED_UP in options.shown) data.up else "",
                total = if (WidgetInfo.TRAFFIC in options.shown) data.total else "",
                latencyMs = if (WidgetInfo.LATENCY in options.shown) data.latencyMs else 0L
            )
            synchronized(drawn) { if (drawn.put(id, seen to options) == seen to options) null else id } ?: continue
            manager.updateAppWidget(id, views(context, id, data, options, manager.getAppWidgetOptions(id)))
        }
    }

    private fun views(context: Context, id: Int, data: WidgetData, options: WidgetOptions, box: Bundle): RemoteViews {
        // The launcher tells the real sizes, usually one: only what is seen is built and sent.
        val told = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            box.getParcelableArrayList(AppWidgetManager.OPTION_APPWIDGET_SIZES, SizeF::class.java) else null
        val shapes = when {
            !told.isNullOrEmpty() -> told.map { WidgetShape.fitting(it.width, it.height) }.distinct()
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> WidgetShape.entries
            else -> listOf(WidgetShape.fitting(box.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, 200).toFloat(),
                box.getInt(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, 110).toFloat()))
        }
        if (shapes.size == 1 || Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return build(context, shapes.first(), data, options, id)
        return RemoteViews(shapes.associate { SizeF(it.width, it.height) to build(context, it, data, options, id) })
    }

    fun build(context: Context, shape: WidgetShape, data: WidgetData, options: WidgetOptions, id: Int): RemoteViews {
        val v = RemoteViews(context.packageName, shape.layout)
        val on = data.state.active
        val busy = data.state == VpnState.STARTING || data.state == VpnState.STOPPING || data.state == VpnState.SEARCHING || data.state == VpnState.RECOVERING
        val wallpaper = options.look == WidgetLook.WALLPAPER && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
        val accent = when {
            data.state == VpnState.ERROR -> 0xFFFF8594.toInt()
            busy -> 0xFFFFCA78.toInt()
            on -> if (wallpaper) context.getColor(android.R.color.system_accent1_200) else 0xFF57E6C1.toInt()
            else -> 0xFF3A4F59.toInt()
        }
        v.setInt(R.id.w_circle, "setColorFilter", accent)
        v.setInt(R.id.w_power, "setColorFilter", if (on || busy || data.state == VpnState.ERROR) 0xFF0B1317.toInt() else 0xFFF1F5F9.toInt())
        if (shape != WidgetShape.BUTTON) v.setInt(R.id.w_root, "setBackgroundResource", when (options.look) {
            WidgetLook.DARK -> R.drawable.widget_bg_dark
            WidgetLook.GLASS -> R.drawable.widget_bg_glass
            WidgetLook.WALLPAPER -> R.drawable.widget_bg_wallpaper
        })

        val time = WidgetInfo.TIME in options.shown && on && data.sinceMs > 0
        val name = ServerName.of(data.server)
        v.setTextViewText(R.id.w_server, if (!on) "АвтоЩит" else if (data.server.isBlank()) "Напрямую" else name.short)
        val place = if (on) name.place else ""
        v.setTextViewText(R.id.w_place, place)
        v.setViewVisibility(R.id.w_place, if (place.isBlank()) View.GONE else View.VISIBLE)
        v.setTextViewText(R.id.w_state, data.state.title(data.hasServers))
        // Where there is a single line for both, the clock itself says that the VPN is on.
        v.setViewVisibility(R.id.w_state, if (shape.narrow && time && !busy && data.hasServers) View.GONE else View.VISIBLE)
        v.setTextColor(R.id.w_state, if (on || busy || data.state == VpnState.ERROR) accent else 0xFFA6BAC4.toInt())
        v.setViewVisibility(R.id.w_time, if (time && !(shape.narrow && busy)) View.VISIBLE else View.GONE)
        // Android itself moves the clock, no updates are needed for it.
        v.setChronometer(R.id.w_time, if (time) data.sinceMs else SystemClock.elapsedRealtime(), null, time)

        val cells = options.shown.filter { it != WidgetInfo.TIME }.take(shape.cells)
        for (i in 0 until shape.cells) {
            val info = cells.getOrNull(i)
            v.setViewVisibility(if (shape.captions) CELLS[i] else VALUES[i], if (info == null) View.GONE else View.VISIBLE)
            if (info == null) continue
            if (shape.captions) v.setTextViewText(LABELS[i], info.caption)
            v.setTextViewText(VALUES[i], when {
                !on -> if (shape.captions) "—" else ""
                shape.captions -> data.value(info)
                else -> data.brief(info)
            })
        }
        ROWS.take((shape.cells + shape.columns - 1) / shape.columns).forEachIndexed { i, row ->
            v.setViewVisibility(row, if (cells.size > i * shape.columns && (on || shape.captions)) View.VISIBLE else View.GONE)
        }

        v.setOnClickPendingIntent(R.id.w_button, toggle(context, on || data.state == VpnState.STARTING))
        if (shape != WidgetShape.BUTTON) v.setOnClickPendingIntent(R.id.w_root, open(context))
        return v
    }

    private val ROWS = listOf(R.id.w_row1, R.id.w_row2, R.id.w_row3)
    private val CELLS = listOf(R.id.w_cell1, R.id.w_cell2, R.id.w_cell3, R.id.w_cell4, R.id.w_cell5, R.id.w_cell6)
    private val LABELS = listOf(R.id.w_label1, R.id.w_label2, R.id.w_label3, R.id.w_label4, R.id.w_label5, R.id.w_label6)
    private val VALUES = listOf(R.id.w_value1, R.id.w_value2, R.id.w_value3, R.id.w_value4, R.id.w_value5, R.id.w_value6)

    private const val FLAGS = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT

    private fun open(context: Context) = PendingIntent.getActivity(context, 10, Intent(context, MainActivity::class.java), FLAGS)

    private fun toggle(context: Context, on: Boolean): PendingIntent {
        val service = Intent(context, AvtoShieldVpnService::class.java)
        return when {
            on -> PendingIntent.getService(context, 11, service.setAction(AvtoShieldVpnService.ACTION_STOP), FLAGS)
            AvtoShieldVpnService.consent(context) != null -> open(context)
            else -> PendingIntent.getForegroundService(context, 12, service.setAction(AvtoShieldVpnService.ACTION_START), FLAGS)
        }
    }
}
