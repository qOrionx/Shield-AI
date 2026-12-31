package ru.avtoshield.vpn.ui.stories

import android.animation.ValueAnimator
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring as springy
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import ru.avtoshield.vpn.engine.Updates
import ru.avtoshield.vpn.ui.capped
import ru.avtoshield.vpn.ui.theme.*

internal fun storiesCount(n: Int) = when {
    n == 1 -> "Коротко о новом"
    n % 10 == 1 && n % 100 != 11 -> "$n история о новом"
    n % 10 in 2..4 && n % 100 !in 12..14 -> "$n истории о новом"
    else -> "$n историй о новом"
}

/** For two days after an update the news can be watched again from the first screen. */
@Composable
fun NewsCard(updates: Updates) {
    val recent by updates.recent.collectAsStateWithLifecycle()
    var points by remember { mutableIntStateOf(recent.size) }
    if (recent.isNotEmpty()) points = recent.size // the card is still whole while it leaves
    AnimatedVisibility(recent.isNotEmpty(), enter = expandVertically(springy(.82f, 260f)) + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        val look = if (palette.dark) Look.Night else Look.Day
        val still = remember { !ValueAnimator.areAnimatorsEnabled() }
        val owner = LocalLifecycleOwner.current
        var clock by remember { mutableFloatStateOf(0f) }
        if (!still) LaunchedEffect(owner) {
            owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val from = clock
                val start = withFrameNanos { it }
                while (true) { withFrameNanos { clock = from + (it - start) / 1e9f }; delay(24) }
            }
        }
        DisposableEffect(Unit) { onDispose { HomeFace.card = null } }
        val shape = RoundedCornerShape(26.dp)
        Box(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 18.dp).height(IntrinsicSize.Min).clip(shape)
            .background(Brush.linearGradient(if (look.dark) listOf(Color(0xFF1D2350), Color(0xFF111A26)) else listOf(Color(0xFFDCE2FF), Color(0xFFF8FAFF))))
            .border(1.dp, Color(look.indigo).copy(alpha = .2f), shape)
            .clickable(role = Role.Button) { HomeFace.fromCard = true; updates.newsAgain() }) {
            Canvas(Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(140.dp).onGloballyPositioned {
                val s = it.size.width / 140f
                val corner = it.positionInRoot()
                HomeFace.card = Triple(corner.x + 69 * s, corner.y + it.size.height / 2f, 16 * s)
            }) {
                val t = clock
                drawIntoCanvas {
                    val pen = CanvasPen(it.nativeCanvas)
                    pen.at(69.dp.toPx(), size.height / 2, 0f, density) { pen.postcards(t, look, still) }
                }
            }
            Column(Modifier.heightIn(min = 114.dp).padding(start = 18.dp, end = 140.dp, top = 15.dp, bottom = 13.dp), Arrangement.SpaceBetween) {
                Column {
                    Text("Щит обновился", fontSize = capped(18f, 1.3f), lineHeight = capped(23f, 1.3f), fontWeight = FontWeight.Bold, color = TextPrimary)
                    Text(storiesCount(points), Modifier.padding(top = 2.dp), fontSize = 14.sp, lineHeight = 18.sp, color = TextSecondary)
                }
                Text("Смотреть", Modifier.padding(top = 8.dp), fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold, color = Emerald)
            }
        }
    }
}
