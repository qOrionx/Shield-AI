package ru.avtoshield.vpn.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ru.avtoshield.vpn.ui.theme.*

/*
 * What all screens are made of. One set of distances: 16 from the edge, 16 inside a panel, 20 above a group,
 * 56 for a row of one line and 72 for a row of two.
 */

private val PANEL = 20.dp

/** The size of letters for a narrow place: they follow the phone up to [limit] times. */
@Composable
fun capped(size: Float, limit: Float) = LocalDensity.current.fontScale.let { (size * minOf(it, limit) / it).sp }

@Composable
fun ScreenTitle(text: String, back: (() -> Unit)? = null) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        if (back != null) IconButton(back) { Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Назад", tint = TextPrimary) }
        Text(text, Modifier.padding(start = if (back == null) 16.dp else 4.dp).semantics { heading() },
            fontSize = 28.sp, lineHeight = 36.sp, fontWeight = FontWeight.Bold, color = TextPrimary)
    }
}

@Composable
fun GroupTitle(text: String) = Text(text, Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 20.dp, bottom = 8.dp)
    .semantics { heading() }, fontSize = 14.sp, lineHeight = 20.sp, color = TextSecondary)

@Composable
fun Group(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(PANEL)).background(Panel), content = content)

/** A long list is not one panel, so each of its rows carries its own part of the corners. */
fun Modifier.partOfGroup(index: Int, count: Int): Modifier {
    val top = if (index == 0) PANEL else 0.dp
    val bottom = if (index == count - 1) PANEL else 0.dp
    return clip(RoundedCornerShape(top, top, bottom, bottom)).background(Panel)
}

/** The line starts where the text does. */
fun Modifier.lineAbove(start: Dp) = drawBehind {
    drawLine(Line, Offset(start.toPx(), 0f), Offset(size.width, 0f), 1.dp.toPx())
}

@Composable
fun Item(
    title: String, modifier: Modifier = Modifier, icon: ImageVector? = null, tint: Color = Emerald, note: String = "",
    noteColor: Color = TextSecondary, titleColor: Color = TextPrimary, value: String = "", valueColor: Color = TextSecondary,
    line: Boolean = true, arrow: Boolean = false, enabled: Boolean = true, onClick: (() -> Unit)? = null,
    lead: (@Composable () -> Unit)? = null, leadWidth: Dp = 24.dp, end: (@Composable () -> Unit)? = null
) {
    val textStart = if (icon == null && lead == null) 16.dp else 32.dp + leadWidth
    Row(
        modifier.fillMaxWidth().then(if (line) Modifier.lineAbove(textStart) else Modifier)
            .then(if (onClick != null) Modifier.clickable(enabled = enabled, onClick = onClick) else Modifier)
            .heightIn(min = if (note.isBlank()) 56.dp else 72.dp).padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        if (lead != null) Box(Modifier.width(leadWidth), contentAlignment = Alignment.Center) { lead() }
        else if (icon != null) Icon(icon, null, Modifier.size(24.dp), if (enabled) tint else TextSecondary)
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 16.sp, lineHeight = 22.sp, color = if (enabled) titleColor else TextSecondary,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (note.isNotBlank()) Text(note, fontSize = 14.sp, lineHeight = 20.sp, color = noteColor)
        }
        if (value.isNotBlank()) Text(value, Modifier.widthIn(max = 150.dp), fontSize = 15.sp, color = valueColor,
            textAlign = TextAlign.End, maxLines = 2)
        end?.invoke()
        if (arrow) Icon(Icons.AutoMirrored.Rounded.KeyboardArrowRight, null, Modifier.size(20.dp), TextSecondary.copy(alpha = .7f))
    }
}

/** The whole row is the switch: a small one is hard to hit. */
@Composable
fun SwitchItem(title: String, checked: Boolean, onChange: (Boolean) -> Unit, icon: ImageVector? = null, note: String = "",
               line: Boolean = true, enabled: Boolean = true) =
    Item(title, Modifier.toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onChange), icon, note = note,
        line = line, enabled = enabled, end = { Toggle(checked, enabled) })

@Composable
fun Toggle(checked: Boolean, enabled: Boolean = true) = Switch(checked, null, enabled = enabled, colors = SwitchDefaults.colors(
    checkedThumbColor = OnEmerald, checkedTrackColor = Emerald,
    uncheckedThumbColor = TextSecondary, uncheckedTrackColor = PanelHigh, uncheckedBorderColor = PanelHigh
))

/** One of a few. [weights] - long words need more room. */
@Composable
fun <T> Segments(options: List<Pair<T, String>>, chosen: T, weights: List<Float> = emptyList(), choose: (T) -> Unit) {
    val whole = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Ground).padding(4.dp).selectableGroup()
    // Large letters: a word must not break in the middle, so the options go one under another.
    if (LocalDensity.current.fontScale > 1.3f) Column(whole) { options.forEach { Segment(it, chosen, Modifier.fillMaxWidth(), choose) } }
    else Row(whole) { options.forEachIndexed { index, it -> Segment(it, chosen, Modifier.weight(weights.getOrElse(index) { 1f }), choose) } }
}

@Composable
private fun <T> Segment(option: Pair<T, String>, chosen: T, modifier: Modifier, choose: (T) -> Unit) {
    val (value, title) = option
    val on = value == chosen
    Box(
        modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(10.dp))
            .background(if (on) EmeraldSoft else Color.Transparent)
            .selectable(on, role = Role.RadioButton) { choose(value) },
        contentAlignment = Alignment.Center
    ) {
        Text(title, Modifier.padding(horizontal = 4.dp, vertical = 6.dp), fontSize = 14.sp, lineHeight = 18.sp, textAlign = TextAlign.Center,
            color = if (on) Emerald else TextSecondary, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal)
    }
}

@Composable
fun Chip(title: String, on: Boolean, click: () -> Unit) = Box(
    Modifier.heightIn(min = 40.dp).clip(CircleShape).background(if (on) EmeraldSoft else Panel)
        .selectable(on, role = Role.Tab, onClick = click).padding(horizontal = 16.dp),
    contentAlignment = Alignment.Center
) { Text(title, fontSize = 14.sp, color = if (on) Emerald else TextSecondary, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal) }

@Composable
fun MainButton(title: String, modifier: Modifier = Modifier, enabled: Boolean = true, click: () -> Unit) =
    Button(click, modifier.fillMaxWidth().heightIn(min = 56.dp), enabled, shape = CircleShape) {
        Text(title, fontSize = 17.sp, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
    }

@Composable
fun SecondButton(title: String, modifier: Modifier = Modifier, enabled: Boolean = true, color: Color = Emerald, click: () -> Unit) =
    TextButton(click, modifier.fillMaxWidth().heightIn(min = 48.dp), enabled, colors = ButtonDefaults.textButtonColors(contentColor = color)) {
        Text(title, fontSize = 16.sp, textAlign = TextAlign.Center)
    }

@Composable
fun Hint(text: String, color: Color = TextSecondary) =
    Text(text, Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp), fontSize = 14.sp, lineHeight = 20.sp, color = color)
