package ru.avtoshield.vpn.ui

import android.content.ClipboardManager
import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import ru.avtoshield.vpn.BuildConfig
import ru.avtoshield.vpn.model.SubscriptionConfig
import ru.avtoshield.vpn.model.ThemeChoice
import ru.avtoshield.vpn.ui.theme.*
import ru.avtoshield.vpn.vpn.BackgroundWork
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Rare things have pages of their own, so that the first one stays short. */
private const val MAIN = ""
private const val ADD = "add"
private const val SHARE = "share"
private const val MODEM = "modem"
private const val EXPERT = "expert"
private const val SPEEDUP = "speedup"
private const val LOG = "log"
private const val REPORTS = "reports"
private const val SUBSCRIPTION = "subscription:"

@Composable
fun SettingsLogScreen(vm: MainViewModel, page: String, open: (String) -> Unit) {
    val back = { open(if (page == SPEEDUP) EXPERT else MAIN) }
    BackHandler(page != MAIN) { back() }
    val subs by vm.subscriptions.collectAsStateWithLifecycle()
    if (page == LOG) return LogPage(vm, back)
    if (page == SPEEDUP) return SpeedupPage(vm, back)
    if (page == REPORTS) return ReportsPage(vm, back)
    key(page) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).imePadding().padding(horizontal = 16.dp).padding(top = 8.dp, bottom = 16.dp)) {
            when {
                page == ADD -> AddPage(vm, subs, back)
                page == SHARE -> { ScreenTitle("Раздача интернета", back); SharingCard(vm) }
                page == MODEM -> { ScreenTitle("Мобильная связь", back); ModemCard(vm) }
                page == EXPERT -> ExpertPage(vm, back) { open(SPEEDUP) }
                page.startsWith(SUBSCRIPTION) -> subs.find { SUBSCRIPTION + it.id == page }?.let { SubscriptionPage(vm, it, back) }
                    ?: LaunchedEffect(Unit) { back() }
                else -> MainPage(vm, subs, open)
            }
        }
    }
}

/** Opened from other screens. */
const val ADD_SUBSCRIPTION = ADD

@Composable
private fun MainPage(vm: MainViewModel, subs: List<SubscriptionConfig>, open: (String) -> Unit) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    val modem by vm.modem.collectAsStateWithLifecycle()
    val root by vm.rootAvailable.collectAsStateWithLifecycle()
    val context = LocalContext.current
    LaunchedEffect(root) { vm.refreshModem() }

    ScreenTitle("Настройки")
    GroupTitle("Подписки")
    Group {
        subs.forEachIndexed { index, s ->
            Item(subscriptionName(s.name), icon = Icons.Rounded.Dns, line = index > 0, arrow = true, onClick = { open(SUBSCRIPTION + s.id) },
                note = if (s.id in refreshing) "Обновляется…" else s.lastError.ifBlank { serversAndTerm(s) },
                noteColor = if (s.lastError.isNotBlank() && s.id !in refreshing) Rose else TextSecondary)
        }
        if (subs.any { it.url.isNotBlank() }) Item(if (refreshing.isEmpty()) "Обновить подписки" else "Обновляются…", icon = Icons.Rounded.Refresh,
            titleColor = Emerald, enabled = refreshing.isEmpty(), onClick = { vm.refreshAllSubscriptions() })
        Item("Добавить подписку", icon = Icons.Rounded.Add, titleColor = Emerald, line = subs.isNotEmpty(), onClick = { open(ADD) })
    }

    GroupTitle("Работа без вашего участия")
    Group {
        SwitchItem("Автозапуск", settings.startAfterBoot, { v -> vm.updateSettings { it.copy(startAfterBoot = v) } },
            Icons.Rounded.PowerSettingsNew, "После перезагрузки телефона", line = false)
        BackgroundRow()
    }

    GroupTitle("Внешний вид")
    Group {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
            Text("Тема", Modifier.padding(bottom = 10.dp), fontSize = 16.sp, lineHeight = 22.sp, color = TextPrimary)
            Segments(listOf(ThemeChoice.DARK to "Чёрная", ThemeChoice.LIGHT to "Светлая", ThemeChoice.SYSTEM to "Как в системе"),
                settings.theme, listOf(1f, 1f, 1.35f)) { v -> vm.updateSettings { it.copy(theme = v) } }
        }
        SwitchItem("Новогодняя шапка", settings.festiveHat, { v -> vm.updateSettings { it.copy(festiveHat = v) } }, Icons.Rounded.AcUnit)
    }

    GroupTitle("Сеть")
    Group {
        Item("Раздача интернета", icon = Icons.Rounded.WifiTethering, line = false, arrow = true, onClick = { open(SHARE) })
        if (modem.available) Item("Мобильная связь", icon = Icons.Rounded.SignalCellularAlt, arrow = true, onClick = { open(MODEM) })
        Item("Для опытных", icon = Icons.Rounded.Tune, arrow = true, onClick = { open(EXPERT) })
    }

    GroupTitle("Приложение")
    Group {
        if (vm.updates.supported) {
            val update by vm.updates.state.collectAsStateWithLifecycle()
            Item(if (update.found == null) "Проверить обновления" else "Обновить до ${update.found?.version}", icon = Icons.Rounded.SystemUpdate, line = false,
                enabled = !update.checking && update.progress == null, onClick = { vm.updates.check(manual = true) },
                note = if (update.checking) "Проверяю…" else update.error.ifBlank { if (update.checkedAt > 0 && update.found == null) "Стоит последняя версия" else "" })
        }
        Item("Журнал", icon = Icons.Rounded.Description, line = vm.updates.supported, arrow = true, onClick = { open(LOG) })
        val reports by vm.reports.info.collectAsStateWithLifecycle()
        if (reports.invited) Item("Отчёты о сбоях", icon = Icons.Rounded.BugReport, value = if (reports.on) "Включены" else "Выключены", arrow = true, onClick = { open(REPORTS) })
        Item("Щит AI ${BuildConfig.VERSION_NAME}", icon = Icons.Rounded.Info, note = "Открытый код. Основа: АвтоЩит", arrow = true, onClick = {
            runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, "https://github.com/qOrionx/Shield-AI".toUri())) }
        })
    }
}

@Composable
private fun day(epochSec: Long) = SimpleDateFormat("d MMMM yyyy", LocalConfiguration.current.locales[0]).format(Date(epochSec * 1000))

@Composable
private fun serversAndTerm(s: SubscriptionConfig) =
    servers(s.serverCount) + if (s.expireEpochSec > 0) " · до ${SimpleDateFormat("dd.MM.yyyy", Locale.ROOT).format(Date(s.expireEpochSec * 1000))}" else ""

internal fun servers(n: Int) = "$n " + when {
    n % 100 in 11..14 -> "серверов"
    n % 10 == 1 -> "сервер"
    n % 10 in 2..4 -> "сервера"
    else -> "серверов"
}

/** Shows what the system allows now: the answer is given in a window of the system. */
@Composable
private fun BackgroundRow() {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(BackgroundWork.allowed(context)) }
    LifecycleResumeEffect(Unit) { allowed = BackgroundWork.allowed(context); onPauseOrDispose { } }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { allowed = BackgroundWork.allowed(context) }
    Item("Работа в фоне", icon = Icons.Rounded.BatteryChargingFull, note = if (allowed) "" else "Телефон может выключить VPN ради батареи",
        noteColor = if (allowed) TextSecondary else Amber, value = if (allowed) "Разрешена" else "Разрешить", valueColor = Emerald,
        onClick = if (allowed) null else ({ runCatching { ask.launch(BackgroundWork.request(context)) } }))
}

@Composable
private fun AddPage(vm: MainViewModel, subs: List<SubscriptionConfig>, back: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var fromText by rememberSaveable { mutableStateOf(false) }
    var name by rememberSaveable { mutableStateOf("") }
    // Not kept by the system: it is a key.
    var input by remember { mutableStateOf("") }
    var sendHwid by rememberSaveable { mutableStateOf(true) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf("") }

    ScreenTitle("Новая подписка", back)
    GroupTitle("Самый простой способ")
    MainButton("Вставить скопированное") {
        val clip = context.getSystemService(ClipboardManager::class.java).primaryClip
        vm.offer(clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty())
    }
    Hint("Скопируйте сообщение со ссылкой или сервером, остальное Щит определит сам.")

    GroupTitle("Вручную")
    Group {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(12.dp)) {
            Segments(listOf(false to "По ссылке", true to "Из текста"), fromText) { if (!saving) { fromText = it; error = "" } }
            OutlinedTextField(input, { input = it; error = "" }, Modifier.fillMaxWidth(), enabled = !saving, isError = error.isNotBlank(),
                label = { Text(if (fromText) "JSON, Base64 или vless://" else "Ссылка на подписку") }, singleLine = !fromText,
                visualTransformation = if (fromText) VisualTransformation.None else PasswordVisualTransformation(),
                minLines = if (fromText) 3 else 1, maxLines = if (fromText) 6 else 1, shape = RoundedCornerShape(14.dp))
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), enabled = !saving, singleLine = true,
                label = { Text("Название, если хочется") }, shape = RoundedCornerShape(14.dp))
            if (error.isNotBlank()) Text(error, color = Rose, fontSize = 14.sp, lineHeight = 20.sp)
        }
        if (!fromText) SwitchItem("Отправлять номер устройства", sendHwid, { sendHwid = it }, note = "HWID: некоторые подписки без него не работают", enabled = !saving)
    }
    Spacer(Modifier.height(16.dp))
    MainButton(if (saving) "Сохраняю…" else "Добавить", enabled = !saving && input.isNotBlank()) {
        saving = true
        scope.launch {
            try {
                val ok = vm.saveSubscription(name.trim(), input, fromText, sendHwid)
                error = when {
                    ok -> ""
                    fromText -> "Серверы не найдены. Проверьте, весь ли текст скопирован."
                    subs.any { it.url == input.trim() } -> "Эта подписка уже добавлена."
                    else -> "Это не похоже на ссылку. Для vless:// выберите «Из текста»."
                }
                if (ok) back()
            } catch (_: java.io.IOException) {
                error = "Не удалось сохранить. Проверьте место на телефоне."
            } finally {
                saving = false
            }
        }
    }
}

@Composable
private fun SubscriptionPage(vm: MainViewModel, s: SubscriptionConfig, back: () -> Unit) {
    val refreshing by vm.refreshing.collectAsStateWithLifecycle()
    var removing by remember { mutableStateOf(false) }
    if (removing) AlertDialog(
        onDismissRequest = { removing = false },
        title = { Text("Удалить «${subscriptionName(s.name)}»?") },
        text = { Text("Её серверы исчезнут из списка. Остальные подписки останутся.") },
        confirmButton = { TextButton({ vm.removeSubscription(s.id); removing = false; back() }) { Text("Удалить", color = Rose) } },
        dismissButton = { TextButton({ removing = false }) { Text("Отмена") } }
    )
    ScreenTitle(subscriptionName(s.name), back)
    if (s.lastError.isNotBlank()) Hint(s.lastError, Rose)
    Spacer(Modifier.height(12.dp))
    Group {
        Item("Серверы", line = false, value = s.serverCount.toString())
        if (s.expireEpochSec > 0) Item("Действует до", value = day(s.expireEpochSec))
        if (s.totalBytes > 0) Item("Осталось", value = volume((s.totalBytes - s.downloadBytes - s.uploadBytes).coerceAtLeast(0)))
        if (s.downloadBytes > 0) Item("Скачано", value = volume(s.downloadBytes))
        if (s.url.isNotBlank()) SwitchItem("Отправлять номер устройства", s.sendHwid, { vm.toggleSubscriptionHwid(s.id, it) },
            note = "HWID: некоторые подписки без него не работают", enabled = s.id !in refreshing)
    }
    Spacer(Modifier.height(16.dp))
    if (s.url.isNotBlank()) MainButton(if (refreshing.isEmpty()) "Обновить" else "Обновляется…", enabled = refreshing.isEmpty()) { vm.refreshAllSubscriptions() }
    SecondButton("Удалить подписку", color = Rose) { removing = true }
}

@Composable
private fun ExpertPage(vm: MainViewModel, back: () -> Unit, openSpeedup: () -> Unit) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val root by vm.rootAvailable.collectAsStateWithLifecycle()
    val running by vm.vpnRunning.collectAsStateWithLifecycle()
    val scanning by vm.scanning.collectAsStateWithLifecycle()
    val progress by vm.scanProgress.collectAsStateWithLifecycle()
    val status by vm.wlCheckStatus.collectAsStateWithLifecycle()

    ScreenTitle("Для опытных", back)
    Hint("Всё уже настроено. Меняйте, только если знаете зачем.")
    GroupTitle("Проверка")
    Group {
        Item(if (scanning) "Проверяю приложения…" else "Проверить все приложения", icon = Icons.Rounded.NetworkCheck, line = false,
            enabled = running && !scanning, note = if (!running) "Сначала включите VPN" else if (scanning) progress else "", onClick = { vm.scanAllApps() })
        Item("Определить режим сети", icon = Icons.Rounded.Refresh, enabled = running, note = status, onClick = { vm.checkWhitelistNow() })
    }
    GroupTitle("Сеть")
    Group {
        SwitchItem("Раздельный DNS", settings.splitDnsEnabled, { v -> vm.updateSettings { it.copy(splitDnsEnabled = v) } }, line = false,
            note = "Российские адреса ищет местный DNS, остальные идут через VPN")
        SwitchItem("QUIC для видео", settings.quicEnabled, { v -> vm.updateSettings { it.copy(quicEnabled = v) } },
            note = "Если сервер его пропускает")
        Item("Ускорение сайтов без сервера", note = "Способы, которые Щит подобрал", arrow = true, onClick = openSpeedup)
    }
    GroupTitle("С правами root")
    Group {
        SwitchItem("Прозрачный режим", settings.transparentMode, { vm.setTransparentMode(it) }, line = false,
            note = "Приложения не видят VPN, значка сверху нет")
        SwitchItem("Внешний nfqws", settings.rootNfqwsEnabled, { v -> vm.updateSettings { it.copy(rootNfqwsEnabled = v) } },
            note = if (root) "Root найден" else "Права запрашиваются только при включении")
        if (root && settings.rootNfqwsEnabled) Column(Modifier.padding(16.dp), Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(settings.nfqwsBinaryPath, { v -> vm.updateSettings { it.copy(nfqwsBinaryPath = v) } }, Modifier.fillMaxWidth(),
                label = { Text("Путь к nfqws") }, singleLine = true, shape = RoundedCornerShape(14.dp))
            OutlinedTextField(settings.nfqwsExtraPortsUdp, { v -> vm.updateSettings { it.copy(nfqwsExtraPortsUdp = v) } }, Modifier.fillMaxWidth(),
                label = { Text("UDP-порты для игр и Discord") }, singleLine = true, shape = RoundedCornerShape(14.dp))
        }
    }
}

@Composable
private fun SpeedupPage(vm: MainViewModel, back: () -> Unit) {
    val found by vm.dpiList.collectAsStateWithLifecycle()
    var domain by rememberSaveable { mutableStateOf("www.youtube.com") }
    LazyColumn(Modifier.fillMaxSize().imePadding().padding(horizontal = 16.dp), contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp)) {
        item {
            ScreenTitle("Ускорение сайтов", back)
            Hint("Щит подбирает способ сам, когда сайт тормозят. Здесь можно подобрать заранее.")
            Spacer(Modifier.height(16.dp))
            Group {
                Column(Modifier.padding(16.dp), Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(domain, { domain = it }, Modifier.fillMaxWidth(), label = { Text("Адрес сайта") }, singleLine = true, shape = RoundedCornerShape(14.dp))
                    MainButton("Подобрать", enabled = domain.isNotBlank()) { vm.autoTuneDomain(domain.trim()) }
                }
            }
            if (found.isNotEmpty()) GroupTitle("Уже подобрано")
        }
        itemsIndexed(found, key = { _, it -> "${it.networkId}|${it.domain}" }) { index, rec ->
            Item(rec.domain, Modifier.partOfGroup(index, found.size), line = index > 0, note = "${rec.latencyMs} мс", value = rec.strategy, valueColor = Amber)
        }
    }
}

@Composable
private fun LogPage(vm: MainViewModel, back: () -> Unit) {
    val logs by vm.logs.collectAsStateWithLifecycle()
    var failures by rememberSaveable { mutableStateOf(false) }
    val time = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    val shown = remember(logs, failures) { if (failures) logs.filter { it.level == "WARN" || it.level == "ERROR" } else logs }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp)) {
        item {
            ScreenTitle("Журнал", back)
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                Chip("Всё", !failures) { failures = false }
                Chip("Сбои", failures) { failures = true }
                Spacer(Modifier.weight(1f))
                TextButton({ vm.clearLogs() }) { Text("Очистить") }
            }
            if (shown.isEmpty()) Hint(if (failures) "Сбоев не было." else "Записей пока нет.")
        }
        itemsIndexed(shown, key = { index, it -> "$index-${it.ts}" }) { index, entry ->
            Column(Modifier.fillMaxWidth().partOfGroup(index, shown.size).then(if (index > 0) Modifier.lineAbove(16.dp) else Modifier)
                .padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text(time.format(Date(entry.ts)), fontSize = 13.sp, lineHeight = 18.sp, color = when (entry.level) {
                    "ERROR" -> Rose
                    "WARN", "WL" -> Amber
                    "SWITCH" -> Indigo
                    else -> TextSecondary
                })
                Text(entry.message, fontSize = 14.sp, lineHeight = 20.sp, color = TextPrimary)
            }
        }
    }
}
