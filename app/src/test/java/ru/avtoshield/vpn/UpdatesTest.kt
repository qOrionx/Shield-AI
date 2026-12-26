package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.engine.Release

class UpdatesTest {
    private fun answer(name: String, url: String) = """{"tag_name":"v0.3.0-beta","body":"## Что нового\r\n\r\n- **Игры** грузятся, [подробнее](https://x.y/z)\r\n<img src=\"a\">\r\n- `Ещё`",
        "assets":[{"name":"notes.txt","browser_download_url":"https://github.com/a"},
        {"name":"$name","size":42,"digest":"sha256:AB12","browser_download_url":"$url"}]}"""

    @Test
    fun `reads what GitHub says about the release`() {
        val url = "https://github.com/qOrionx/Shield-AI/releases/download/v0.3.0-beta/Shield-AI.apk"
        val release = Release.parse(answer("Shield-AI.apk", url))!!
        assertEquals(Release("0.3.0-beta", "Что нового\n\n• Игры грузятся, подробнее\n• Ещё", url, 42, "ab12"), release)
        assertNull(Release.parse(answer("other.apk", url)), "a release without the application")
        assertNull(Release.parse(answer("Shield-AI.apk", "http://example.com/Shield-AI.apk")), "a file from elsewhere")
        for (wrong in listOf("", "Not Found", "{}", """{"message":"API rate limit exceeded"}""")) assertNull(Release.parse(wrong))
    }

    @Test
    fun `offers only what is newer`() {
        for ((found, installed) in listOf("0.2.1-beta" to "0.2.0-beta", "0.10.0" to "0.9.1", "0.3.0" to "0.3.0-beta", "1.0" to "0.9.9")) {
            assertTrue(Release.isNewer(found, installed), "$found after $installed")
            assertFalse(Release.isNewer(installed, found), "$installed after $found")
        }
        assertFalse(Release.isNewer("0.2.0-beta", "0.2.0-beta"))
    }
}
