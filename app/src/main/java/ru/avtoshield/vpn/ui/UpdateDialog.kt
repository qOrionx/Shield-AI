package ru.avtoshield.vpn.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.avtoshield.vpn.engine.Updates
import ru.avtoshield.vpn.ui.theme.BgDark
import ru.avtoshield.vpn.ui.theme.BorderDark
import ru.avtoshield.vpn.ui.theme.Emerald
import ru.avtoshield.vpn.ui.theme.Rose
import ru.avtoshield.vpn.ui.theme.SurfaceDark
import ru.avtoshield.vpn.ui.theme.TextPrimary
import ru.avtoshield.vpn.ui.theme.TextSecondary

/** A new version is out: what has changed and one button. As tall as the list of changes, a long one scrolls. */
@Composable
fun UpdateDialog(updates: Updates) {
    val state by updates.state.collectAsStateWithLifecycle()
    val release = state.found ?: return
    if (state.asked) return
    val progress = state.progress
    val screen = LocalConfiguration.current.screenHeightDp.dp
    Dialog(onDismissRequest = { if (progress == null) updates.later() }) {
        Surface(Modifier.widthIn(max = 420.dp), RoundedCornerShape(28.dp), SurfaceDark, border = BorderStroke(1.dp, BorderDark)) {
            Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Найдено новое обновление", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = TextPrimary, textAlign = TextAlign.Center)
                Text("Версия ${release.version}", Modifier.padding(top = 4.dp), fontSize = 13.sp, color = TextSecondary)
                if (release.changes.isNotEmpty()) Column(
                    Modifier.fillMaxWidth().padding(top = 18.dp).heightIn(max = screen * 0.45f).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    release.changes.forEach { change ->
                        Row {
                            Text("•", Modifier.padding(end = 10.dp), fontSize = 15.sp, color = Emerald)
                            Text(change, fontSize = 15.sp, lineHeight = 20.sp, color = TextPrimary)
                        }
                    }
                }
                if (state.error.isNotBlank())
                    Text(state.error, Modifier.padding(top = 14.dp), fontSize = 13.sp, color = Rose, textAlign = TextAlign.Center)
                if (progress != null) {
                    LinearProgressIndicator({ progress }, Modifier.fillMaxWidth().padding(top = 24.dp), color = Emerald, trackColor = BorderDark)
                    Text(
                        if (state.installing) "Устанавливаю…" else "Скачиваю: ${(progress * 100).toInt()}%",
                        Modifier.padding(top = 10.dp, bottom = 6.dp), fontSize = 13.sp, color = TextSecondary
                    )
                } else {
                    Button(
                        { updates.install() }, Modifier.fillMaxWidth().padding(top = 22.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = Emerald, contentColor = BgDark)
                    ) { Text("Обновить", Modifier.padding(vertical = 4.dp), fontSize = 16.sp, fontWeight = FontWeight.SemiBold) }
                    TextButton({ updates.later() }) { Text("Позже", color = TextSecondary) }
                }
            }
        }
    }
}
