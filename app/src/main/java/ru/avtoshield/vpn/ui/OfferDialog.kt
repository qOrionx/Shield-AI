package ru.avtoshield.vpn.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch
import ru.avtoshield.vpn.ui.theme.Rose
import java.net.URI

/** Asks before adding what was shared or pasted. Of a link only the site is shown: the rest of it is a key. */
@Composable
fun OfferDialog(vm: MainViewModel) {
    val offered by vm.offered.collectAsStateWithLifecycle()
    val found = offered ?: return
    var name by remember(found) { mutableStateOf("") }
    var error by remember(found) { mutableStateOf("") }
    var saving by remember(found) { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val close = { vm.offered.value = null }
    if (found.empty) {
        AlertDialog(onDismissRequest = close, title = { Text("Ссылка не найдена") },
            text = { Text("Скопируйте сообщение, в котором есть ссылка на подписку или сервер vless://, и попробуйте ещё раз.") },
            confirmButton = { TextButton(onClick = close) { Text("Понятно") } })
        return
    }
    val what = if (found.serverCount > 0) "Серверов: ${found.serverCount}"
        else "Сайт: " + found.subscriptions.joinToString { runCatching { URI(it).host }.getOrNull().orEmpty() }
    AlertDialog(
        onDismissRequest = close,
        title = { Text(if (found.serverCount > 0) "Добавить серверы?" else if (found.subscriptions.size > 1) "Добавить подписки?" else "Добавить подписку?") },
        text = {
            Column {
                Text(what)
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text("Название (необязательно)") })
                if (error.isNotBlank()) Text(error, color = Rose)
            }
        },
        confirmButton = {
            TextButton(enabled = !saving, onClick = {
                saving = true
                scope.launch {
                    error = vm.acceptOffer(found, name.trim())
                    saving = false
                    if (error.isBlank()) close()
                }
            }) { Text("Добавить") }
        },
        dismissButton = { TextButton(onClick = close) { Text("Отмена") } }
    )
}
