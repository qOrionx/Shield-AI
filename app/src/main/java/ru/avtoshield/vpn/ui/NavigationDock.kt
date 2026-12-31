package ru.avtoshield.vpn.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import ru.avtoshield.vpn.ui.theme.*

@Composable
fun NavigationDock(tabs: List<Pair<String, ImageVector>>, current: Int, select: (Int) -> Unit) {
    val haptic = LocalHapticFeedback.current
    Surface(
        Modifier.navigationBarsPadding().padding(horizontal = 16.dp, vertical = 8.dp),
        shape = CircleShape, color = Panel, border = BorderStroke(1.dp, Line)
    ) {
        BoxWithConstraints(Modifier.fillMaxWidth().padding(4.dp)) {
            // The words stay with any letters of the phone, but grow only while they fit.
            val size = capped(11f, maxWidth / 305.dp)
            Row(Modifier.selectableGroup()) {
                tabs.forEachIndexed { index, (title, icon) ->
                    val chosen = index == current
                    val fill by animateColorAsState(if (chosen) EmeraldSoft else Color.Transparent, tween(200), label = "background")
                    val tint by animateColorAsState(if (chosen) Emerald else TextSecondary, tween(160), label = "icon")
                    Column(
                        Modifier.weight(1f).heightIn(min = 56.dp).clip(CircleShape).background(fill)
                            .selectable(selected = chosen, role = Role.Tab) {
                                if (!chosen) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                select(index)
                            },
                        Arrangement.Center, Alignment.CenterHorizontally
                    ) {
                        Icon(icon, null, Modifier.size(22.dp), tint)
                        Text(title, Modifier.padding(top = 2.dp), color = tint, fontSize = size, lineHeight = size * 1.27f, maxLines = 1,
                            fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Normal)
                    }
                }
            }
        }
    }
}
