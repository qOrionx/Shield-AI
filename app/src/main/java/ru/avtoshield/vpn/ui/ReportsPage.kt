package ru.avtoshield.vpn.ui

import android.os.Build
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.avtoshield.vpn.engine.Reports
import ru.avtoshield.vpn.ui.theme.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal const val WHAT = "Уйдут: сбои, перезапуски, скорость, смена сети и оператор, батарея и память, модель телефона."
internal const val NOT = "Не уйдут: сайты, приложения, переписка, адреса и ключи серверов."
internal const val HOW = "Отчёт зашифрован, прочитать его может только компьютер получателя. Письма передаёт сервис ntfy.sh, он видит адрес в интернете и время."

/** Nothing is sent before the owner of the phone agrees here. */
@Composable
fun InviteDialog(vm: MainViewModel) {
    val invited by vm.invited.collectAsStateWithLifecycle()
    val info by vm.reports.info.collectAsStateWithLifecycle()
    val update by vm.updates.state.collectAsStateWithLifecycle()
    val news by vm.updates.news.collectAsStateWithLifecycle()
    val own = invited == null
    // One window at a time: first the update and its news.
    if (own && (vm.askLater || info.asked || news.isNotEmpty() || update.found != null && !update.asked)) return
    val invite = invited ?: Reports.HOME
    var name by remember(invite) { mutableStateOf(Build.MODEL) }
    val close = { if (own) vm.reports.decline() else vm.invited.value = null }
    AlertDialog(
        // A tap past the window is not an answer: the question comes back at the next start.
        onDismissRequest = { if (own) vm.askLater = true else close() },
        title = { Text("Отправлять отчёты о сбоях?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(if (own) "Так разработчик этой сборки узнает о сбоях и починит их." else "Их получит компьютер того, кто прислал вам это приглашение.")
                Text(WHAT)
                Text(NOT)
                Text(HOW, fontSize = 13.sp, lineHeight = 18.sp, color = TextSecondary)
                OutlinedTextField(name, { name = it.take(40) }, singleLine = true, label = { Text("Как назвать этот телефон") }, shape = RoundedCornerShape(14.dp))
            }
        },
        confirmButton = { TextButton({ vm.reports.accept(invite, name.trim()); vm.invited.value = null }) { Text("Согласиться") } },
        dismissButton = { TextButton(close) { Text("Не нужно") } }
    )
}

@Composable
fun ReportsPage(vm: MainViewModel, back: () -> Unit) {
    val info by vm.reports.info.collectAsStateWithLifecycle()
    val events by vm.reports.events.collectAsStateWithLifecycle()
    val time = remember { SimpleDateFormat("dd.MM HH:mm:ss", Locale.getDefault()) }
    val shown = remember(events) { events.asReversed() }
    LazyColumn(Modifier.fillMaxSize().padding(horizontal = 16.dp), contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp)) {
        item {
            ScreenTitle("Отчёты о сбоях", back)
            Spacer(Modifier.height(12.dp))
            Group {
                SwitchItem("Отправлять отчёты", info.on, { vm.reports.turn(it) }, Icons.Rounded.BugReport, line = false,
                    note = if (info.on) "Можно выключить в любой момент" else "Ничего не записывается и не уходит")
                if (info.on) Item("Компьютер получил", value = if (info.receivedAt > 0) time.format(Date(info.receivedAt)) else "Пока ничего")
            }
            Hint("$WHAT $NOT $HOW")
            if (info.on) {
                Spacer(Modifier.height(16.dp))
                MainButton(if (info.sending) "Отправляю…" else "Отправить сейчас", enabled = !info.sending) { vm.reports.sendNow() }
                GroupTitle(if (shown.isEmpty()) "Всё доставлено" else "Ждёт доставки: ${shown.size}")
            }
        }
        itemsIndexed(shown, key = { _, it -> it.n }) { index, e ->
            Column(Modifier.fillMaxWidth().partOfGroup(index, shown.size).then(if (index > 0) Modifier.lineAbove(16.dp) else Modifier)
                .padding(horizontal = 16.dp, vertical = 10.dp)) {
                Text("${time.format(Date(e.t))} · ${e.k}", fontSize = 13.sp, lineHeight = 18.sp, color = if (e.p) Rose else TextSecondary)
                Text(e.m, fontSize = 14.sp, lineHeight = 20.sp, color = TextPrimary)
                if (e.s.isNotBlank()) Text(e.s, fontSize = 13.sp, lineHeight = 18.sp, color = TextSecondary)
            }
        }
    }
}
