package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.engine.*
import java.io.File
import java.security.KeyPairGenerator
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import java.util.zip.InflaterInputStream
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class ReportsTest {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    private val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ReportSeal.raw(pair.public as ECPublicKey))
    private val box = "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4"

    private fun open(letter: String): ByteArray {
        val all = Base64.getUrlDecoder().decode(letter)
        val sender = all.copyOfRange(0, 65)
        val secret = KeyAgreement.getInstance("ECDH").run {
            init(pair.private); doPhase(ReportSeal.publicKey(Base64.getUrlEncoder().withoutPadding().encodeToString(sender)), true); generateSecret()
        }
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(Cipher.DECRYPT_MODE, SecretKeySpec(ReportSeal.derive(secret, sender), "AES"), GCMParameterSpec(128, all, 65, 12))
            doFinal(all, 77, all.size - 77)
        }
    }

    private fun unpack(bytes: ByteArray) = InflaterInputStream(bytes.inputStream(), Inflater(true)).bufferedReader().readText()

    @Test fun `an invitation is found among the words of a message`() {
        assertEquals(ReportInvite(box, key), ReportInvite.find("Привет! Скопируй всё:\nshield-report:1:$box:$key\nСпасибо"))
        assertNull(ReportInvite.find("https://example.com/sub"))
        assertNull(ReportInvite.find("shield-report:1:$box:" + "A".repeat(87)))
    }

    @Test fun `only the owner of the key reads the letter`() {
        val text = "связь вернулась через 4 с"
        val letter = ReportSeal.close(text.toByteArray(), key)
        assertEquals(text, String(open(letter)))
        assertNotEquals(letter, ReportSeal.close(text.toByteArray(), key))
        assertThrows(Exception::class.java) { open(letter.dropLast(6) + "AAAAAA") }
    }

    @Test fun `a confirmation is believed only with the signature of the computer`() {
        val sign = Base64.getUrlEncoder().withoutPadding().encodeToString(java.security.Signature.getInstance("SHA256withECDSA").run {
            initSign(pair.private); update("ab12 7".toByteArray()); sign()
        })
        assertTrue(ReportSeal.signed("ab12 7", sign, key))
        assertFalse(ReportSeal.signed("ab12 8", sign, key))
        assertFalse(ReportSeal.signed("ab12 7", "AAAA", key))
    }

    @Test fun `a setting is not kept as two different things`() {
        // Android stops the application when a number is read as a yes or no.
        val source = java.io.File("src/main/java/ru/avtoshield/vpn/engine/Reports.kt").readText()
        val kinds = Regex("(?:get|put)(Boolean|Long|String|Int)\\(\"(\\w+)\"").findAll(source).groupBy({ it.groupValues[2] }, { it.groupValues[1] })
        assertTrue(kinds.size > 4)
        assertEquals(emptyMap<String, Any>(), kinds.filterValues { it.toSet().size > 1 })
    }

    @Test fun `the address of this build is whole`() =
        assertEquals(Reports.HOME, ReportInvite.find("shield-report:1:${Reports.HOME.box}:${Reports.HOME.key}"))

    @Test fun `letters fit the relay and keep every event in order`() {
        val random = java.util.Random(1)
        val events = (1L..400L).map { ReportEvent(it, 1_000L * it, "сервер", "Ответ за ${random.nextInt(9000)} мс", it % 9 == 0L, "батарея ${random.nextInt(100)} %") } +
            ReportEvent(401, 5, "сбой", (1..5000).map { 'a' + random.nextInt(26) }.joinToString(""), true)
        val letters = Reports.letters("{}", events)
        assertTrue(letters.all { ReportSeal.close(it.second, key).length <= 4096 })
        val numbers = letters.flatMap { unpack(it.second).lines().drop(1) }.map { Regex(""""n":(\d+)""").find(it)!!.groupValues[1].toLong() }
        assertEquals((1L..401L).toList(), numbers)
        assertEquals(401L, letters.last().first)
    }

    @Test fun `addresses are taken out of what Android tells`() {
        assertEquals("crash … at …", Reports.plain("crash https://a.b/c?d at 10.0.0.1"))
        assertEquals("\n  at a.B.c(B.kt:1)", Reports.mainThread(sequenceOf("x", "\"main\" prio=5", "  | state=S", "  at a.B.c(B.kt:1)", "", "\"other\"", "  at z")))
    }

    /** For the program on the computer: REPORT_KEY and REPORT_OUT in the environment. */
    @Test fun `a sample letter for the computer`() {
        val to = System.getenv("REPORT_KEY") ?: return
        val events = listOf(ReportEvent(1, System.currentTimeMillis(), "сбой", "Проверка связи с Маком\n  at test", true, "батарея 50 %"))
        File(System.getenv("REPORT_OUT")).writeText(ReportSeal.close(Reports.letters("""{"id":"test","name":"Проба","app":"0","android":"16","model":"тест"}""", events).single().second, to))
    }
}
