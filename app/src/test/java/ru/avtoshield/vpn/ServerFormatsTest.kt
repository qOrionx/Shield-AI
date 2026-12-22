package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.subscription.SubscriptionParser

/** Every protocol a subscription may bring, as a link and as settings of Xray. */
class ServerFormatsTest {
    private fun one(text: String): ServerEntry = SubscriptionParser.parse(text, "s").servers.single()

    @Test
    fun `hysteria as Xray writes it has an address and goes over UDP`() {
        val s = one("""[{"remarks":"LTE 1","outbounds":[{"tag":"proxy","protocol":"hysteria",
            "settings":{"version":2,"address":"a.example","port":33443},
            "streamSettings":{"network":"hysteria","security":"tls","hysteriaSettings":{"version":2,"auth":"pw"}}}]}]""")
        assertEquals("a.example" to 33443, s.address to s.port)
        assertTrue(s.supported && s.udp)
        assertEquals("Hysteria 2", SubscriptionParser.kindName(s))
    }

    @Test
    fun `servers saved by the old version are repaired without a new download`() {
        val old = ServerEntry("k", "LTE 1", "hysteria", outboundJson = """{"protocol":"hysteria","settings":{"address":"a.example","port":"443"}}""",
            subscriptionId = "s", supported = false, unsupportedReason = "Требуется адаптер Hysteria2/sing-box")
        val s = SubscriptionParser.derive(old)
        assertEquals("a.example" to 443, s.address to s.port)
        assertTrue(s.supported && s.udp && s.unsupportedReason.isEmpty() && s.key == "k")
    }

    @Test
    fun `links of every protocol are read`() {
        val list = SubscriptionParser.parse("""
            hysteria2://p%40ss@h_1.example:8443,9000-9010/?sni=x.example&obfs=salamander&obfs-password=m#%D0%93%D0%B5%D1%80%D0%BC%D0%B0%D0%BD%D0%B8%D1%8F
            hy2://pw@[2001:db8::1]:443?insecure=1#six
            wireguard://cHJpdmF0ZQ%3D%3D@w.example:51820?publickey=cHVi&address=10.0.0.2/32,fd00::2/128&reserved=1,2,3&mtu=1500#wg
            socks://dTpw@s.example:1080#sock
            tuic://id:pw@t.example:443?sni=x#tuic
        """.trimIndent(), "s").servers
        assertEquals(listOf("h_1.example" to 8443, "2001:db8::1" to 443, "w.example" to 51820, "s.example" to 1080, "t.example" to 443),
            list.map { it.address to it.port })
        assertEquals("Германия", list[0].label)
        assertEquals(listOf(true, true, true, false, false), list.map { it.udp })
        assertEquals(listOf(true, true, true, true, false), list.map { it.supported })
        assertTrue(""""mtu":1420""" in list[2].outboundJson && """"reserved":[1,2,3]""" in list[2].outboundJson)
        assertTrue(""""user":"u","pass":"p"""" in list[3].outboundJson)
        assertTrue("TUIC" in list[4].unsupportedReason)
    }

    @Test
    fun `kinds are told apart`() {
        fun kind(query: String) = one("vless://11111111-1111-1111-1111-111111111111@a.example:443?$query#x")
        assertEquals("VLESS · Reality", SubscriptionParser.kindName(kind("security=reality&sni=b.example&pbk=k&type=tcp")))
        assertEquals("VLESS · gRPC · TLS", SubscriptionParser.kindName(kind("security=tls&sni=b.example&type=grpc&serviceName=s")))
        assertFalse(kind("security=tls&type=xhttp&alpn=h2").udp)
        assertTrue(kind("security=tls&type=xhttp&alpn=h3").udp)
        val nameless = one("""[{"remarks":"x","outbounds":[{"protocol":"vless","settings":{"vnext":[{"address":"a.example","port":443,"users":[{"id":"1"}]}]},
            "streamSettings":{"network":"tcp","security":"reality","realitySettings":{"publicKey":"k","serverName":""}}}]}]""")
        assertTrue(!nameless.supported && "Reality" in nameless.unsupportedReason)
    }
}
