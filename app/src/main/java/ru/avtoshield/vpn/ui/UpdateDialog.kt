package ru.avtoshield.vpn.ui

import androidx.annotation.DrawableRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.avtoshield.vpn.BuildConfig
import ru.avtoshield.vpn.R
import ru.avtoshield.vpn.engine.Release
import ru.avtoshield.vpn.engine.Updates
import ru.avtoshield.vpn.ui.theme.*

/** One point of the release notes: "**Сам чинит связь.** Если VPN завис, он перезапустится." */
internal data class NewsLine(val title: String, val text: String, @param:DrawableRes val icon: Int) {
    companion object {
        /** The notes are written for people and carry no marks, so the picture is found by the words. The first match wins. */
        private val ICONS = listOf(
            "белы[ех]\\S* списк" to R.drawable.news_lists,
            "автозапуск|перезагруз|после включения телефона" to R.drawable.news_start,
            "уведомлен" to R.drawable.news_notice,
            "звон" to R.drawable.news_calls,
            "раздач|раздаёт" to R.drawable.news_share,
            "заряд|батаре|в фоне" to R.drawable.news_battery,
            "возвращ|после сбоя|вылет" to R.drawable.news_revive,
            "чинит|завис|связь" to R.drawable.news_repair,
            "(^|\\s)вид($|[\\s.,])|тема|тёмн|светл|иконк|оформлен|экран" to R.drawable.news_look,
            "быстр|скорост" to R.drawable.news_speed,
            "сервер|подписк" to R.drawable.news_servers,
            "wi.?fi|сет[ьи]|интернет" to R.drawable.news_network,
            "ошиб|исправ|отч[её]т" to R.drawable.news_bugs,
            "защит|безопас" to R.drawable.news_safe
        ).map { (words, icon) -> Regex(words, RegexOption.IGNORE_CASE) to icon }

        fun of(change: String): NewsLine {
            val end = change.indexOf(". ").takeIf { it in 1..44 }
            val title = if (end == null) change.trimEnd('.') else change.substring(0, end)
            val text = if (end == null) "" else change.substring(end + 2).trim()
            val icon = ICONS.firstOrNull { it.first.containsMatchIn(title) } ?: ICONS.firstOrNull { it.first.containsMatchIn(text) }
            return NewsLine(title, text, icon?.second ?: R.drawable.news_new)
        }
    }
}

/** What GitHub offers, and once after an update - what has changed. */
@Composable
fun UpdateDialog(updates: Updates) {
    val state by updates.state.collectAsStateWithLifecycle()
    val news by updates.news.collectAsStateWithLifecycle()
    val release = state.found
    if (release != null && !state.asked) Offer(updates, state, release)
    else if (news.isNotEmpty()) NewsSheet("Щит обновился", "Версия ${BuildConfig.VERSION_NAME}", news, updates::newsRead) {
        MainButton("Понятно", click = updates::newsRead)
    }
}

@Composable
private fun Offer(updates: Updates, state: Updates.State, release: Release) =
    NewsSheet("Доступно обновление", listOf("Версия ${release.version}", if (release.size > 0) volume(release.size) else "").filter { it.isNotBlank() }.joinToString(" · "),
        release.changes, updates::later) {
        val progress = state.progress
        if (state.error.isNotBlank()) Text(state.error, Modifier.padding(bottom = 16.dp), fontSize = 15.sp, lineHeight = 20.sp, color = Rose)
        if (progress == null) {
            MainButton("Обновить") { updates.install() }
            SecondButton("Позже", color = TextSecondary) { updates.later() }
        } else {
            LinearProgressIndicator({ progress }, Modifier.fillMaxWidth(), color = Emerald, trackColor = PanelHigh)
            Text(if (state.installing) "Устанавливаю, VPN вернётся сам" else "Скачиваю: ${(progress * 100).toInt()}%",
                Modifier.padding(top = 12.dp, bottom = 20.dp), fontSize = 15.sp, color = TextSecondary)
        }
    }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NewsSheet(title: String, note: String, changes: List<String>, close: () -> Unit, buttons: @Composable ColumnScope.() -> Unit) =
    ModalBottomSheet(close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Panel) {
        Column(Modifier.navigationBarsPadding().padding(horizontal = 24.dp).padding(bottom = 12.dp)) {
            Text(title, fontSize = 24.sp, lineHeight = 32.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
            Text(note, Modifier.padding(top = 4.dp), fontSize = 14.sp, lineHeight = 20.sp, color = TextSecondary)
            // The buttons stay in sight however long the list is.
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 24.dp, bottom = 28.dp), Arrangement.spacedBy(20.dp)) {
                changes.map(NewsLine::of).forEach { line ->
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        Image(painterResource(line.icon), null, Modifier.size(48.dp))
                        Column(Modifier.weight(1f).heightIn(min = 48.dp), Arrangement.Center) {
                            Text(line.title, fontSize = 16.sp, lineHeight = 22.sp, fontWeight = FontWeight.SemiBold, color = TextPrimary)
                            if (line.text.isNotBlank()) Text(line.text, Modifier.padding(top = 2.dp), fontSize = 15.sp, lineHeight = 20.sp, color = TextSecondary)
                        }
                    }
                }
            }
            buttons()
        }
    }
