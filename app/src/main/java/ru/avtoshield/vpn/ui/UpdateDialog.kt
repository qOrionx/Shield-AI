package ru.avtoshield.vpn.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.avtoshield.vpn.engine.Updates
import ru.avtoshield.vpn.ui.theme.Rose
import ru.avtoshield.vpn.ui.theme.TextSecondary

/** A new version is out: what is new in it and one button. */
@Composable
fun UpdateDialog(updates: Updates) {
    val state by updates.state.collectAsStateWithLifecycle()
    val release = state.found ?: return
    if (state.asked) return
    val working = state.progress != null
    AlertDialog(
        onDismissRequest = { if (!working) updates.later() },
        title = { Text("Найдена новая версия ${release.version}") },
        text = {
            Column {
                if (release.notes.isNotBlank()) {
                    Text(release.notes, Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()), fontSize = 14.sp)
                    Spacer(Modifier.height(12.dp))
                }
                val progress = state.progress
                if (progress != null) {
                    LinearProgressIndicator({ progress }, Modifier.fillMaxWidth())
                    Spacer(Modifier.height(6.dp))
                    Text(if (state.installing) "Устанавливаю…" else "Скачиваю: ${(progress * 100).toInt()}%", fontSize = 13.sp, color = TextSecondary)
                } else {
                    Text("Серверы и настройки сохранятся.", fontSize = 13.sp, color = TextSecondary)
                }
                if (state.error.isNotBlank()) Text(state.error, fontSize = 13.sp, color = Rose)
            }
        },
        confirmButton = { TextButton({ updates.install() }, enabled = !working) { Text("Обновить") } },
        dismissButton = { TextButton({ updates.later() }, enabled = !working || state.installing) { Text("Позже") } }
    )
}
