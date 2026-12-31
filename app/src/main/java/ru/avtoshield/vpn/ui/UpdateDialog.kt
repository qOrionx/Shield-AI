package ru.avtoshield.vpn.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.avtoshield.vpn.engine.Release
import ru.avtoshield.vpn.engine.Updates
import ru.avtoshield.vpn.ui.stories.Scene
import ru.avtoshield.vpn.ui.theme.*

/** One point of the release notes: "**Сам чинит связь.** Если VPN завис, он перезапустится." */
internal data class NewsLine(val title: String, val text: String, val scene: Scene) {
    companion object {
        fun of(change: String): NewsLine {
            val end = change.indexOf(". ").takeIf { it in 1..44 }
            val title = if (end == null) change.trimEnd('.') else change.substring(0, end)
            val text = if (end == null) "" else change.substring(end + 2).trim()
            return NewsLine(title, text, Scene.of(title, text))
        }
    }
}

/** What GitHub offers. What has come with an update is told by NewsStories, and it goes first. */
@Composable
fun UpdateDialog(updates: Updates) {
    val state by updates.state.collectAsStateWithLifecycle()
    val news by updates.news.collectAsStateWithLifecycle()
    val release = state.found
    if (release != null && !state.asked && news.isEmpty()) Offer(updates, state, release)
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
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()).padding(top = 12.dp, bottom = 24.dp)) {
                changes.map(NewsLine::of).forEachIndexed { i, line ->
                    if (i > 0) HorizontalDivider(color = Line)
                    Column(Modifier.padding(vertical = 14.dp)) {
                        Text(line.title, fontSize = 17.sp, lineHeight = 23.sp, fontWeight = FontWeight.SemiBold, color = TextPrimary)
                        if (line.text.isNotBlank()) Text(line.text, Modifier.padding(top = 3.dp), fontSize = 15.sp, lineHeight = 21.sp, color = TextSecondary)
                    }
                }
            }
            buttons()
        }
    }
