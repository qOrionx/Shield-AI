package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.widget.ServerName
import ru.avtoshield.vpn.widget.WidgetShape

class WidgetTest {
    @Test fun theDistinctivePartOfTheNameGoesFirst() {
        assertEquals(ServerName("🇸🇪 LTE 12", "Швеция  🎮⚡\uFE0F⭐\uFE0F"), ServerName.of("🇸🇪 🎮 ⚡ ⭐ LTE 12"))
        assertEquals(ServerName("Автосервер | Медленный! #6", "🌐"), ServerName.of("🌐 Автосервер | Медленный! #6"))
        assertEquals(ServerName("🇱🇹 Wi-Fi", "Литва  🏠"), ServerName.of("🇱🇹 🏠 Wi-Fi"))
        assertEquals(ServerName("🇪🇪 Эстония 3", ""), ServerName.of("🇪🇪 Эстония 3"))
        assertEquals("🇩🇪 Германия", ServerName.of("🇩🇪").short)
        assertEquals("⚡", ServerName.of("⚡").short)
        assertEquals("Plain", ServerName.of("Plain").short)
    }

    @Test fun everySizeGetsTheRichestLayoutThatFits() {
        assertEquals(WidgetShape.LARGE, WidgetShape.fitting(316f, 320f))
        assertEquals(WidgetShape.BIG_WIDE, WidgetShape.fitting(316f, 200f))
        assertEquals(WidgetShape.CARD, WidgetShape.fitting(316f, 110f))
        assertEquals(WidgetShape.STRIP_WIDE, WidgetShape.fitting(316f, 64f))
        assertEquals(WidgetShape.TOWER, WidgetShape.fitting(150f, 300f))
        assertEquals(WidgetShape.BUTTON, WidgetShape.fitting(20f, 20f))
    }
}
