package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.subscription.SubscriptionFetcher.explain
import ru.avtoshield.vpn.subscription.SubscriptionFetcher.subscriptionId
import ru.avtoshield.vpn.subscription.SubscriptionParser

class SubscriptionErrorTest {
    @Test fun theSameLinkStaysTheSameDevice() {
        assertEquals(subscriptionId("https://example.org/sub/1"), subscriptionId(" https://example.org/sub/1 "))
        assertTrue(subscriptionId("https://example.org/sub/1") != subscriptionId("https://example.org/sub/2"))
        assertEquals(8, subscriptionId("https://example.org/sub/1").length)
    }

    @Test fun theProvidersOwnWordsAreShown() {
        val stub = "vless://00000000-0000-0000-0000-000000000000@0.0.0.0:1?type=tcp#" + java.net.URLEncoder.encode("Лимит устройств", "UTF-8")
        val parsed = SubscriptionParser.parse(stub, "s")
        assertTrue(parsed.servers.isEmpty())
        assertTrue("Лимит" in explain(200, parsed, limitReached = false, hwidSent = true))
    }

    @Test fun everyRefusalSaysWhatToDo() {
        assertTrue("лимит устройств" in explain(404, null, limitReached = true, hwidSent = true))
        assertTrue("ссылку" in explain(404, null, limitReached = false, hwidSent = true))
        assertTrue("позже" in explain(502, null, limitReached = false, hwidSent = true))
        val asked = SubscriptionParser.ParseOutcome(emptyList(), "Включите HWID", hwidRequired = true)
        assertTrue("включите переключатель" in explain(200, asked, limitReached = false, hwidSent = false))
        assertTrue("Включите HWID" in explain(200, asked, limitReached = false, hwidSent = true))
    }
}
