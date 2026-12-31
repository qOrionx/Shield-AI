package ru.avtoshield.vpn.ui

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ru.avtoshield.vpn.engine.ModemTuner
import ru.avtoshield.vpn.ui.theme.*

internal fun ModemTuner.Band.title() = megahertz?.let { "$it МГц" } ?: "Диапазон $number"

@Composable
fun ModemCard(vm: MainViewModel) {
    val modem by vm.modem.collectAsStateWithLifecycle()
    if (!modem.available) return
    val current = modem.bands.firstOrNull { it.number == modem.locked }
    Hint(when {
        modem.searching -> "Проверяю диапазоны, до минуты. Интернет в это время прерывается."
        modem.failed -> "Подобрать не вышло, включены все диапазоны."
        current != null -> "Закреплён самый быстрый: ${current.title()}. Если он пропадёт, вернутся все."
        else -> "Телефон держится за самый громкий диапазон, но быстрее бывает другой. Подбор проверит все и оставит лучший."
    }, if (modem.failed) Rose else TextSecondary)
    Spacer(Modifier.height(16.dp))
    if (modem.bands.isNotEmpty() && !modem.searching) {
        Group {
            modem.bands.forEachIndexed { index, b ->
                Item(b.title(), line = index > 0, titleColor = if (b.number == modem.locked) Emerald else TextPrimary,
                    value = "${b.mbps.toInt()} Мбит/с · ${b.pingMs} мс")
            }
        }
        Spacer(Modifier.height(16.dp))
    }
    MainButton(if (modem.searching) "Проверяю…" else "Подобрать", enabled = !modem.searching) { vm.tuneModem(true) }
    if (modem.locked > 0 && !modem.searching) SecondButton("Вернуть все") { vm.tuneModem(false) }
}
