package ru.avtoshield.vpn.ui

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.avtoshield.vpn.brain.ServerHealth
import ru.avtoshield.vpn.model.ServerTag
import ru.avtoshield.vpn.subscription.SubscriptionParser
import ru.avtoshield.vpn.ui.theme.*

private val ServerTag.title get() = when (this) {
    ServerTag.WHITELIST -> "Для белых списков"
    ServerTag.GEMINI -> "Gemini"
    ServerTag.YOUTUBE -> "YouTube"
    ServerTag.AUTO -> "Авто"
    ServerTag.GAMING -> "Игры"
    ServerTag.BRIDGE -> "Мосты"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ServersScreen(vm: MainViewModel, onOpenSubscriptions: () -> Unit) {
    val subs by vm.subscriptions.collectAsStateWithLifecycle()
    val online by vm.vpnRunning.collectAsStateWithLifecycle()
    val results by vm.serverResults.collectAsStateWithLifecycle()
    val checked by vm.checked.collectAsStateWithLifecycle()
    val checking by vm.checking.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val servers by vm.servers.collectAsStateWithLifecycle()
    val active by vm.brain.activeServer.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var onlyLive by rememberSaveable { mutableStateOf(false) }
    var tag by rememberSaveable { mutableStateOf<ServerTag?>(null) }
    var opened by rememberSaveable { mutableStateOf<String?>(null) }

    val live = remember(servers, results) { servers.count { results[it.key]?.ms != null } }
    val chosen = remember(servers, settings.chosenServer) { servers.find { it.key == settings.chosenServer } }
    // Working ones go first. The order does not change while a check is running: the list would jump under the finger.
    val list = remember(servers, tag, query, onlyLive, checked == null, if (onlyLive) live else -1, settings.chosenServer) {
        servers.filter { (tag == null || tag in it.tags) && (!onlyLive || results[it.key]?.ms != null) &&
            (it.label.contains(query, true) || "${it.address}:${it.port}".contains(query, true) || SubscriptionParser.kindName(it).contains(query, true)) }
            .sortedWith(compareBy({ it.key != settings.chosenServer }, { results[it.key]?.ms == null }, { results[it.key]?.through }, { results[it.key]?.ms }))
    }

    fun state(key: String, supported: Boolean, reason: String): Pair<String, Boolean> {
        val result = results[key]
        val ms = result?.ms
        return when {
            !supported -> reason.ifBlank { "Не поддерживается" } to true
            checking == key -> "Проверяю…" to false
            result == null -> "Ещё не проверен" to false
            ms != null -> listOf("$ms мс", if (result.kbps > 0) ServerHealth.speedWords(result.kbps) else "", if (result.through) "через другой сервер" else "")
                .filter { it.isNotBlank() }.joinToString(" · ") to false
            result.closed -> "Закрыт в этой сети" to true
            else -> "Не отвечает" to true
        }
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp)) {
        item {
            ScreenTitle("Серверы")
            if (servers.isEmpty()) {
                Group {
                    Item("Добавить подписку", icon = Icons.Rounded.Add, titleColor = Emerald, line = false, arrow = true,
                        note = "Серверов пока нет", onClick = onOpenSubscriptions)
                }
                return@item
            }
            Group {
                SwitchItem("Автовыбор", settings.chosenServer.isEmpty(), { auto ->
                    if (auto) vm.chooseServer("") else (active ?: list.firstOrNull { it.supported })?.let { vm.chooseServer(it.key) }
                }, Icons.Rounded.AutoAwesome, when {
                    chosen == null -> "Щит сам берёт лучший"
                    online && checking == null && results[chosen.key]?.let { it.ms == null } == true -> "${chosen.label} не отвечает, пока работает другой"
                    else -> "Выбран вами: ${chosen.label}"
                }, line = false, enabled = checking == null)
                val now = checked
                Item(if (now != null) "Остановить проверку" else "Проверить все", icon = Icons.Rounded.NetworkCheck, titleColor = Emerald, enabled = online,
                    note = if (!online) "Сначала включите VPN" else if (now != null) "${now.done} из ${now.total}" else if (results.isEmpty()) "" else if (results.size < servers.size * 9 / 10) "Проверено ${results.size}, работают $live" else "Работают $live из ${servers.size}", onClick = { vm.checkAllServers() })
                if (now != null) LinearProgressIndicator({ now.done.toFloat() / now.total.coerceAtLeast(1) }, Modifier.fillMaxWidth(), Emerald, PanelHigh)
            }
            Spacer(Modifier.height(16.dp))
            if (servers.size > 8) { SearchField(query, "Поиск") { query = it }; Spacer(Modifier.height(12.dp)) }
            Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                Chip("Все", tag == null && !onlyLive) { tag = null; onlyLive = false }
                Chip("Работают", onlyLive) { onlyLive = !onlyLive }
                ServerTag.entries.filter { t -> t == tag || servers.any { t in it.tags } }.forEach { t -> Chip(t.title, tag == t) { tag = if (tag == t) null else t } }
            }
            if (list.isEmpty()) Hint(if (onlyLive) "Рабочих серверов пока не найдено. Нажмите «Проверить все»." else "Ничего не найдено.")
        }
        list.groupBy { it.subscriptionId }.forEach { (id, entries) ->
            item(key = "group-$id") { GroupTitle(subscriptionName(subs.find { it.id == id }?.name) + " · ${entries.size}") }
            itemsIndexed(entries, key = { _, s -> s.key }) { index, s ->
                val (note, bad) = state(s.key, s.supported, s.unsupportedReason)
                val used = if (online) s.key == active?.key else s.key == settings.chosenServer
                Item(s.label, Modifier.partOfGroup(index, entries.size), line = index > 0, note = note, noteColor = if (bad) Rose else TextSecondary, arrow = true,
                    lead = { if (used) Icon(Icons.Rounded.Check, "Сейчас работает", tint = Emerald) }, onClick = { opened = s.key })
            }
        }
    }

    servers.find { it.key == opened }?.let { s ->
        ModalBottomSheet({ opened = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Panel) {
            Column(Modifier.navigationBarsPadding().padding(horizontal = 24.dp).padding(bottom = 16.dp)) {
                val (note, bad) = state(s.key, s.supported, s.unsupportedReason)
                Text(s.label, fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                Text(note, Modifier.padding(top = 4.dp), fontSize = 16.sp, color = if (bad) Rose else TextSecondary)
                Text(listOf(SubscriptionParser.kindName(s), "${s.address}:${s.port}").plus(s.tags.map { it.title }).joinToString(" · "),
                    Modifier.padding(top = 12.dp, bottom = 24.dp), fontSize = 14.sp, lineHeight = 20.sp, color = TextSecondary)
                if (s.key == settings.chosenServer) MainButton("Вернуть автовыбор", enabled = checking == null) { vm.chooseServer(""); opened = null }
                else MainButton("Пользоваться этим", enabled = s.supported && checking == null) { vm.chooseServer(s.key); opened = null }
                SecondButton(if (online) "Проверить" else "Для проверки включите VPN", enabled = online && s.supported && checking == null) { vm.checkServer(s.key) }
            }
        }
    }
}

/** A subscription without a name is called by its link, and the link is a key: only the site is shown. */
internal fun subscriptionName(name: String?): String = when {
    name == null -> "Серверы"
    "://" in name -> name.substringAfter("://").substringBefore('/').substringBefore('?')
    else -> name
}
