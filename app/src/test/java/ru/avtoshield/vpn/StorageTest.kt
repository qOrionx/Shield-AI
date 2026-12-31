package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import ru.avtoshield.vpn.brain.Diagnostics
import ru.avtoshield.vpn.data.JsonStore
import ru.avtoshield.vpn.model.*
import java.io.File
import javax.crypto.KeyGenerator

class StorageTest {
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()

    @Test
    fun migratesAndRecovers(@TempDir dir: File) {
        val file = File(dir, "state")
        file.writeText("""{"subscriptions":[{"id":"sub","name":"Home","url":"https://example.org/private"}],"settings":{"autoStartOnBoot":false,"quicEnabled":false}}""")
        val store = JsonStore(file) { key }
        val state = store.load()
        assertFalse(state.settings.quicEnabled)
        assertTrue(state.settings.startAfterBoot, "on for everybody, whatever the old version has saved")
        assertTrue(state.settings.festiveHat)
        assertEquals("Home", state.subscriptions.single().name)
        assertFalse(file.readText().contains("private"))
        store.save(state.copy(subscriptions = emptyList()))
        assertTrue(store.load().subscriptions.isEmpty())
        file.writeText("damaged")
        assertEquals(state, JsonStore(file) { key }.load())
        assertFalse(File(dir,"state.bak").readText().contains("private"))
    }

    @Test
    fun refusesToOverwriteUnreadableData(@TempDir dir: File) {
        val file = File(dir, "state").apply { writeText("broken") }
        val store = JsonStore(file) { key }
        store.load()
        assertTrue(store.unavailable)
        assertThrows(java.io.IOException::class.java) { store.save(PersistedState()) }
        assertEquals("broken", file.readText())
    }

    @Test
    fun privateFieldsStayOutOfLog() {
        val d = Diagnostics()
        d.record("ERROR", "https://example.org/private hwid=abc ru.avtoshield.vpn")
        val entry = d.logs.value.single().message
        listOf("private", "abc", "avtoshield").forEach { assertFalse(entry.contains(it)) }
    }
}
