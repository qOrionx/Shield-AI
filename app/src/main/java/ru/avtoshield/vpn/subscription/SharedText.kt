package ru.avtoshield.vpn.subscription

/** What was found in a text copied or shared by the user: links are usually surrounded by words of a message. */
data class SharedText(val subscriptions: List<String>, val servers: String, val serverCount: Int) {
    val empty get() = subscriptions.isEmpty() && serverCount == 0

    companion object {
        private val server = Regex("""(?:vless|vmess|trojan|ss|hysteria2|hy2|wireguard|wg|socks5?)://\S+""", RegexOption.IGNORE_CASE)
        private val web = Regex("""https?://[^\s<>"'«»`]+""", RegexOption.IGNORE_CASE)

        fun find(text: String): SharedText {
            // The name after "#" may contain spaces, so a server takes its line to the end.
            val lines = text.lineSequence().mapNotNull { line ->
                server.find(line)?.let { m -> if ('#' in m.value) line.substring(m.range.first).trim() else m.value }
            }.distinct().toList()
            val links = if (lines.isNotEmpty()) emptyList() else web.findAll(text)
                .map { it.value.trimEnd('.', ',', ';', ')', '!', '?', ']') }
                .filter { isSubscriptionUrl(it) && !ownPage(it) }.distinct().toList()
            return SharedText(links, lines.joinToString("\n"), lines.size)
        }

        /** Links to chats and pages of a message are not subscriptions. */
        private fun ownPage(url: String): Boolean {
            val host = runCatching { java.net.URI(url).host.lowercase() }.getOrDefault("")
            return host == "t.me" || host == "telegram.me" || host.endsWith("youtube.com") || host == "youtu.be"
        }
    }
}
