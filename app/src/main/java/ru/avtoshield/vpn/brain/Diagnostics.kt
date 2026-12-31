package ru.avtoshield.vpn.brain

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import ru.avtoshield.vpn.model.BrainLogEntry

class Diagnostics {
    private val entries = MutableStateFlow(emptyList<BrainLogEntry>())
    val logs = entries.asStateFlow()
    fun clear() { entries.value = emptyList() }

    // Only keep local messages. Never include a URL, package ID or raw provider response.
    private val sensitive = Regex("""(?i)(?:\S+://\S+|\S+@\S+|[\w-]{12,}|[\w-]+(?:\.[\w-]+){1,}\S*|(?:token|key|id|hwid|password)\s*[:=]\s*\S+)""")
    fun clean(message: String) = sensitive.replace(message.replace('\n', ' '), "…")
    fun record(level: String, message: String) {
        val safe = clean(message).take(180)
        val entry = BrainLogEntry(System.currentTimeMillis(), level, "", safe)
        entries.update { (listOf(entry) + it).take(200) }
    }
}
