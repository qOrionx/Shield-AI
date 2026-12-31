package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.engine.Release
import ru.avtoshield.vpn.ui.NewsLine
import ru.avtoshield.vpn.ui.servers
import ru.avtoshield.vpn.ui.speed
import ru.avtoshield.vpn.widget.ServerName
import java.io.File

class NewsTest {
    @Test fun `every point of this version has its own picture and a short title`() {
        val lines = Release.changes(File("src/main/res/raw/news.txt").readText()).map(NewsLine::of)
        assertEquals(listOf(R.drawable.news_repair, R.drawable.news_revive, R.drawable.news_servers, R.drawable.news_network, R.drawable.news_look, R.drawable.news_notice, R.drawable.news_bugs),
            lines.map { it.icon })
        assertTrue(lines.all { it.title.length <= 30 && it.text.isNotBlank() })
    }

    @Test fun `a point without a title is shown whole`() {
        val line = NewsLine.of("Серверы проверяются быстрее, и рабочий находится сразу после смены сети, даже ночью")
        assertEquals("", line.text)
        assertEquals(R.drawable.news_speed, line.icon)
    }

    @Test fun `pictures follow the meaning`() {
        assertEquals(R.drawable.news_lists, NewsLine.of("Белые списки. Щит замечает их быстрее.").icon)
        assertEquals(R.drawable.news_speed, NewsLine.of("Видео грузится быстрее. Меньше пауз.").icon)
        assertEquals(R.drawable.news_new, NewsLine.of("Разное. Мелочи.").icon)
    }

    @Test fun `speed is told in megabits`() {
        assertEquals("0 Мбит/с", speed(0))
        assertEquals("1,6 Мбит/с", speed(200_000))
        assertEquals("80 Мбит/с", speed(10_000_000))
    }

    @Test fun `servers are counted in Russian`() =
        assertEquals(listOf("1 сервер", "3 сервера", "11 серверов", "29 серверов", "122 сервера"), listOf(1, 3, 11, 29, 122).map(::servers))

    @Test fun `a server is called by its country`() {
        assertEquals("Швеция", ServerName.land("🇸🇪 ⚡ ⭐ LTE 1"))
        assertEquals("Мой сервер", ServerName.land("Мой сервер"))
    }
}
