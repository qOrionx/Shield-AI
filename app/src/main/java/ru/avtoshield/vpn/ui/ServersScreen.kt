package ru.avtoshield.vpn.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.avtoshield.vpn.model.ServerTag
import ru.avtoshield.vpn.subscription.SubscriptionParser
import ru.avtoshield.vpn.ui.theme.Amber
import ru.avtoshield.vpn.ui.theme.AmberSoft
import ru.avtoshield.vpn.ui.theme.BorderDark
import ru.avtoshield.vpn.ui.theme.Emerald
import ru.avtoshield.vpn.ui.theme.EmeraldSoft
import ru.avtoshield.vpn.ui.theme.Indigo
import ru.avtoshield.vpn.ui.theme.IndigoSoft
import ru.avtoshield.vpn.ui.theme.Rose
import ru.avtoshield.vpn.ui.theme.SurfaceDark
import ru.avtoshield.vpn.ui.theme.TextPrimary
import ru.avtoshield.vpn.ui.theme.TextSecondary

@Composable
fun ServersScreen(vm: MainViewModel) {
    var query by remember { mutableStateOf("") }
    val subs by vm.subscriptions.collectAsState()
    val online by vm.vpnRunning.collectAsState()
    val results by vm.serverResults.collectAsState()
    val checked by vm.checked.collectAsState()
    val checking by vm.checking.collectAsState()
    val settings by vm.settings.collectAsState()
    val servers by vm.servers.collectAsState()
    val dpiList by vm.dpiList.collectAsState()
    var subTab by remember { mutableIntStateOf(0) }
    var onlyLive by remember { mutableStateOf(false) }
    var tagFilter by remember { mutableStateOf<ServerTag?>(null) }
    var customDomain by remember { mutableStateOf("www.youtube.com") }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Text("Серверы и DPI", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
        Spacer(Modifier.height(10.dp))

        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = subTab == 0,
                onClick = { subTab = 0 },
                label = { Text("Серверы (${servers.size})") }
            )
            FilterChip(
                selected = subTab == 1,
                onClick = { subTab = 1 },
                label = { Text("DPI-стратегии (${dpiList.size})") }
            )
        }

        Spacer(Modifier.height(8.dp))

        if (subTab == 0) {
            val live = remember(servers, results) { servers.count { results[it.key]?.ms != null } }
            val chosen = remember(servers, settings.chosenServer) { servers.find { it.key == settings.chosenServer } }
            if (servers.isNotEmpty()) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(when {
                    chosen == null -> "Сервер выбирает приложение"
                    online && checking == null && results[chosen.key]?.let { it.ms == null } == true ->
                        "${chosen.label} не отвечает, пока работает другой"
                    else -> "Выбран вами: ${chosen.label}"
                }, Modifier.weight(1f), color = if (chosen == null) TextSecondary else TextPrimary, fontSize = 13.sp)
                if (chosen != null) TextButton({ vm.chooseServer("") }, enabled = checking == null) { Text("Вернуть автовыбор") }
            }
            if (servers.isNotEmpty()) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                val now = checked
                Text(when {
                    now != null && now.through -> "Остальные через рабочий сервер: ${now.done} из ${now.total}, работают $live"
                    now != null -> "Проверено ${now.done} из ${now.total}, работают $live"
                    !online -> "Чтобы проверить серверы, включите VPN"
                    results.isEmpty() -> "Серверы ещё не проверены в этой сети"
                    else -> "Сейчас работают $live, проверено ${servers.count { it.key in results }}"
                }, Modifier.weight(1f), color = TextSecondary, fontSize = 13.sp)
                TextButton({ vm.checkAllServers() }, enabled = online) { Text(if (now != null) "Остановить" else "Проверить все") }
            }
            checked?.let { (done, all, _) ->
                LinearProgressIndicator({ done.toFloat() / all.coerceAtLeast(1) }, Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    color = Emerald, trackColor = BorderDark)
            }
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(selected = tagFilter == null && !onlyLive, onClick = { tagFilter = null; onlyLive = false }, label = { Text("Все") })
                FilterChip(selected = onlyLive, onClick = { onlyLive = !onlyLive }, label = { Text("Работают") })
                FilterChip(selected = tagFilter == ServerTag.WHITELIST, onClick = { tagFilter = ServerTag.WHITELIST }, label = { Text("БС") })
                FilterChip(selected = tagFilter == ServerTag.BRIDGE, onClick = { tagFilter = ServerTag.BRIDGE }, label = { Text("Мосты") })
                FilterChip(selected = tagFilter == ServerTag.GEMINI, onClick = { tagFilter = ServerTag.GEMINI }, label = { Text("Gemini") })
                FilterChip(selected = tagFilter == ServerTag.YOUTUBE, onClick = { tagFilter = ServerTag.YOUTUBE }, label = { Text("YouTube") })
                FilterChip(selected = tagFilter == ServerTag.AUTO, onClick = { tagFilter = ServerTag.AUTO }, label = { Text("Авто") })
            }
            Spacer(Modifier.height(8.dp))

            OutlinedTextField(
                query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("Название, адрес или протокол") }
            )
            Spacer(Modifier.height(8.dp))
            // Working ones go first. The order does not change while a check is running: the list would jump under the finger.
            val list = remember(servers, tagFilter, query, onlyLive, checked == null, if (onlyLive) live else -1) {
                servers.filter { (tagFilter == null || tagFilter in it.tags) && (!onlyLive || results[it.key]?.ms != null) &&
                    (it.label.contains(query, true) || "${it.address}:${it.port}".contains(query, true) || SubscriptionParser.kindName(it).contains(query, true)) }
                    .sortedWith(compareBy({ it.key != settings.chosenServer }, { results[it.key]?.ms == null }, { results[it.key]?.through }, { results[it.key]?.ms }))
            }
            if (list.isEmpty()) {
                Text(
                    if (servers.isEmpty()) "Добавьте подписку в настройках или импортируйте список серверов."
                    else if (onlyLive) "Рабочих серверов пока не найдено. Нажмите «Проверить все»."
                    else "Ничего не найдено. Измените запрос или фильтр.",
                    color = TextSecondary, modifier = Modifier.padding(vertical = 16.dp)
                )
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                list.groupBy { it.subscriptionId }.forEach { (id, entries) ->
                    item(key = "group-$id") {
                        Text(subscriptionName(subs.find { it.id == id }?.name) + "  ·  ${entries.size}",
                            color = TextSecondary, fontWeight = FontWeight.SemiBold)
                    }
                items(entries, key = { it.key }) { s ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                        border = BorderStroke(1.dp, if (s.key == settings.chosenServer) Emerald else BorderDark)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(s.label, fontWeight = FontWeight.SemiBold, color = TextPrimary, modifier = Modifier.weight(1f))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    SubscriptionParser.kindName(s),
                                    fontSize = 11.sp,
                                    color = if (s.supported) Emerald else Rose,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Text(
                                "${s.address}:${s.port}" + if (!s.supported) " · ${s.unsupportedReason}" else "",
                                fontSize = 11.sp,
                                color = TextSecondary
                            )
                            if (s.supported) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    val result = results[s.key]
                                    val ms = result?.ms
                                    Text(when {
                                        checking == s.key -> "Проверяю…"
                                        result == null -> if (online) "Ещё не проверен" else "Для проверки включите VPN"
                                        ms != null -> "$ms мс" + (if (result.kbps > 0) " · " + ru.avtoshield.vpn.brain.ServerHealth.speedWords(result.kbps) else "") + if (result.through) " · через другой сервер" else ""
                                        result.closed -> "Адрес закрыт в этой сети"
                                        else -> "Не отвечает в этой сети"
                                    }, Modifier.weight(1f), color = if (result == null || checking == s.key) TextSecondary else if (ms == null) Rose else Emerald, fontSize = 12.sp)
                                    if (s.key != settings.chosenServer)
                                        TextButton({ vm.chooseServer(s.key) }, enabled = checking == null) { Text("Выбрать") }
                                    TextButton({ vm.checkServer(s.key) }, enabled = online && checking == null) { Text("Проверить") }
                                }
                            }
                            if (s.tags.isNotEmpty()) {
                                Spacer(Modifier.height(6.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    s.tags.forEach { tag ->
                                        val (txt, fg, bg) = when (tag) {
                                            ServerTag.WHITELIST -> Triple("БС", Amber, AmberSoft)
                                            ServerTag.GEMINI -> Triple("Gemini", Indigo, IndigoSoft)
                                            ServerTag.YOUTUBE -> Triple("YouTube", Emerald, EmeraldSoft)
                                            ServerTag.AUTO -> Triple("Авто", TextSecondary, BorderDark)
                                            ServerTag.GAMING -> Triple("Игры", Emerald, EmeraldSoft)
                                            ServerTag.BRIDGE -> Triple("Мост", Indigo, IndigoSoft)
                                        }
                                        Surface(shape = RoundedCornerShape(6.dp), color = bg) {
                                            Text(txt, fontSize = 10.sp, color = fg, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
        } else {
            // Per-domain DPI strategy auto-tuner
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = customDomain,
                    onValueChange = { customDomain = it },
                    label = { Text("Домен для автоподбора") },
                    singleLine = true,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = { if (customDomain.isNotBlank()) vm.autoTuneDomain(customDomain.trim()) },
                    colors = ButtonDefaults.buttonColors(containerColor = Amber)
                ) {
                    Text("Тюнинг", color = SurfaceDark, fontWeight = FontWeight.Bold)
                }
            }
            Spacer(Modifier.height(10.dp))

            if (dpiList.isEmpty()) {
                Text(
                    "Стратегии подберутся автоматически при обращении к проблемным доменам или по кнопке «Тюнинг».",
                    fontSize = 13.sp,
                    color = TextSecondary
                )
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(dpiList, key = { "${it.networkId}|${it.domain}" }) { rec ->
                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                            border = BorderStroke(1.dp, BorderDark)
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(rec.domain, fontWeight = FontWeight.SemiBold, color = TextPrimary)
                                    Text("Сеть: ${rec.networkId} · ${rec.latencyMs} ms", fontSize = 11.sp, color = TextSecondary)
                                }
                                Surface(shape = RoundedCornerShape(6.dp), color = AmberSoft) {
                                    Text(
                                        rec.strategy,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = Amber,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                }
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
