package ru.avtoshield.vpn.widget

import android.content.Context

enum class WidgetInfo(val title: String, val caption: String) {
    TIME("Время подключения", "Время"), SPEED_DOWN("Скорость приёма", "Приём"), SPEED_UP("Скорость отдачи", "Отдача"),
    TRAFFIC("Трафик за сеанс", "Трафик"), LATENCY("Задержка сервера", "Задержка"), MODE("Белые списки", "Списки"), NETWORK("Сеть", "Сеть");

    val live get() = this == SPEED_DOWN || this == SPEED_UP || this == TRAFFIC
}

enum class WidgetLook(val title: String) { DARK("Тёмный"), GLASS("Прозрачный"), WALLPAPER("Под обои") }

data class WidgetOptions(
    val shown: List<WidgetInfo> = listOf(WidgetInfo.TIME, WidgetInfo.SPEED_DOWN, WidgetInfo.SPEED_UP, WidgetInfo.TRAFFIC, WidgetInfo.LATENCY, WidgetInfo.MODE, WidgetInfo.NETWORK),
    val look: WidgetLook = WidgetLook.DARK
) {
    fun encode() = look.name + "|" + shown.joinToString(",") { it.name }

    companion object {
        fun decode(text: String?): WidgetOptions {
            val parts = text?.split('|')?.takeIf { it.size == 2 } ?: return WidgetOptions()
            return WidgetOptions(
                parts[1].split(',').mapNotNull { name -> WidgetInfo.entries.find { it.name == name } }.distinct(),
                WidgetLook.entries.find { it.name == parts[0] } ?: WidgetLook.DARK
            )
        }

        private fun prefs(context: Context) = context.getSharedPreferences("widgets", Context.MODE_PRIVATE)
        fun of(context: Context, id: Int) = decode(prefs(context).getString("$id", null))
        fun save(context: Context, id: Int, value: WidgetOptions) = prefs(context).edit().putString("$id", value.encode()).apply()
        fun forget(context: Context, ids: IntArray) = prefs(context).edit().apply { ids.forEach { remove("$it") } }.apply()
    }
}
