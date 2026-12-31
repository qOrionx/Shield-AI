package ru.avtoshield.vpn.ui

import android.content.Intent
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.material3.AlertDialog
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.material3.TextButton
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import ru.avtoshield.vpn.model.SubscriptionConfig
import androidx.core.net.toUri
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import ru.avtoshield.vpn.vpn.BackgroundWork
import ru.avtoshield.vpn.BuildConfig
import ru.avtoshield.vpn.ui.theme.Amber
import ru.avtoshield.vpn.ui.theme.BorderDark
import ru.avtoshield.vpn.ui.theme.Emerald
import ru.avtoshield.vpn.ui.theme.Indigo
import ru.avtoshield.vpn.ui.theme.Rose
import ru.avtoshield.vpn.ui.theme.SurfaceDark
import ru.avtoshield.vpn.ui.theme.TextPrimary
import ru.avtoshield.vpn.ui.theme.TextSecondary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SettingsLogScreen(vm: MainViewModel) {
    var errorsOnly by remember { mutableStateOf(false) }
    val subs by vm.subscriptions.collectAsState()
    val settings by vm.settings.collectAsState()
    val rootAvailable by vm.rootAvailable.collectAsState()
    val logs by vm.logs.collectAsState()
    val context = LocalContext.current

    var section by remember { mutableIntStateOf(0) }
    var subName by remember { mutableStateOf("") }
    var subUrl by remember { mutableStateOf("") }
    var sendHwid by remember { mutableStateOf(true) }
    val refreshing by vm.refreshing.collectAsState()
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var showImport by remember { mutableStateOf(false) }
    var pending by remember { mutableStateOf<SubscriptionConfig?>(null) }

    pending?.let { sub ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text("Удалить «${subscriptionName(sub.name)}»?") },
            text = { Text("Серверы из других подписок останутся в списке.") },
            confirmButton = {
                TextButton(onClick = { vm.removeSubscription(sub.id); pending = null }) {
                    Text("Удалить", color = Rose)
                }
            },
            dismissButton = { TextButton(onClick = { pending = null }) { Text("Отмена") } }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp, vertical = 12.dp)
    ) {
        Text("Настройки", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
        Spacer(Modifier.height(10.dp))

        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = section == 0, onClick = { section = 0 }, label = { Text("Подписки") })
            FilterChip(selected = section == 1, onClick = { section = 1 }, label = { Text("Система") })
            FilterChip(selected = section == 2, onClick = { section = 2 }, label = { Text("Журнал (${logs.size})") })
        }

        Spacer(Modifier.height(10.dp))

        when (section) {
            0 -> LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                        border = BorderStroke(1.dp, BorderDark)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Button(onClick = {
                                val clip = context.getSystemService(android.content.ClipboardManager::class.java).primaryClip
                                vm.offer(clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty())
                            }, modifier = Modifier.fillMaxWidth()) { Text("Вставить из буфера") }
                            Text("Скопируйте в Telegram сообщение со ссылкой или сервером, остальное Щит AI определит сам.",
                                fontSize = 12.sp, color = TextSecondary)
                            Spacer(Modifier.height(8.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                listOf("По ссылке", "Из текста").forEachIndexed { index, label ->
                                    FilterChip(
                                        enabled = !saving, selected = showImport == (index == 1),
                                        onClick = { showImport = index == 1; error = null },
                                        label = { Text(label) }
                                    )
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(
                                enabled = !saving, value = subName,
                                onValueChange = { subName = it },
                                label = { Text("Название (необязательно)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(6.dp))
                            OutlinedTextField(
                                enabled = !saving, value = subUrl,
                                onValueChange = { subUrl = it; error = null },
                                label = { Text(if (showImport) "JSON, Base64 или vless://" else "Ссылка на подписку") },
                                singleLine = !showImport,
                                visualTransformation = if (showImport) VisualTransformation.None else PasswordVisualTransformation(),
                                minLines = if (showImport) 3 else 1,
                                maxLines = if (showImport) 6 else 1,
                                isError = error != null,
                                modifier = Modifier.fillMaxWidth()
                            )
                            error?.let { Text(it, color = Rose, fontSize = 13.sp) }
                            if (!showImport) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Отправлять ID устройства (HWID)", Modifier.weight(1f), fontSize = 13.sp)
                                    Switch(enabled = !saving, checked = sendHwid, onCheckedChange = { sendHwid = it })
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            Button(
                                enabled = !saving && subUrl.isNotBlank(),
                                onClick = {
                                    saving = true
                                    scope.launch {
                                        try {
                                            val ok = vm.saveSubscription(subName.trim(), subUrl, showImport, sendHwid)
                                            error = when {
                                                ok -> { subName = ""; subUrl = ""; null }
                                                showImport -> "Серверы не найдены. Проверьте формат списка."
                                                subs.any { it.url == subUrl.trim() } -> "Эта подписка уже добавлена."
                                                else -> "Укажите адрес HTTP(S). Для vless:// выберите «Из текста»."
                                            }
                                        } catch (_: java.io.IOException) {
                                            error = "Не удалось записать данные. Проверьте место на устройстве."
                                        } finally {
                                            saving = false
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text(if (saving) "Сохранение…" else if (showImport) "Импортировать" else "Добавить подписку") }
                        }
                    }
                }

                if (subs.any { it.url.isNotBlank() }) {
                    item {
                        OutlinedButton(
                            onClick = { vm.refreshAllSubscriptions() },
                            enabled = refreshing.isEmpty(),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Rounded.Refresh, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(if (refreshing.isEmpty()) "Обновить все подписки" else "Обновление…")
                        }
                    }
                }

                items(subs, key = { it.id }) { s ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                        border = BorderStroke(1.dp, if (s.lastError.isNotBlank()) Rose else BorderDark)
                    ) {
                        Column(modifier = Modifier.padding(12.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(subscriptionName(s.name), fontWeight = FontWeight.SemiBold, color = TextPrimary)
                                    val source = when {
                                        s.id in refreshing -> "Обновление…"
                                        s.url.isBlank() -> "Из текста"
                                        s.sendHwid -> "HWID включён"
                                        else -> "HWID выключен"
                                    }
                                    Text("Серверов: ${s.serverCount} · $source", fontSize = 12.sp, color = TextSecondary)
                                    if (s.expireEpochSec > 0) {
                                        val until = SimpleDateFormat("dd.MM.yyyy", androidx.compose.ui.platform.LocalConfiguration.current.locales[0]).format(Date(s.expireEpochSec * 1000))
                                        Text("До $until", fontSize = 12.sp, color = TextSecondary)
                                    }
                                    if (s.totalBytes > 0) Text("Осталось " + volume((s.totalBytes - s.downloadBytes - s.uploadBytes).coerceAtLeast(0)), fontSize = 12.sp)
                                    if (s.downloadBytes > 0) {
                                        val gb = s.downloadBytes / (1024.0 * 1024.0 * 1024.0)
                                        Text("Трафик: ${"%.1f".format(gb)} ГБ", fontSize = 11.sp, color = TextSecondary)
                                    }
                                    if (s.lastError.isNotBlank()) {
                                        Text(s.lastError, fontSize = 12.sp, color = Rose)
                                    }
                                }
                                if (s.url.isNotBlank()) Switch(enabled = s.id !in refreshing, checked = s.sendHwid, onCheckedChange = { vm.toggleSubscriptionHwid(s.id, it) })
                                IconButton(onClick = { pending = s }) {
                                    Icon(Icons.Rounded.Delete, contentDescription = "Удалить", tint = Rose)
                                }
                            }
                        }
                    }
                }
            }

            1 -> LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Text("Внешний вид", color = Emerald, fontWeight = FontWeight.SemiBold)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Новогодняя шапка", Modifier.weight(1f))
                        Switch(settings.festiveHat, { on -> vm.updateSettings { it.copy(festiveHat = on) } })
                    }
                }
                item { SharingCard(vm) }
                item { ModemCard(vm) }
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                        border = BorderStroke(1.dp, BorderDark)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text("Сеть и DNS", fontWeight = FontWeight.SemiBold, color = TextPrimary)
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("Умный Split-DNS (RU локально, зарубеж через VPN)", fontSize = 13.sp, color = TextPrimary, modifier = Modifier.weight(1f))
                                Switch(
                                    checked = settings.splitDnsEnabled,
                                    onCheckedChange = { v -> vm.updateSettings { it.copy(splitDnsEnabled = v) } }
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("QUIC для видео, если сервер его пропускает", fontSize = 13.sp, color = TextPrimary, modifier = Modifier.weight(1f))
                                Switch(
                                    checked = settings.quicEnabled,
                                    onCheckedChange = { v -> vm.updateSettings { it.copy(quicEnabled = v) } }
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Автозапуск после перезагрузки", fontSize = 13.sp, color = TextPrimary)
                                    Text("Если VPN был включён, он включится сам.", fontSize = 11.sp, color = TextSecondary)
                                }
                                Switch(
                                    checked = settings.startAfterBoot,
                                    onCheckedChange = { v -> vm.updateSettings { it.copy(startAfterBoot = v) } }
                                )
                            }
                            BackgroundRow()
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text("Прозрачный режим", fontSize = 13.sp, color = TextPrimary)
                                    Text("Приложения не видят VPN, значка сверху нет. Нужен root.", fontSize = 11.sp, color = TextSecondary)
                                }
                                Switch(checked = settings.transparentMode, onCheckedChange = vm::setTransparentMode)
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "В режиме «Авто» локальные сети идут напрямую. При выключенном Split-DNS все запросы идут через доступный VPN-сервер.",
                                fontSize = 11.sp,
                                color = TextSecondary
                            )
                        }
                    }
                }
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                        border = BorderStroke(1.dp, BorderDark)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text("TLS-адаптация и Root (nfqws)", fontWeight = FontWeight.SemiBold, color = TextPrimary)
                            Spacer(Modifier.height(4.dp))
                            Text(
                                if (rootAvailable) "Root (su) обнаружен — можно включить внешний бинарник nfqws для TCP и UDP."
                                else "Root запрашивается только при включении. Для обычной работы он не нужен.",
                                fontSize = 12.sp,
                                color = if (rootAvailable) Emerald else TextSecondary
                            )
                            Spacer(Modifier.height(8.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text("Режим ядра nfqws", color = TextPrimary)
                                Switch(
                                    checked = settings.rootNfqwsEnabled,
                                    enabled = true,
                                    onCheckedChange = { en -> vm.updateSettings { it.copy(rootNfqwsEnabled = en) } }
                                )
                            }
                            if (rootAvailable) {
                                OutlinedTextField(
                                    value = settings.nfqwsBinaryPath,
                                    onValueChange = { p -> vm.updateSettings { it.copy(nfqwsBinaryPath = p) } },
                                    label = { Text("Путь к nfqws") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Spacer(Modifier.height(6.dp))
                                OutlinedTextField(
                                    value = settings.nfqwsExtraPortsUdp,
                                    onValueChange = { p -> vm.updateSettings { it.copy(nfqwsExtraPortsUdp = p) } },
                                    label = { Text("UDP-порты (игры/Discord)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                        }
                    }
                }
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                        border = BorderStroke(1.dp, BorderDark)
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Text("О приложении", fontWeight = FontWeight.SemiBold, color = TextPrimary)
                            Spacer(Modifier.height(6.dp))
                            Text(
                                "Щит AI v${BuildConfig.VERSION_NAME}",
                                fontSize = 13.sp,
                                color = TextPrimary
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(
                                "Сборка ${BuildConfig.BUILD_TYPE} · MIT License · Без зашитых подписок и ключей · На основе АвтоЩита от gtx225",
                                fontSize = 11.sp,
                                color = TextSecondary
                            )
                            if (vm.updates.supported) {
                                val update by vm.updates.state.collectAsState()
                                Spacer(Modifier.height(8.dp))
                                OutlinedButton({ vm.updates.check(manual = true) }, enabled = !update.checking && update.progress == null) {
                                    Text(when {
                                        update.checking -> "Проверяю…"
                                        update.found != null -> "Обновить до ${update.found?.version}"
                                        else -> "Проверить обновления"
                                    })
                                }
                                val answer = update.error.ifBlank { if (update.checkedAt > 0 && update.found == null) "Установлена последняя версия" else "" }
                                if (answer.isNotBlank()) Text(answer, fontSize = 12.sp, color = TextSecondary)
                            }
                            Spacer(Modifier.height(8.dp))
                            val repoUrl = "https://github.com/qOrionx/Shield-AI"
                            Text(
                                text = "GitHub: github.com/qOrionx/Shield-AI",
                                fontSize = 13.sp,
                                color = Indigo,
                                textDecoration = TextDecoration.Underline,
                                modifier = Modifier.clickable {
                                    context.startActivity(Intent(Intent.ACTION_VIEW, repoUrl.toUri()))
                                }
                            )
                        }
                    }
                }
            }

            2 -> Column(modifier = Modifier.fillMaxSize()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(selected = errorsOnly, onClick = { errorsOnly = !errorsOnly }, label = { Text("Ошибки и сбои") })
                    OutlinedButton(onClick = { vm.clearLogs() }) {
                        Text("Очистить")
                    }
                }
                Spacer(Modifier.height(8.dp))
                val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    itemsIndexed(if (errorsOnly) logs.filter { it.level == "WARN" || it.level == "ERROR" } else logs, key = { idx, it -> "${idx}-${it.ts}" }) { _, entry ->
                        val color = when (entry.level) {
                            "ERROR" -> Rose
                            "WARN" -> Amber
                            "SWITCH" -> Indigo
                            "WL" -> Amber
                            "DPI" -> Emerald
                            else -> TextSecondary
                        }
                        Card(
                            colors = CardDefaults.cardColors(containerColor = SurfaceDark),
                            border = BorderStroke(1.dp, BorderDark),
                            shape = RoundedCornerShape(8.dp)
                        ) {
                            Row(modifier = Modifier.padding(8.dp)) {
                                Text(
                                    "${fmt.format(Date(entry.ts))} [${entry.level}] ",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = color
                                )
                                Text(
                                    entry.message,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.sp,
                                    color = TextPrimary
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** Shown only while the system may stop the application. */
@Composable
private fun BackgroundRow() {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(BackgroundWork.allowed(context)) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        allowed = BackgroundWork.allowed(context)
    }
    if (allowed) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Работа в фоне", fontSize = 13.sp, color = TextPrimary)
            Text("Без неё телефон может выключить VPN ради батареи.", fontSize = 11.sp, color = Amber)
        }
        OutlinedButton({ runCatching { ask.launch(BackgroundWork.request(context)) } }) { Text("Разрешить", fontSize = 13.sp) }
    }
}
