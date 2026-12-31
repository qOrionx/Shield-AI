package ru.avtoshield.vpn.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.*
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import ru.avtoshield.vpn.ui.theme.*
import ru.avtoshield.vpn.vpn.VpnState
import kotlin.math.*
import kotlin.random.Random

@Composable
fun Guardian(state: VpnState, hat: Boolean, toggle: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val bounce = remember { Animatable(0f) }
    val lids = remember { Animatable(1f) }
    val glance = remember { Animatable(0f) }
    val clock = remember { mutableFloatStateOf(0f) }
    val awake = state != VpnState.OFF && state != VpnState.STOPPING
    val open = animateFloatAsState(if (awake) 1f else 0f, tween(440), label = "wake")
    val tint = animateColorAsState(when (state) {
        VpnState.ERROR -> palette.faceBad
        VpnState.RECOVERING -> palette.faceWorried
        VpnState.ONLINE -> palette.faceGood
        else -> palette.faceCalm
    }, tween(420), label = "rim")
    suspend fun jump() {
        bounce.snapTo(0f)
        bounce.snapTo(-0.001f)
        bounce.animateTo(0f, keyframes {
            durationMillis = 620
            -0.5f at 95
            1.65f at 270
            -0.28f at 435
            0.18f at 530
            0f at 620
        })
        bounce.snapTo(0f)
    }
    var previous by remember { mutableStateOf(state) }
    LaunchedEffect(state) {
        val old = previous
        previous = state
        if (state == VpnState.ONLINE && old == VpnState.RECOVERING) jump()
    }
    LaunchedEffect(owner, state) {
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            launch {
                val start = withFrameNanos { it }
                val offset = clock.floatValue
                while (true) {
                    withFrameNanos { clock.floatValue = offset + (it - start) / 1e9f }
                    delay(if (awake) 24 else 48)
                }
            }
            lids.snapTo(1f)
            if (awake) while (true) {
                delay(Random.nextLong(1800, 4800))
                lids.animateTo(0f, tween(85))
                glance.animateTo(Random.nextFloat() * 10 - 5, tween(80))
                lids.animateTo(1f, tween(135))
            }
        }
    }
    val flakes = remember {
        val random = Random(31)
        List(25) { floatArrayOf(random.nextFloat()*212-106, random.nextFloat()*225,
            7f+random.nextFloat()*12, 0.8f+random.nextFloat()*1.45f) }
    }
    val action = if (state.active) "Отключить VPN" else "Включить VPN"
    Canvas(Modifier.size(228.dp).semantics {
        contentDescription = action
        stateDescription = state.title
    }.clickable(
        enabled = state != VpnState.STARTING && state != VpnState.STOPPING,
        interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Button
    ) {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        scope.launch { jump() }
        toggle()
    }) {
        val t = clock.floatValue
        val b = bounce.value
        val breath = sin(t * if (awake) 2.3f else 1.55f)
        val ink = tint.value
        val pulse = 0.014f * breath + b * 0.056f
        val s = size.width / 228f
        if (hat) {
            for ((x, phase, speed, radius) in flakes) {
                val y = (phase + t * speed) % 224f - 112
                val dx = x + 7f * sin(t * .81f + phase)
                val dist = hypot(dx, y - 18f)
                val alpha = ((112f - abs(y)) / 22f).coerceIn(0f,1f)
                if (dist > 79f) drawCircle(palette.snow.copy(alpha=.72f*alpha),
                    s * radius, center + Offset(dx*s, y*s))
            }
        }
        withTransform({
            translate(center.x, center.y + (if (hat) 18 else 3) * s - (2 * breath + b * 9) * s)
            scale(s * (1f - pulse), s * (1f + pulse), Offset.Zero)
        }) {
            drawCircle(Brush.radialGradient(listOf(Color.Transparent, ink.copy(alpha = 0.10f), Color.Transparent),
                center = Offset.Zero, radius = 111f), 111f, Offset.Zero)
            for (i in 1..5) drawCircle(ink.copy(alpha = 0.033f), 75f, Offset.Zero, style = Stroke(3f + i * 3f))
            drawCircle(Brush.linearGradient(listOf(ink, palette.shine, ink, ink.copy(alpha = .64f)),
                Offset(-68f,-70f),Offset(45f,77f)),75f,Offset.Zero,style = Stroke(3.2f))
            val moving = state == VpnState.STARTING || state == VpnState.SEARCHING
            if (moving) drawArc(ink, t * 170, 61f, false, Offset(-84f,-84f), Size(168f,168f), style = Stroke(3f,cap=StrokeCap.Round))
            val gaze = when {
                moving -> cos(t * 2.97f) * 11f
                state == VpnState.RECOVERING -> sin(t * 4f) * 13f
                else -> glance.value
            }
            val height = open.value * lids.value * (1f + min(b * 2f, 0f)).coerceAtLeast(.02f)
            for (side in listOf(-1,1)) {
                val x = side * 23f + gaze * open.value
                val y = if (moving) sin(t * 2.97f) * 8f else 1.8f * breath
                if (height < .22f) {
                    val lid = Path().apply { moveTo(x-11,y); quadraticTo(x,y+9,x+11,y) }
                    drawPath(lid,ink,style = Stroke(4.5f,cap=StrokeCap.Round))
                } else {
                    val h = height * (if (state == VpnState.RECOVERING && side == 1) 23 else 34)
                    rotate(if (state == VpnState.ERROR) -side * 24f else 0f, Offset(x,y)) {
                        drawRoundRect(ink,Offset(x-8,y-h/2),Size(16f,h),CornerRadius(8f))
                        if (h>17f) drawCircle(Color.White.copy(alpha=.87f),2.8f,Offset(x-2,y-h/2+6))
                    }
                }
            }
            if (hat) rotate(0.35f * breath + 2.2f*b, Offset.Zero) { winterHat(b, t) }
        }
    }
}

private fun DrawScope.winterHat(bounce: Float, time: Float) {
    // The hem crosses the 75-unit ring at x = ±59, y = -46.
    // Close the crown up inside that hem so no fabric can protrude below it.
    val swing = sin(time * 1.8f) * 1.5f - 3.2f * bounce
    val pom = Offset(78f + swing, -63f + 1.4f * sin(time * 2.2f) + bounce * 4)
    val velvet = Path().apply {
        moveTo(-59f, -54f)
        cubicTo(-54f, -84f, -39f, -118f, 3f, -118f)
        cubicTo(36f, -118f, 62f, -110f, pom.x, pom.y - 2)
        quadraticTo(61f, -71f, 45f, -84f)
        quadraticTo(56f, -69f, 59f, -54f)
        quadraticTo(0f, -65f, -59f, -54f)
        close()
    }
    drawPath(velvet, Brush.linearGradient(listOf(Color(0xFFFF7563), Color(0xFFEB3745),
        Color(0xFFC61332)), Offset(-48f, -112f), Offset(47f, -60f)))
    clipPath(velvet) {
        drawPath(Path().apply {
            moveTo(18f,-104f)
            cubicTo(46f,-107f,57f,-84f,83f,-57f)
            lineTo(59f,-48f)
            quadraticTo(50f,-92f,18f,-104f)
        }, Color(0xFF91132C).copy(alpha=.55f))
        drawPath(Path().apply {
            moveTo(-46f,-72f)
            quadraticTo(-37f,-108f,-5f,-111f)
            quadraticTo(-31f,-99f,-46f,-72f)
        }, Color.White.copy(alpha=.18f))
    }
    val fur = Path().apply {
        moveTo(-58f,-65f)
        cubicTo(-24f,-74f,24f,-74f,58f,-65f)
        cubicTo(72f,-62f,69f,-36f,56f,-39f)
        cubicTo(23f,-47f,-23f,-47f,-56f,-39f)
        cubicTo(-69f,-36f,-72f,-62f,-58f,-65f)
        close()
    }
    drawPath(fur, Brush.verticalGradient(listOf(Color.White,Color(0xFFF9FCFF),Color(0xFFD4E3F7)),-67f,-40f))
    drawCircle(Brush.radialGradient(listOf(Color.White, Color(0xFFD2E1F7)),pom-Offset(4f,5f),21f),15.5f,pom)
}
