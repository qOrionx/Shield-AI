package ru.avtoshield.vpn.ui

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.compose.foundation.Image
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.avtoshield.vpn.model.AppRule
import ru.avtoshield.vpn.model.AppRuleMode
import ru.avtoshield.vpn.model.AppRuntimeState
import ru.avtoshield.vpn.model.RouteKind
import ru.avtoshield.vpn.model.ServerEntry
import ru.avtoshield.vpn.ui.theme.*
import ru.avtoshield.vpn.widget.ServerName

private enum class AppFilter(val title: String) { ALL("Все"), SHIELD("Со Щитом"), DIRECT("Напрямую"), RULES("Выбрано вами"), BAD("Не открываются") }

private val AppRuntimeState.shielded get() = currentRoute == RouteKind.VPN || currentRoute == RouteKind.DPI_BYPASS

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AppsScreen(vm: MainViewModel) {
    val appStates by vm.appStates.collectAsStateWithLifecycle()
    val rules by vm.rules.collectAsStateWithLifecycle()
    val servers by vm.servers.collectAsStateWithLifecycle()
    var query by rememberSaveable { mutableStateOf("") }
    var filter by rememberSaveable { mutableStateOf(AppFilter.ALL) }
    var system by rememberSaveable { mutableStateOf(false) }
    var editing by remember { mutableStateOf<AppRuntimeState?>(null) }
    val context = LocalContext.current
    val names = remember(servers) { servers.associate { it.key to ServerName.land(it.label) } }
    fun chosenByUser(app: AppRuntimeState) = (rules[app.packageName]?.mode ?: AppRuleMode.AUTO) != AppRuleMode.AUTO

    val shown = remember(appStates, query, filter, system, rules) {
        appStates.values
            .filter { system || query.isNotBlank() || !it.isSystem && it.appLabel != it.packageName } // without a name it is a part of the system
            .filter { query.isBlank() || it.appLabel.contains(query, true) || it.packageName.contains(query, true) }
            .filter {
                when (filter) {
                    AppFilter.ALL -> true
                    AppFilter.SHIELD -> it.shielded
                    AppFilter.DIRECT -> it.currentRoute == RouteKind.DIRECT
                    AppFilter.RULES -> chosenByUser(it)
                    AppFilter.BAD -> !it.healthOk
                }
            }
            .sortedWith(compareByDescending<AppRuntimeState> { it.lastActiveMs }.thenBy { it.appLabel.lowercase() })
    }
    val groups = remember(shown) {
        listOf("Со Щитом" to shown.filter { it.shielded }, "Напрямую" to shown.filter { it.currentRoute == RouteKind.DIRECT },
            "Без интернета" to shown.filter { it.currentRoute == RouteKind.BLOCK }).filter { it.second.isNotEmpty() }
    }

    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp)) {
        item {
            ScreenTitle("Приложения")
            SearchField(query, "Поиск") { query = it }
            Row(Modifier.padding(top = 12.dp).horizontalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
                AppFilter.entries.filter { f ->
                    f == filter || when (f) {
                        AppFilter.RULES -> appStates.values.any(::chosenByUser)
                        AppFilter.BAD -> appStates.values.any { !it.healthOk }
                        else -> true
                    }
                }.forEach { f -> Chip(f.title, filter == f) { filter = f } }
                Chip("Системные", system) { system = !system }
            }
        }
        if (appStates.size in 1..19) item {
            Spacer(Modifier.height(16.dp))
            Group {
                Item("Видно только ${appStates.size}", icon = Icons.Rounded.ErrorOutline, tint = Amber, line = false, arrow = true,
                    note = "Разрешите доступ к списку приложений в настройках телефона.", onClick = {
                        context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            .setData(Uri.fromParts("package", context.packageName, null)))
                    })
                Item("Обновить список", icon = Icons.Rounded.Refresh, onClick = { vm.refreshInstalledApps() })
            }
        }
        if (groups.isEmpty()) item {
            Hint(if (appStates.isEmpty()) "Список приложений пока пуст." else "Ничего не найдено.")
            SecondButton(if (appStates.isEmpty()) "Обновить" else "Показать все") {
                if (appStates.isEmpty()) vm.refreshInstalledApps() else { query = ""; filter = AppFilter.ALL }
            }
        }
        groups.forEach { (title, apps) ->
            item(key = title) { GroupTitle("$title · ${apps.size}") }
            itemsIndexed(apps, key = { _, app -> app.packageName }) { index, app ->
                AppItem(app, chosenByUser(app), app.currentServerKey?.let { names[it] }, Modifier.partOfGroup(index, apps.size), index > 0) { editing = app }
            }
        }
    }

    editing?.let { target ->
        ModalBottomSheet({ editing = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Panel) {
            AppRuleSheet(target, rules[target.packageName] ?: AppRule(target.packageName), servers.filter { it.supported },
                save = { vm.updateAppRule(it); editing = null },
                probe = { vm.probeSingleApp(target.packageName); editing = null },
                forget = { vm.resetAppScores(target.packageName); editing = null })
        }
    }
}

@Composable
fun SearchField(text: String, hint: String, change: (String) -> Unit) = TextField(
    text, change, Modifier.fillMaxWidth(), singleLine = true, shape = CircleShape,
    placeholder = { Text(hint) }, leadingIcon = { Icon(Icons.Rounded.Search, null) },
    trailingIcon = if (text.isEmpty()) null else ({ IconButton({ change("") }) { Icon(Icons.Rounded.Close, "Очистить") } }),
    colors = TextFieldDefaults.colors(
        focusedContainerColor = Panel, unfocusedContainerColor = Panel,
        focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent
    )
)

@Composable
private fun AppItem(app: AppRuntimeState, chosen: Boolean, server: String?, modifier: Modifier, line: Boolean, click: () -> Unit) {
    val note = when {
        !app.healthOk -> "Не открывается, Щит ищет путь"
        chosen -> "Выбрано вами"
        app.currentRoute == RouteKind.VPN -> server ?: "Через сервер"
        app.currentRoute == RouteKind.DPI_BYPASS -> "Ускорение без сервера"
        app.currentRoute == RouteKind.BLOCK -> ""
        else -> ""
    }
    val (value, color) = when (app.currentRoute) {
        RouteKind.VPN -> "VPN" to Emerald
        RouteKind.DPI_BYPASS -> "Ускорен" to Amber
        RouteKind.BLOCK -> "" to Rose
        RouteKind.DIRECT -> "" to TextSecondary
    }
    Item(app.appLabel.ifBlank { app.packageName }, modifier, note = note, noteColor = if (app.healthOk) TextSecondary else Rose,
        value = value, valueColor = color, line = line, onClick = click, leadWidth = 40.dp, lead = { AppIcon(app.packageName) })
}

@Composable
private fun AppIcon(name: String) {
    val packages = LocalContext.current.packageManager
    val icon by produceState<ImageBitmap?>(null, name) {
        value = withContext(Dispatchers.IO) { runCatching { packages.getApplicationIcon(name).toBitmap(120, 120).asImageBitmap() }.getOrNull() }
    }
    icon?.let { Image(it, null, Modifier.size(40.dp)) } ?: Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(PanelHigh))
}

@Composable
private fun AppRuleSheet(app: AppRuntimeState, rule: AppRule, servers: List<ServerEntry>, save: (AppRule) -> Unit, probe: () -> Unit, forget: () -> Unit) {
    var pinning by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
        Text(app.appLabel.ifBlank { app.packageName }, Modifier.padding(horizontal = 16.dp), fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
        Text(app.packageName, Modifier.padding(horizontal = 16.dp), fontSize = 14.sp, color = TextSecondary)
        if (app.lastReason.isNotBlank()) Hint(app.lastReason)
        if (app.recentDomains.isNotEmpty()) Hint("Недавно: " + app.recentDomains.take(4).joinToString(", "))
        GroupTitle(if (pinning) "Выберите сервер" else "Как открывать")
        if (pinning) servers.forEachIndexed { index, s ->
            Item(s.label, line = index > 0, lead = { RadioButton(rule.mode == AppRuleMode.PIN_SERVER && s.key == rule.pinnedServerKey, null) },
                onClick = { save(rule.copy(mode = AppRuleMode.PIN_SERVER, pinnedServerKey = s.key)) })
        } else {
            ROUTES.forEachIndexed { index, (mode, title, note) ->
                val own = mode == AppRuleMode.PIN_SERVER
                Item(title, line = index > 0, note = if (own && rule.mode == mode) servers.find { it.key == rule.pinnedServerKey }?.label ?: note else note,
                    enabled = !own || servers.isNotEmpty(), arrow = own, leadWidth = 24.dp,
                    lead = { RadioButton(rule.mode == mode, null) },
                    onClick = { if (own) pinning = true else save(rule.copy(mode = mode)) })
            }
            GroupTitle("Ещё")
            Item("Проверить сейчас", icon = Icons.Rounded.Refresh, line = false, onClick = probe)
            Item("Забыть прошлые проверки", icon = Icons.Rounded.History, onClick = forget)
        }
    }
}

private val ROUTES = listOf(
    Triple(AppRuleMode.AUTO, "Решает Щит", "Сам находит рабочий путь"),
    Triple(AppRuleMode.FORCE_DIRECT, "Всегда напрямую", "Для банков и Госуслуг"),
    Triple(AppRuleMode.FORCE_DPI, "Ускорять без сервера", "Например, YouTube"),
    Triple(AppRuleMode.FORCE_VPN_AUTO, "Всегда через VPN", "Лучший сервер выберет Щит"),
    Triple(AppRuleMode.PIN_SERVER, "Через один сервер", "Сервер выберете вы"),
    Triple(AppRuleMode.BLOCK, "Закрыть интернет", "Приложение останется без сети")
)
