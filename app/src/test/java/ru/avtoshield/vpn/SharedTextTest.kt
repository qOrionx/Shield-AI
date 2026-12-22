package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.subscription.SharedText
import ru.avtoshield.vpn.widget.WidgetInfo
import ru.avtoshield.vpn.widget.WidgetLook
import ru.avtoshield.vpn.widget.WidgetOptions

class SharedTextTest {
    @Test fun `subscription link is found inside a message`() {
        val found = SharedText.find("Ваша подписка активна!\nСсылка: https://sub.example.org/s/abc?x=1.\nПоддержка: https://t.me/help_bot")
        assertEquals(listOf("https://sub.example.org/s/abc?x=1"), found.subscriptions)
        assertEquals(0, found.serverCount)
    }

    @Test fun `servers win over links and keep names with spaces`() {
        val found = SharedText.find("Ваш сервер:\n vless://id@host.example:443?type=tcp#LTE 1 быстрый\ntrojan://p@h.example:443\nсайт https://example.org")
        assertEquals("vless://id@host.example:443?type=tcp#LTE 1 быстрый\ntrojan://p@h.example:443", found.servers)
        assertEquals(2, found.serverCount)
        assertTrue(found.subscriptions.isEmpty())
    }

    @Test fun `ordinary text gives nothing`() {
        assertTrue(SharedText.find("Привет, как дела? https://t.me/chat").empty)
        assertTrue(SharedText.find("").empty)
    }

    @Test fun `widget options survive saving and damage`() {
        val options = WidgetOptions(listOf(WidgetInfo.SPEED_UP, WidgetInfo.MODE), WidgetLook.GLASS)
        assertEquals(options, WidgetOptions.decode(options.encode()))
        assertEquals(WidgetOptions(emptyList()), WidgetOptions.decode(WidgetOptions(emptyList()).encode()))
        assertEquals(WidgetOptions(), WidgetOptions.decode("broken"))
    }
}
