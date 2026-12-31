package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.engine.Release
import ru.avtoshield.vpn.ui.NewsLine
import ru.avtoshield.vpn.ui.stories.Scene
import ru.avtoshield.vpn.ui.servers
import ru.avtoshield.vpn.ui.speed
import ru.avtoshield.vpn.widget.ServerName
import java.io.File

class NewsTest {
    @Test fun `every point of this version has a picture of its own and a short title`() {
        val lines = Release.changes(File("src/main/res/raw/news.txt").readText()).map(NewsLine::of)
        assertEquals(listOf(Scene.ADDRESS, Scene.SPEED, Scene.REPORT), lines.map { it.scene })
        assertTrue(lines.all { it.title.length <= 30 && it.text.isNotBlank() })
    }

    @Test fun `a point without a title is shown whole`() {
        val line = NewsLine.of("Серверы проверяются быстрее, и рабочий находится сразу после смены сети, даже ночью")
        assertEquals("", line.text)
        assertEquals(Scene.SPEED, line.scene)
    }

    @Test fun `a point about something else gets the calm picture`() = assertEquals(Scene.CALM, NewsLine.of("Разное. Мелочи.").scene)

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
