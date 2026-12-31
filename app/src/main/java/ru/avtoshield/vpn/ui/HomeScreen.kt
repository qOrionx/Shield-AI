package ru.avtoshield.vpn.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.avtoshield.vpn.model.ModeOverride
import ru.avtoshield.vpn.model.NetworkMode
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.ui.stories.NewsCard
import ru.avtoshield.vpn.ui.theme.*
import ru.avtoshield.vpn.vpn.VpnState
import ru.avtoshield.vpn.widget.ServerName

@Composable
fun HomeScreen(vm: MainViewModel, onToggleVpn: () -> Unit, onOpenSubscriptions: () -> Unit, onOpenApps: () -> Unit) {
    val running by vm.vpnRunning.collectAsStateWithLifecycle()
    val mode by vm.networkMode.collectAsStateWithLifecycle()
    val netLabel by vm.networkLabel.collectAsStateWithLifecycle()
    val scanning by vm.scanning.collectAsStateWithLifecycle()
    val scanProgress by vm.scanProgress.collectAsStateWithLifecycle()
    val wlStatus by vm.wlCheckStatus.collectAsStateWithLifecycle()
    val huntStatus by vm.huntStatus.collectAsStateWithLifecycle()
    val appStates by vm.appStates.collectAsStateWithLifecycle()
    val servers by vm.servers.collectAsStateWithLifecycle()
    val server by vm.brain.activeServer.collectAsStateWithLifecycle()
    val subs by vm.subscriptions.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val phase by vm.brain.connection.state.collectAsStateWithLifecycle()
    val waiting by vm.searching.collectAsStateWithLifecycle()
    val issue by vm.brain.storageIssue.collectAsStateWithLifecycle()

    val visual = if (phase == VpnState.ONLINE && waiting) VpnState.SEARCHING else phase
    val hasServers = servers.any { it.supported }
    val whitelists = mode == NetworkMode.WHITELIST

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).padding(bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        NewsCard(vm.updates)
        Guardian(visual, settings.festiveHat, onToggleVpn)
        Text(visual.title(hasServers), fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center,
            color = if (phase == VpnState.ERROR) Rose else TextPrimary)
        Text(when {
            phase == VpnState.ERROR -> "Нажмите на круг, чтобы повторить"
            running && !hasServers -> "Для заблокированных сайтов добавьте подписку"
            running -> listOf(server?.let { ServerName.land(it.label) }.orEmpty(), netLabel, if (whitelists) "белые списки" else "")
                .filter { it.isNotBlank() }.joinToString(" · ")
            else -> "Нажмите на круг, чтобы включить"
        }, Modifier.padding(top = 4.dp), color = if (running && whitelists) Amber else TextSecondary, fontSize = 16.sp, lineHeight = 22.sp, textAlign = TextAlign.Center)
        if (issue.isNotBlank()) Hint(issue, Rose)
        if (running) SessionStrip(vm)

        if (!hasServers) {
            Spacer(Modifier.height(20.dp))
            Group {
                Item(if (subs.isEmpty()) "Добавить подписку" else "Проверить подписки", icon = Icons.Rounded.Add, titleColor = Emerald, line = false, arrow = true,
                    note = if (subs.isEmpty()) "Ссылка или список серверов" else subs.firstOrNull { it.lastError.isNotBlank() }?.lastError ?: "Серверы загружаются…",
                    onClick = onOpenSubscriptions)
            }
        }

        GroupTitle("Режим сети")
        Group {
            Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                Segments(listOf(ModeOverride.AUTO to "Авто", ModeOverride.FORCE_NORMAL to "Обычный", ModeOverride.FORCE_WHITELIST to "Белые списки"),
                    settings.modeOverride, listOf(1f, 1f, 1.35f)) { vm.setModeOverride(it) }
                Text(when (settings.modeOverride) {
                    ModeOverride.AUTO -> "Щит сам замечает, когда оператор включает белые списки."
                    ModeOverride.FORCE_NORMAL -> "Щит не проверяет белые списки. Обычно лучше «Авто»."
                    else -> "Щит работает так, будто открываются только сайты из белых списков."
                }, Modifier.padding(top = 12.dp), fontSize = 14.sp, lineHeight = 20.sp, color = TextSecondary)
            }
        }

        GroupTitle("Приложения")
        Group {
            Item("Со Щитом", icon = Icons.Rounded.Apps, line = false, arrow = true, onClick = onOpenApps,
                value = "${appStates.values.count { it.currentRoute == RouteKind.VPN || it.currentRoute == RouteKind.DPI_BYPASS }} из ${appStates.size}")
            Item("Что-то не открывается", icon = Icons.Rounded.ErrorOutline, tint = Amber, arrow = true, enabled = running,
                note = if (running) "" else "Сначала включите VPN", onClick = { vm.reportNotLoading() })
        }
        if (scanning) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 16.dp), color = Emerald, trackColor = PanelHigh)
            if (scanProgress.isNotBlank()) Hint(scanProgress)
        }
        val status = huntStatus.ifBlank { wlStatus }
        if (status.isNotBlank()) Hint(status, if (status.startsWith("⚠")) Amber else TextSecondary)
    }
}

@Composable
private fun SessionStrip(vm: MainViewModel) {
    val stats by vm.stats.collectAsStateWithLifecycle()
    Row(Modifier.fillMaxWidth().padding(top = 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for ((label, value) in listOf("Приём" to stats.down, "Отдача" to stats.up, "За сеанс" to stats.bytes)) {
            Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(value, fontSize = capped(16f, 1.25f), lineHeight = 24.sp, fontWeight = FontWeight.SemiBold, color = TextPrimary, maxLines = 1)
                Text(label, fontSize = 14.sp, lineHeight = 20.sp, color = TextSecondary)
            }
        }
    }
}
