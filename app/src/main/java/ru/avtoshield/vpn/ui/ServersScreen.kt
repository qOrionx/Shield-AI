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
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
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
    val refreshing by vm.searching.collectAsState()
    val online by vm.vpnRunning.collectAsState()
    val results by vm.measurements.collectAsState()
    val servers by vm.servers.collectAsState()
    val dpiList by vm.dpiList.collectAsState()
    var subTab by remember { mutableIntStateOf(0) }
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
            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(selected = tagFilter == null, onClick = { tagFilter = null }, label = { Text("Все") })
                FilterChip(selected = tagFilter == ServerTag.WHITELIST, onClick = { tagFilter = ServerTag.WHITELIST }, label = { Text("БС") })
                FilterChip(selected = tagFilter == ServerTag.BRIDGE, onClick = { tagFilter = ServerTag.BRIDGE }, label = { Text("Мосты") })
                FilterChip(selected = tagFilter == ServerTag.GEMINI, onClick = { tagFilter = ServerTag.GEMINI }, label = { Text("Gemini") })
                FilterChip(selected = tagFilter == ServerTag.YOUTUBE, onClick = { tagFilter = ServerTag.YOUTUBE }, label = { Text("YouTube") })
                FilterChip(selected = tagFilter == ServerTag.AUTO, onClick = { tagFilter = ServerTag.AUTO }, label = { Text("Авто") })
            }
            Spacer(Modifier.height(8.dp))

            OutlinedTextField(
                query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
                placeholder = { Text("Найти сервер или адрес") }
            )
            Spacer(Modifier.height(8.dp))
            val list = remember(servers, tagFilter, query) {
                servers.filter { (tagFilter == null || tagFilter in it.tags) &&
                    (it.label.contains(query, true) || it.address.contains(query, true)) }
            }
            if (list.isEmpty()) {
                Text(
                    if (servers.isEmpty()) "Добавьте подписку в настройках или импортируйте список серверов."
                    else "Ничего не найдено. Измените запрос или фильтр.",
                    color = TextSecondary, modifier = Modifier.padding(vertical = 16.dp)
                )
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                list.groupBy { it.subscriptionId }.forEach { (id, entries) ->
                    item(key = "group-$id") {
                        Text((subs.find { it.id == id }?.name ?: "Серверы") + "  ·  ${entries.size}",
                            color = TextSecondary, fontWeight = FontWeight.SemiBold)
                    }
                items(entries, key = { it.key }) { s ->
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                        border = BorderStroke(1.dp, BorderDark)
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
                                    s.protocol.uppercase(),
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
                                    val ms = results[s.key]
                                    Text(when {
                                        ms == null -> if (online) "Нет замера" else "Для проверки включите VPN"
                                        ms < 0 -> "Нет ответа"
                                        else -> "$ms мс"
                                    }, Modifier.weight(1f), color = if (ms == null) TextSecondary else if (ms < 0) Rose else Emerald, fontSize = 12.sp)
                                    androidx.compose.material3.TextButton({ vm.measure(s.key) }, enabled = online && !refreshing) { Text("Проверить") }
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
