package ru.avtoshield.vpn.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.avtoshield.vpn.engine.ModemTuner
import ru.avtoshield.vpn.ui.theme.*

internal fun ModemTuner.Band.title() = megahertz?.let { "$it МГц" } ?: "Диапазон $number"

@Composable
fun ModemCard(vm: MainViewModel) {
    val modem by vm.modem.collectAsState()
    val root by vm.rootAvailable.collectAsState()
    LaunchedEffect(root) { vm.refreshModem() }
    if (!modem.available) return
    Card(colors = CardDefaults.cardColors(containerColor = SurfaceDark), border = BorderStroke(1.dp, BorderDark)) {
        Column(Modifier.padding(14.dp)) {
            Text("Мобильная связь", fontWeight = FontWeight.SemiBold, color = TextPrimary)
            Spacer(Modifier.height(4.dp))
            val current = modem.bands.firstOrNull { it.number == modem.locked }
            Text(when {
                modem.searching -> "Проверяю диапазоны, до минуты. Интернет в это время прерывается."
                modem.failed -> "Подобрать не вышло, включены все диапазоны."
                current != null -> "Закреплён самый быстрый: ${current.title()}. Если он пропадёт, вернутся все."
                else -> "Телефон держится за самый громкий диапазон, но быстрее бывает другой. Подбор проверит все и оставит лучший."
            }, fontSize = 12.sp, color = if (modem.failed) Rose else TextSecondary)
            if (modem.bands.isNotEmpty() && !modem.searching) {
                Spacer(Modifier.height(8.dp))
                modem.bands.forEach { b ->
                    val chosen = b.number == modem.locked
                    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                        Text(b.title(), Modifier.weight(1f), fontSize = 13.sp, color = if (chosen) Emerald else TextPrimary,
                            fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal)
                        Text("${b.mbps.toInt()} Мбит/с", Modifier.width(92.dp), fontSize = 13.sp, color = TextPrimary)
                        Text("${b.pingMs} мс", Modifier.width(56.dp), fontSize = 13.sp, color = TextSecondary)
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button({ vm.tuneModem(true) }, Modifier.weight(1f), enabled = !modem.searching) {
                    Text(if (modem.searching) "Проверяю…" else "Подобрать")
                }
                if (modem.locked > 0 && !modem.searching)
                    OutlinedButton({ vm.tuneModem(false) }, Modifier.weight(1f)) { Text("Вернуть все") }
            }
        }
    }
}
