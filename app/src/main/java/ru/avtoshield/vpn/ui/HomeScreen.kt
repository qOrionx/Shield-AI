package ru.avtoshield.vpn.ui

import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.avtoshield.vpn.vpn.VpnState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.material.icons.rounded.WarningAmber
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.NetworkCheck
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.avtoshield.vpn.model.ModeOverride
import ru.avtoshield.vpn.model.NetworkMode
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.ui.theme.Amber
import ru.avtoshield.vpn.ui.theme.AmberSoft
import ru.avtoshield.vpn.ui.theme.BorderDark
import ru.avtoshield.vpn.ui.theme.Emerald
import ru.avtoshield.vpn.ui.theme.EmeraldSoft
import ru.avtoshield.vpn.ui.theme.Indigo
import ru.avtoshield.vpn.ui.theme.IndigoSoft
import ru.avtoshield.vpn.ui.theme.Rose
import ru.avtoshield.vpn.ui.theme.SurfaceDark
import ru.avtoshield.vpn.ui.theme.SurfaceVariantDark
import ru.avtoshield.vpn.ui.theme.TextPrimary
import ru.avtoshield.vpn.ui.theme.TextSecondary

@Composable
fun HomeScreen(
    vm: MainViewModel,
    onToggleVpn: () -> Unit,
    onOpenSubscriptions: () -> Unit
) {
    val running by vm.vpnRunning.collectAsState()
    val mode by vm.networkMode.collectAsState()
    val netLabel by vm.networkLabel.collectAsState()
    val scanning by vm.scanning.collectAsState()
    val scanProgress by vm.scanProgress.collectAsState()
    val wlStatus by vm.wlCheckStatus.collectAsState()
    val huntStatus by vm.huntStatus.collectAsState()
    val wlCheckStatus = huntStatus.ifBlank { wlStatus }
    val appStates by vm.appStates.collectAsState()
    val servers by vm.servers.collectAsState()
    val subs by vm.subscriptions.collectAsState()
    val settings by vm.settings.collectAsState()

    val wl = mode == NetworkMode.WHITELIST
    val directCount = appStates.values.count { it.currentRoute == RouteKind.DIRECT }
    val dpiCount = appStates.values.count { it.currentRoute == RouteKind.DPI_BYPASS }
    val vpnCount = appStates.values.count { it.currentRoute == RouteKind.VPN }

    val phase by vm.brain.connection.state.collectAsStateWithLifecycle()
    val waiting by vm.searching.collectAsStateWithLifecycle()
    val visual = if (phase == VpnState.ONLINE && waiting) VpnState.SEARCHING else phase
    val issue by vm.brain.storageIssue.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.Shield, null, tint = Emerald, modifier = Modifier.size(28.dp))
            Spacer(Modifier.width(8.dp))
            Text("Щит AI", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
        }
        Guardian(visual, settings.festiveHat, onToggleVpn)
        val hasServers = servers.any { it.supported }
        Text(visual.title(hasServers), fontSize = 25.sp, fontWeight = FontWeight.Bold,
            color = if (phase == VpnState.ERROR) Rose else TextPrimary)
        Text(when {
            phase == VpnState.ERROR -> "Проверьте журнал и нажмите на круг для повтора"
            running && !hasServers -> "Сайты идут напрямую, YouTube приложение пробует ускорить само. Для заблокированных сайтов добавьте подписку."
            running -> "$netLabel  ·  " + if (wl) "Белые списки" else "Обычная сеть"
            else -> "Нажмите на круг, чтобы подключиться"
        }, color = TextSecondary, fontSize = 14.sp, textAlign = TextAlign.Center)
        if (issue.isNotBlank()) Text(issue, color = Rose)
        if (running) {
            Spacer(Modifier.height(14.dp))
            SessionStrip(vm)
        }

        if (servers.none { it.supported }) {
            Spacer(Modifier.height(14.dp))
            Card(
                onClick = onOpenSubscriptions,
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = IndigoSoft)
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(if (subs.isEmpty()) "Добавить подписку  →" else "Проверить подписки  →",
                        color = Indigo, fontWeight = FontWeight.SemiBold)
                    Text(if (subs.isEmpty()) "Для маршрутов через VPN нужна ссылка или список серверов."
                        else subs.firstOrNull { it.lastError.isNotBlank() }?.lastError ?: "Серверы загружаются…",
                        color = TextPrimary, fontSize = 13.sp)
                }
            }
        }
        Spacer(Modifier.height(20.dp))
        Text(if (running) "Маршруты приложений" else "План маршрутизации", Modifier.fillMaxWidth(), fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(10.dp))

        // Route summary cards
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            StatCard(Modifier.weight(1f), "Напрямую", "$directCount", Emerald)
            StatCard(Modifier.weight(1f), "TLS", "$dpiCount", Amber)
            StatCard(Modifier.weight(1f), "Через VPN", "$vpnCount", Indigo)
        }

        Spacer(Modifier.height(16.dp))

        // Mode override selector
        Card(
            modifier = Modifier.fillMaxWidth(),
            colors = CardDefaults.cardColors(containerColor = SurfaceDark),
            border = BorderStroke(1.dp, BorderDark)
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Text("Режим сети", fontWeight = FontWeight.SemiBold, color = TextPrimary)
                Spacer(Modifier.height(4.dp))
                Text(
                    "В режиме «Авто» Щит AI сам определяет, когда сеть пропускает только сайты из белых списков.",
                    fontSize = 12.sp,
                    color = TextSecondary
                )
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val options = listOf(
                        ModeOverride.AUTO to "Авто",
                        ModeOverride.FORCE_NORMAL to "Обычный",
                        ModeOverride.FORCE_WHITELIST to "Белые списки"
                    )
                    options.forEach { (ov, label) ->
                        FilterChip(
                            selected = settings.modeOverride == ov,
                            onClick = { vm.setModeOverride(ov) },
                            label = {
                                Text(
                                    label,
                                    fontSize = 12.sp,
                                    maxLines = 1,
                                    softWrap = false,
                                    modifier = Modifier.fillMaxWidth(),
                                    textAlign = TextAlign.Center
                                )
                            },
                            modifier = Modifier.weight(if (ov == ModeOverride.FORCE_NORMAL) 1.35f else 0.85f),
                            colors = FilterChipDefaults.filterChipColors(
                                selectedContainerColor = if (ov == ModeOverride.FORCE_WHITELIST) AmberSoft else EmeraldSoft,
                                selectedLabelColor = if (ov == ModeOverride.FORCE_WHITELIST) Amber else Emerald
                            )
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        Text("Диагностика", Modifier.fillMaxWidth(), color = TextPrimary, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(10.dp))
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(SurfaceDark)) {
            ToolRow(if (scanning) "Идёт проверка…" else "Проверить приложения",
                Icons.Rounded.NetworkCheck, Emerald, running && !scanning) { vm.scanAllApps() }
            ToolRow("Определить режим сети", Icons.Rounded.Refresh, Indigo, running) { vm.checkWhitelistNow() }
            ToolRow("Приложение не загружается", Icons.Rounded.WarningAmber, Amber, running) { vm.reportNotLoading() }
        }
        if (!running) Text("Для проверки включите VPN", Modifier.padding(top = 8.dp), color = TextSecondary, fontSize = 12.sp)


        if (scanning) {
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth(),
                color = Emerald,
                trackColor = SurfaceVariantDark
            )
            if (scanProgress.isNotBlank()) {
                Spacer(Modifier.height(4.dp))
                Text(scanProgress, fontSize = 12.sp, color = TextSecondary)
            }
        }

        if (wlCheckStatus.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                wlCheckStatus,
                fontSize = 12.sp,
                color = if (wlCheckStatus.startsWith("⚠")) Amber else TextSecondary,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun StatCard(modifier: Modifier, title: String, value: String, accent: Color) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
        border = BorderStroke(1.dp, BorderDark)
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text(value, fontSize = 22.sp, fontWeight = FontWeight.Bold, color = accent)
            Text(title, fontSize = 12.sp, color = TextSecondary)
        }
    }
}

@Composable
private fun SessionStrip(vm: MainViewModel) {
    val stats by vm.stats.collectAsStateWithLifecycle()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
        for ((label, value) in listOf("↓ Приём" to stats.down, "↑ Отдача" to stats.up, "За сеанс" to stats.bytes)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(label, fontSize = 12.sp, color = TextSecondary)
                Text(value, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Emerald)
            }
        }
    }
}

@Composable
private fun ToolRow(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, tint: Color,
                    enabled: Boolean, click: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(enabled = enabled, onClick = click)
        .padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).background(tint.copy(alpha = .10f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(icon, null, Modifier.size(20.dp), tint = if (enabled) tint else TextSecondary)
        }
        Text(label, Modifier.padding(horizontal = 12.dp).weight(1f), color = if (enabled) TextPrimary else TextSecondary, fontSize = 14.sp)
        Icon(Icons.Rounded.ChevronRight, null, tint = TextSecondary)
    }
}
