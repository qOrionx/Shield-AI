package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.model.EngineBackendKind
import ru.avtoshield.vpn.model.ServerTag
import ru.avtoshield.vpn.subscription.SubscriptionParser
import java.util.Base64

class SubscriptionParserTest {

    @Test
    fun `parses Happ JSON array with tags and deduplicates preferring specific name`() {
        val raw = """
            [
              {
                "remarks": "🌐 Авто",
                "outbounds": [
                  {
                    "protocol": "vless",
                    "settings": {"vnext": [{"address": "1.2.3.4", "port": 443, "users": [{"id": "11111111-1111-1111-1111-111111111111"}]}]}
                  }
                ]
              },
              {
                "remarks": "📱 Белые списки 1",
                "outbounds": [
                  {
                    "protocol": "vless",
                    "settings": {"vnext": [{"address": "1.2.3.4", "port": 443, "users": [{"id": "11111111-1111-1111-1111-111111111111"}]}]}
                  }
                ]
              },
              {
                "remarks": "🌐Авто | Gemini",
                "outbounds": [
                  {
                    "protocol": "trojan",
                    "settings": {"servers": [{"address": "5.6.7.8", "port": 443, "password": "pw"}]}
                  }
                ]
              },
              {
                "remarks": "Fast Hy2",
                "outbounds": [
                  {
                    "protocol": "hysteria2",
                    "settings": {"servers": [{"address": "9.9.9.9", "port": 443}]}
                  }
                ]
              }
            ]
        """.trimIndent()

        val outcome = SubscriptionParser.parse(raw, "sub1")
        assertEquals(3, outcome.servers.size)

        val wl = outcome.servers.first { it.address == "1.2.3.4" }
        assertEquals("📱 Белые списки 1", wl.label)
        assertTrue(ServerTag.WHITELIST in wl.tags)
        assertTrue(wl.supported)

        val gem = outcome.servers.first { it.address == "5.6.7.8" }
        assertTrue(ServerTag.GEMINI in gem.tags)
        assertTrue(ServerTag.AUTO in gem.tags)
        assertEquals("trojan", gem.protocol)

        val hy2 = outcome.servers.first { it.address == "9.9.9.9" }
        assertTrue(hy2.supported && hy2.udp)
    }

    @Test
    fun `detects HWID placeholder link`() {
        val rawLink = "vless://00000000-0000-0000-0000-000000000000@0.0.0.0:1?encryption=none#Включите отправку HWID"
        val b64 = Base64.getEncoder().encodeToString(rawLink.toByteArray())
        val outcome = SubscriptionParser.parse(b64, "sub1")
        assertTrue(outcome.servers.isEmpty())
        assertTrue(outcome.hwidRequired)
    }

    @Test
    fun `parses base64 list of vless trojan and shadowsocks`() {
        val ssUser = Base64.getEncoder().encodeToString("aes-256-gcm:secret".toByteArray())
        val rawList = listOf(
            "vless://aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa@10.20.30.40:443?security=reality&sni=example.com&pbk=PK&sid=01&type=tcp#Finland%20YouTube",
            "trojan://pass@20.30.40.50:443?sni=test.org#Germany",
            "ss://$ssUser@30.40.50.60:8388#Sweden"
        ).joinToString("\n")
        val b64 = Base64.getEncoder().encodeToString(rawList.toByteArray())
        val outcome = SubscriptionParser.parse(b64, "sub2")
        assertEquals(3, outcome.servers.size)
        assertTrue(ServerTag.YOUTUBE in outcome.servers[0].tags)
        assertTrue(outcome.servers[0].outboundJson.contains("realitySettings"))
        assertEquals("trojan", outcome.servers[1].protocol)
        assertEquals("shadowsocks", outcome.servers[2].protocol)
    }
}
