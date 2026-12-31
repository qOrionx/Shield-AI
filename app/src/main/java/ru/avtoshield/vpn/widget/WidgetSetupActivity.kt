package ru.avtoshield.vpn.widget

import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.os.SystemClock
import android.widget.FrameLayout
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import ru.avtoshield.vpn.ui.theme.AvtoShieldTheme
import ru.avtoshield.vpn.ui.theme.Ground
import ru.avtoshield.vpn.ui.theme.TextPrimary
import ru.avtoshield.vpn.ui.theme.TextSecondary
import ru.avtoshield.vpn.vpn.VpnState

/** Opens when a widget is added and by a long press on it. */
class WidgetSetupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val answer = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        setResult(RESULT_CANCELED, answer)
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID) return finish()
        val sample = WidgetData(VpnState.ONLINE, "🇸🇪 ⚡ ⭐ LTE 1", SystemClock.elapsedRealtime() - 754_000L, 86, true, true, "Мобильная сеть", "4.2 МБ/с", "310 КБ/с", "1.3 ГБ")

        setContent {
            AvtoShieldTheme((application as ru.avtoshield.vpn.AvtoShieldApp).brain.settings.value.theme) {
                var options by remember { mutableStateOf(WidgetOptions.of(this, id)) }
                Surface(color = Ground) {
                    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
                        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("Виджет", fontSize = 24.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
                            Row(Modifier.horizontalScroll(rememberScrollState()), Arrangement.spacedBy(14.dp), Alignment.CenterVertically) {
                                SAMPLES.forEach { (w, h) ->
                                    Preview(WidgetShape.fitting(w.toFloat(), h.toFloat()), Modifier.size(w.dp, h.dp), options, id, sample)
                                }
                            }
                            Text("Размер меняется на рабочем столе: удерживайте виджет и тяните за край. Здесь видно, как он выглядит в разных размерах: листайте вбок.",
                                fontSize = 13.sp, color = TextSecondary)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                WidgetLook.entries.forEach { look ->
                                    FilterChip(selected = options.look == look, onClick = { options = options.copy(look = look) }, label = { Text(look.title) })
                                }
                            }
                            Column {
                                WidgetInfo.entries.forEach { info ->
                                    fun flip() {
                                        val shown = if (info in options.shown) options.shown - info else options.shown + info
                                        options = options.copy(shown = WidgetInfo.entries.filter { it in shown })
                                    }
                                    Row(Modifier.fillMaxWidth().clickable { flip() }, verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(checked = info in options.shown, onCheckedChange = { flip() })
                                        Text(info.title, color = TextPrimary)
                                    }
                                }
                            }
                        }
                        Button(onClick = {
                            WidgetOptions.save(this@WidgetSetupActivity, id, options)
                            WidgetUpdater.restart(this@WidgetSetupActivity, id)
                            setResult(RESULT_OK, answer)
                            finish()
                        }, modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp)) { Text("Готово") }
                    }
                }
            }
        }
    }
}

private val SAMPLES = listOf(316 to 316, 316 to 200, 316 to 150, 316 to 110, 316 to 64, 210 to 200, 210 to 150, 150 to 230, 150 to 150, 150 to 64, 64 to 64)

/** The very views that the launcher draws. */
@Composable
private fun Preview(shape: WidgetShape, modifier: Modifier, options: WidgetOptions, id: Int, data: WidgetData) {
    AndroidView(factory = { FrameLayout(it) }, modifier = modifier) { box ->
        box.removeAllViews()
        box.addView(WidgetUpdater.build(box.context, shape, data, options, id).apply(box.context, box))
    }
}
