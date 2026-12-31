package ru.avtoshield.vpn.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import ru.avtoshield.vpn.ui.theme.*

@Composable
fun SharingCard(vm: MainViewModel) {
    val context = LocalContext.current
    val info by vm.sharing.collectAsState()
    val running by vm.vpnRunning.collectAsState()
    val settings by vm.settings.collectAsState()
    var slot by remember { mutableIntStateOf(0) }
    val scope = rememberCoroutineScope()
    var showCode by remember(info.address) { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val profile = info.profiles.getOrNull(slot)
        if (uri != null && profile != null) scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching { checkNotNull(context.contentResolver.openOutputStream(uri)).use { it.write(profile.toByteArray()) } }.isSuccess
            }
            notice = if (ok) "Профиль сохранён. Передайте его только своему устройству." else "Ошибка записи профиля"
        }
    }
    val active = info.address.isNotBlank()
    Hint("Включите VPN и точку доступа Wi‑Fi. Подключайте только свои устройства.")
    Spacer(Modifier.height(16.dp))
    Group {
        SwitchItem("Раздавать VPN", active, { vm.toggleShare(it) }, line = false, enabled = running, note = if (running) "" else "Сначала включите VPN")
        SwitchItem("Умная точка доступа", settings.smartSharing, { v -> vm.updateSettings { it.copy(smartSharing = v) } }, enabled = !active,
            note = if (settings.smartSharing) "Через WireGuard, у каждого гостя свой туннель" else "Обычный прокси, вводится в настройках сети гостя")
        Item("Настроить точку доступа", arrow = true, onClick = {
            runCatching { context.startActivity(Intent("android.settings.TETHER_SETTINGS")) }
                .onFailure { context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS)) }
        })
    }
    if (info.error.isNotBlank()) Hint(info.error, Amber)
    if (active && info.profiles.isNotEmpty()) {
        GroupTitle("Гости")
        Hint("Гость один раз сохраняет профиль в WireGuard, подключается к вашей сети Wi‑Fi и включает туннель. Если адрес шлюза изменится, его нужно поправить и в профиле.")
        Spacer(Modifier.height(12.dp))
        Group {
            Item("Шлюз", line = false, value = info.address, valueColor = Emerald)
            listOf("Android" to "Телефон", "Computer" to "Ноутбук").forEachIndexed { index, (name, title) ->
                Item(title, note = "Сохранить профиль", value = volume(info.totals.getOrNull(index) ?: 0L) + " ↓", arrow = true, onClick = {
                    slot = index
                    save.launch("Shield-$name.conf")
                })
            }
        }
        Spacer(Modifier.height(16.dp))
        MainButton("QR-код для телефона") { showCode = true }
        if (showCode) PairingCode(info.profiles.first()) { showCode = false }
        Hint("В профиле лежит личный ключ. После импорта удалите файл.", Amber)
        if (notice.isNotBlank()) Hint(notice)
    } else if (active) {
        GroupTitle("Для настроек гостя")
        Group {
            Item("Прокси", line = false, value = "${info.address}:8181")
            Item("Логин", value = "shield")
            Item("Пароль", value = info.password)
        }
        Hint("Работает только в приложениях, которые умеют прокси. Звонки и игры через него не идут.")
    }
    if (!active && settings.guestSeeds.isNotEmpty()) {
        if (confirmReset) AlertDialog(onDismissRequest = { confirmReset = false },
            title = { Text("Отключить старые профили?") },
            text = { Text("Гостей придётся подключить заново. Пароль прокси тоже изменится.") },
            confirmButton = { TextButton({ vm.updateSettings { it.copy(guestSeeds = emptyList()) }; confirmReset = false }) { Text("Отключить", color = Rose) } },
            dismissButton = { TextButton({ confirmReset = false }) { Text("Отмена") } })
        SecondButton("Отключить всех гостей", color = Rose) { confirmReset = true }
    }
}
