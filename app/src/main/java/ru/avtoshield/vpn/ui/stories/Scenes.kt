package ru.avtoshield.vpn.ui.stories

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

val SHADOW = rgb(0x000A0E)
private val PAPER = rgb(0xFFFFFF)

/** Colours of the pictures: small parts need more shades than the palette of the application has. */
class Look(
    val dark: Boolean, val ground: Int, val good: Int, val goodSoft: Int, val top: Int, val low: Int, val edge: Int, val well: Int, val bone: Int, val shine: Int,
    val soft: Int, val rose: Int, val roseSoft: Int, val amber: Int, val indigo: Int, val glassTop: Int, val glassLow: Int, val halo: Float, val drop: Float, val sky: Map<Scene, Int>
) {
    companion object {
        val Night = Look(true, rgb(0x090F13), rgb(0x57E6C1), rgb(0x12423A), rgb(0x22343D), rgb(0x101B21), rgb(0x3A525D), rgb(0x0B1317), rgb(0x22323A), rgb(0x2F444E),
            rgb(0xA6BAC4), rgb(0xFF8594), rgb(0x43202A), rgb(0xFFCA78), rgb(0x8FA3FF), rgb(0x17393A), rgb(0x081416), .36f, .62f,
            mapOf(Scene.ADDRESS to rgb(0x0E2E29), Scene.SPEED to rgb(0x192040), Scene.REPORT to rgb(0x0E293C), Scene.CALM to rgb(0x0E2E29)))
        val Day = Look(false, rgb(0xF1F5F7), rgb(0x0A9A7B), rgb(0xD3F5EA), rgb(0xFFFFFF), rgb(0xF1F6F8), rgb(0xCFDCE2), rgb(0xFFFFFF), rgb(0xE3EBEF), rgb(0xF4F8FA),
            rgb(0x51656E), rgb(0xC02B48), rgb(0xFFE3E8), rgb(0xC07A00), rgb(0x4253C5), rgb(0xFFFFFF), rgb(0xE4F5F0), .2f, .2f,
            mapOf(Scene.ADDRESS to rgb(0xC5EFE3), Scene.SPEED to rgb(0xD8E0FF), Scene.REPORT to rgb(0xC8E6F6), Scene.CALM to rgb(0xC5EFE3)))
    }
}

/**
 * A picture for a point of the news, on a field of [WIDTH] by [HEIGHT]. Everything is counted from [t], seconds since it was opened,
 * so any moment can be drawn by itself; [idle] is the endless clock of small movements.
 */
enum class Scene(val length: Float) {
    ADDRESS(4.2f), SPEED(4.2f), REPORT(4f), CALM(2.4f);

    fun pose(t: Float, look: Look): Pose = when (this) {
        ADDRESS -> addressPose(t, look)
        SPEED -> speedPose(t, look)
        REPORT -> reportPose(t, look)
        CALM -> Pose(188f, 200f, 84f, look.good, joy = spring(t - .8f, .42f, .15f), squash = .05f * hump(part(t, .7f, .95f)))
    }

    fun draw(pen: Pen, t: Float, idle: Float, look: Look) = when (this) {
        ADDRESS -> pen.address(t, idle, look)
        SPEED -> pen.speed(t, idle, look)
        REPORT -> pen.report(t, idle, look)
        CALM -> pen.calm(t, look)
    }

    companion object {
        const val WIDTH = 376f
        const val HEIGHT = 400f
        private val WORDS = listOf(
            REPORT to "отч[её]т",
            SPEED to "быстр|скорост|ожидан|обход",
            ADDRESS to "адрес|соцсет|сайт|интернет|сет[ьи]"
        ).map { (scene, words) -> scene to Regex(words, RegexOption.IGNORE_CASE) }

        /** The notes carry no marks, so the picture is found by the words: first in the title, then in the text. */
        fun of(title: String, text: String) = listOf(title, text).firstNotNullOfOrNull { words -> WORDS.firstOrNull { it.second.containsMatchIn(words) }?.first } ?: CALM
    }
}

// ---- Things

private fun Pen.ground(x: Float, y: Float, w: Float, look: Look, alpha: Float = 1f) {
    save(); move(x, y); size(1f, .16f); glow(0f, 0f, w, SHADOW, look.drop * .8f * alpha); restore()
}

private fun Pen.body(x: Float, y: Float, w: Float, h: Float, r: Float, look: Look) {
    shade(card(x, y, w, h, r), 34f, 16f, SHADOW.a(look.drop))
    fill(card(x, y, w, h, r), Linear(x, y, x + w * .4f, y + h, look.top, look.low))
    stroke(card(x + .75f, y + .75f, w - 1.5f, h - 1.5f, r - .75f), 1.5f, Linear(x, y, x + w, y + h, blend(look.edge, PAPER, .3f), look.edge, blend(look.edge, look.low, .65f)))
}

/** An empty place with a light running over it, while the site is loading. */
private fun Pen.bone(x: Float, y: Float, w: Float, h: Float, r: Float, t: Float, look: Look) {
    val p = ((t * .75f) % 1.5f - .25f) * 536f - 80f
    fill(card(x, y, w, h, r), Linear(p - 70, 0f, p + 70, 0f, look.bone, look.shine, look.bone))
}

private fun Pen.pill(text: String, color: Int, back: Int, alpha: Float, flash: Float, look: Look) = pale(alpha) {
    val shape = card(-74f, -18f, 148f, 36f, 18f)
    shade(shape, 14f, 6f, SHADOW.a(look.drop * .7f))
    fill(shape, Linear(0f, -18f, 0f, 18f, blend(back, PAPER, if (look.dark) .1f else .35f), back))
    if (flash > 0) fill(shape, Flat(color.a(.22f * flash)))
    stroke(card(-73.4f, -17.4f, 146.8f, 34.8f, 17.4f), 1.2f, Linear(0f, -18f, 0f, 18f, color.a(.75f), color.a(.22f)))
    words(text, 0f, 0f, 14f, color)
}

private fun Pen.wave(x: Float, y: Float, r: Float, k: Float, color: Int) {
    if (k <= 0 || k >= 1) return
    stroke(circle(x, y, r * mix(.85f, 1.75f, ease(k))), mix(5f, .6f, k), Flat(color.a(.6f * (1 - k).pow(1.5f))))
}

/** A soft tail behind a flying light: one narrowing ribbon, separate pieces would show as ripples. */
private fun Pen.tail(way: (Float) -> Pair<Float, Float>, t: Float, step: Float, r: Float, color: Int, alpha: Float) {
    val points = ArrayList<Pair<Float, Float>>()
    for (i in 0..28) {
        val p = way(t - i * step)
        if (points.isEmpty() || hypot(p.first - points.last().first, p.second - points.last().second) > 1f) points += p
    }
    if (points.size < 3) return
    val sides = points.indices.map { i ->
        val a = points[max(0, i - 1)]
        val b = points[minOf(points.lastIndex, i + 1)]
        val d = max(.01f, hypot(b.first - a.first, b.second - a.second))
        val w = r * mix(.9f, .1f, i / points.lastIndex.toFloat())
        Pair(-(b.second - a.second) / d * w, (b.first - a.first) / d * w)
    }
    val ribbon = Track {
        points.forEachIndexed { i, p -> val x = p.first + sides[i].first; val y = p.second + sides[i].second; if (i == 0) move(x, y) else line(x, y) }
        for (i in points.indices.reversed()) line(points[i].first - sides[i].first, points[i].second - sides[i].second)
        close()
    }
    val (x0, y0) = points.first()
    val (x1, y1) = points.last()
    fill(ribbon, Linear(x0, y0, x1, y1, color.a(alpha), color.a(alpha * .3f), color.a(0f)))
}

private fun Pen.spark(p: Pair<Float, Float>, r: Float, look: Look) {
    glow(p.first, p.second, r * 4, look.good, .75f)
    fill(circle(p.first, p.second, r), Flat(if (look.dark) rgb(0xE9FFF8) else look.good))
}

private fun hills(vararg points: Float) = Track { move(0f, 80f); for (i in points.indices step 2) line(points[i], points[i + 1]); line(134f, 80f); close() }

/** Two small landscapes of 134 by 74. */
internal fun Pen.picture(night: Boolean, x: Float, y: Float, w: Float, h: Float, r: Float, k: Float) = pale(k * 1.6f) {
    clip(card(x, y, w, h, r))
    val s = max(w / 134f, h / 74f) * mix(1.16f, 1f, k)
    move(x + w / 2, y + h / 2); size(s, s); move(-67f, -37f)
    val field = card(-2f, -2f, 138f, 78f, 0f)
    if (!night) {
        fill(field, Linear(0f, 0f, 0f, 74f, rgb(0x3B6FB5), rgb(0xF2A58A), rgb(0xFFD9A0)))
        glow(88f, 40f, 40f, rgb(0xFFF1C9), .8f)
        fill(circle(88f, 40f, 10f), Flat(rgb(0xFFF3D4)))
        fill(hills(0f, 52f, 24f, 32f, 44f, 49f, 66f, 28f, 96f, 55f, 116f, 43f, 134f, 54f), Linear(0f, 28f, 0f, 74f, rgb(0x7C6AA6), rgb(0xA88BB0)))
        fill(hills(0f, 64f, 30f, 48f, 58f, 62f, 90f, 50f, 134f, 68f), Linear(0f, 48f, 0f, 76f, rgb(0x3F4F86), rgb(0x2C3A66)))
    } else {
        fill(field, Linear(0f, 0f, 0f, 74f, rgb(0x141C4A), rgb(0x4A3F94), rgb(0xC77FB4)))
        val stars = floatArrayOf(18f, 14f, 42f, 22f, 66f, 10f, 84f, 25f, 122f, 12f, 8f, 34f)
        for (i in stars.indices step 2) fill(circle(stars[i], stars[i + 1], if (i % 4 == 0) 1f else .7f), Flat(PAPER.a(.8f)))
        glow(102f, 22f, 26f, PAPER, .5f)
        fill(circle(102f, 22f, 7.5f), Flat(rgb(0xFDF6FF)))
        fill(card(-2f, 50f, 138f, 28f, 0f), Linear(0f, 50f, 0f, 74f, rgb(0x2B2B6E), rgb(0x151A48)))
        for (i in 0..3) stroke(Track { move(93f + i * 2.6f, 54f + i * 4.6f); line(111f - i * 1.6f, 54f + i * 4.6f) }, 1.4f, Flat(rgb(0xFFE2FA).a(.5f - i * .1f)))
    }
}

// ---- The false address is thrown away, the true one opens the page

private const val PX = 170f
private const val PY = 56f

private fun addressPose(t: Float, look: Look): Pose {
    val hit = t - 1.42f
    val narrow = ease(part(t, .98f, 1.16f)) * (1 - ease(part(t, 1.62f, 1.8f)))
    val gaze = spring(t - .5f, .5f, .1f) - spring(t - 1.8f, .4f, 0f) * .7f + spring(t - 2.1f, .4f, 0f) * .6f
    val push = if (hit > 0) 15 * exp(-hit * 7) * sin(hit * 13) else 0f
    return Pose(80 + push - 5 * hump(part(t, 1.2f, 1.42f)), 172f, 52f, look.good, gaze, -.42f * gaze.coerceIn(0f, 1f) + .5f * hump(part(t, 1.5f, 1.95f)),
        narrow * .85f, spring(t - 2.62f, .4f, .15f), -.09f * narrow, .05f * hump(part(t, 1.95f, 2.2f)))
}

private fun Pen.address(t: Float, idle: Float, look: Look) {
    val rise = spring(t, .75f, .16f)
    val y0 = PY + (1 - rise) * 74 + sin(idle * 1.15f) * 2
    pale(part(t, 0f, .25f)) {
        ground(PX + 84, PY + 288, 96f, look, rise.coerceIn(0f, 1f))
        at(PX + 84, y0 + 135, (1 - rise) * .07f) {
            move(-PX - 84, -y0 - 135)
            body(PX, y0, 168f, 272f, 32f, look)
            save()
            clip(card(PX + 6, y0 + 6, 156f, 260f, 26f))
            fill(card(PX, y0, 170f, 280f, 0f), Flat(look.well))
            val roll = spring(t - 3.05f, .8f, .05f) * 30
            for (i in 0..2) {
                val y = y0 + 62 + i * 114 - roll
                val k = ease(part(t, 2.55f + i * .16f, 3.05f + i * .16f))
                bone(PX + 17, y, 18f, 18f, 9f, t, look); bone(PX + 42, y + 2, 54f, 6f, 3f, t, look); bone(PX + 42, y + 12, 34f, 5f, 2.5f, t, look)
                pale(k) { fill(circle(PX + 26, y + 9, 9f), Linear(PX + 17, y, PX + 35, y + 18, if (i % 2 == 0) look.good else look.indigo, if (i % 2 == 0) look.indigo else look.rose)) }
                bone(PX + 17, y + 26, 134f, 74f, 13f, t, look)
                picture(i % 2 == 1, PX + 17, y + 26, 134f, 74f, 13f, k)
            }
            val like = spring(t - 3.35f, .42f, .42f)
            if (like > .01f) at(PX + 136, y0 + 150 - roll, 0f, like) {
                fill(Track { move(0f, 7.5f); cubic(-13f, -1.5f, -7.5f, -10.5f, 0f, -4.5f); cubic(7.5f, -10.5f, 13f, -1.5f, 0f, 7.5f) }, Flat(rgb(0xFF5D78)))
            }
            fill(card(PX, y0, 170f, 58f, 0f), Linear(0f, y0, 0f, y0 + 58, look.well, look.well, look.well.a(0f)))
            fill(card(PX + 10, y0 + 14, 148f, 36f, 18f), Flat(look.bone))
            restore()
        }
    }
    val away = max(0f, t - 1.46f)
    if (away < .7f) {
        val come = spring(t - .52f, .6f, .18f)
        val doubt = part(t, 1f, 1.38f)
        at(PX + 84 + (1 - come) * 230 + sin(doubt * PI.toFloat() * 5) * 3.5f * (1 - doubt) + away * 300, y0 + 32 - (1 - come) * 46 - away * 120 + away * away * 980, (1 - come) * .22f + away * 2.1f) {
            pill("Поддельный адрес", look.rose, look.roseSoft, part(t, .5f, .62f) * (1 - part(away, .42f, .68f)), part(t, .98f, 1.12f) * (1 - part(t, 1.4f, 1.5f)), look)
        }
    }
    if (t > 1.98f) {
        val k = spring(t - 1.98f, .62f, .2f)
        val b = k.coerceIn(0f, 1f)
        at(mix(92f, PX + 84, k), mix(166f, y0 + 32, k) - (if (t < 2.4f) hump(b) * 34 else 0f), (b - 1) * .16f, mix(.35f, 1f, b)) {
            pill("Настоящий адрес", look.good, look.goodSoft, part(t, 1.98f, 2.08f), hump(part(t, 2.35f, 2.75f)), look)
        }
    }
    val k = part(t, 2.36f, 2.95f)
    if (k > 0 && k < 1) stroke(card(PX + 10 - k * 12, y0 + 14 - k * 12, 148 + k * 24, 36 + k * 24, 18 + k * 12), 2f, Flat(look.good.a(.6f * (1 - k).pow(1.4f))))
}

// ---- It used to run into a wall first, now it goes through the Shield at once

private const val LEFT = 58f
private const val RIGHT = 312f
private const val ROAD = 288f

private fun arc(k: Float) = Pair((1 - k) * (1 - k) * LEFT + 2 * k * (1 - k) * 188 + k * k * RIGHT, (1 - k) * (1 - k) * ROAD + 2 * k * (1 - k) * -62 + k * k * ROAD)
private fun before(t: Float) = when {
    t < .95f -> mix(LEFT, 172f, part(t, .5f, .95f).pow(1.7f)) to ROAD
    t < 1.4f -> mix(172f, LEFT + 18, ease(part(t, .95f, 1.4f))) to ROAD - 12 * hump(part(t, .95f, 1.3f))
    else -> arc(mix(.06f, 1f, glide(part(t, 1.45f, 2.45f))))
}
private fun after(t: Float) = arc(glide(part(t, 2.85f, 3.3f)))

private fun speedPose(t: Float, look: Look): Pose {
    val p = if (t < 2.7f) before(t) else after(t)
    val on = ease(part(t, .4f, .65f)) * (1 - ease(part(t, 3.3f, 3.5f)))
    val side = ((p.first - 188) / 115).coerceIn(-1f, 1f) * on
    return Pose(188f, 104f, 56f, look.good, side, ((p.second - 104) / 170).coerceIn(-1f, 1f) * on, .8f * hump(part(t, .94f, 1.2f)), spring(t - 3.34f, .4f, .15f), .03f * side, .035f * hump(part(t, 3f, 3.25f)))
}

private fun road(k: Float) = Track { for (i in 0..60) { val (x, y) = arc(k * i / 60); if (i == 0) move(x, y) else line(x, y) } }

private fun Pen.speed(t: Float, idle: Float, look: Look) = pale(part(t, 0f, .3f)) {
    val bob = sin(idle * 1.1f) * 1.6f
    move(0f, (1 - spring(t, .7f, .14f)) * 40)
    val path = if (look.dark) look.bone else look.edge
    stroke(road(1f), 2.5f, Flat(path))
    var dot = LEFT + 26
    while (dot < RIGHT - 42) { fill(circle(dot, ROAD, 1.5f), Flat(path)); dot += 9 }
    val done = glide(part(t, 2.85f, 3.3f))
    if (done > .005f) {
        stroke(road(done), 12f, Flat(look.good.a(.13f)))
        stroke(road(done), 4f, Linear(LEFT, 0f, RIGHT, 0f, look.good, blend(look.good, PAPER, if (look.dark) .35f else 0f), look.good))
        if (t > 3.4f && idle > 0f) for (i in 0..2) { val k = (idle * .42f + i / 3f) % 1f; val (x, y) = arc(k); glow(x, y, 11f, rgb(0xD9FFF4), .9f * hump(k)) }
    }
    // The wall
    val hit = t - .95f
    val hot = if (hit > 0) exp(-hit * 3.2f) else 0f
    val wall = 181 + if (hit > 0) exp(-hit * 6) * sin(hit * 26) * 5 else 0f
    ground(188f, 364f, 34f, look)
    shade(card(wall, 218f, 15f, 142f, 7.5f), 16f, 8f, SHADOW.a(look.drop * .7f))
    fill(card(wall, 218f, 15f, 142f, 7.5f), Linear(wall, 0f, wall + 15, 0f, blend(look.top, look.rose, hot * .75f), blend(look.low, look.rose, hot * .5f)))
    stroke(card(wall + .6f, 218.6f, 13.8f, 140.8f, 6.9f), 1.2f, Linear(0f, 218f, 0f, 360f, blend(look.edge, look.rose, hot), look.bone))
    glow(wall + 2, ROAD, 46f, look.rose, .4f * hot)
    if (hit > 0 && hit < .6f) for (i in 0..8) {
        val a = PI.toFloat() * (.62f + i * .095f)
        val v = 60 + (i * 37) % 50
        fill(circle(172 + cos(a) * v * hit * 1.5f, ROAD - sin(a * 2.1f + i) * v * hit + 190 * hit * hit, 2.4f * (1 - hit / .6f)), Flat((if (i % 3 == 0) look.soft else look.rose).a(.9f)))
    }
    // A telephone and a site
    val phone = ROAD - 31 + bob
    body(LEFT - 17, phone, 34f, 62f, 9f, look)
    fill(card(LEFT - 12.5f, phone + 5, 25f, 52f, 5.5f), Linear(0f, phone, 0f, phone + 57, look.goodSoft, look.well))
    fill(card(LEFT - 5, phone + 49, 10f, 2.4f, 1.2f), Flat(look.good))
    val lit = part(t, 3.24f, 3.62f)
    val dim = part(t, 2.42f, 2.55f) * (1 - part(t, 2.6f, 2.85f))
    at(RIGHT, ROAD - bob, 0f, 1 + .07f * hump(part(t, 3.24f, 3.55f)) - .02f * hump(part(t, 3.55f, 3.8f))) {
        glow(0f, 0f, 76f, look.good, .3f * lit)
        body(-40f, -33f, 80f, 66f, 12f, look)
        save()
        clip(card(-36f, -29f, 72f, 58f, 9f))
        fill(card(-40f, -33f, 80f, 66f, 0f), Flat(look.well))
        bone(-30f, -10f, 60f, 20f, 5f, t, look); bone(-30f, 15f, 42f, 4.5f, 2f, t, look)
        picture(false, -36f, -17f, 72f, 46f, 0f, max(ease(lit), dim * .35f))
        fill(card(-40f, -33f, 80f, 16f, 0f), Flat(look.bone))
        restore()
        for (i in 0..2) fill(circle(-29f + i * 7, -23f, 2f), Flat(if (lit > .3f) intArrayOf(look.rose, look.amber, look.good)[i] else look.shine))
    }
    pale(part(t, .42f, .55f) * (1 - part(t, 2.42f, 2.55f))) {
        if (t < .95f || t > 1.5f) tail(::before, t, .009f, 7.5f, look.soft, .35f)
        val (x, y) = before(t)
        val flat = if (hit > 0 && hit < .12f) .72f else 1f
        fill(Track { oval(x, y, 7.5f * flat, 7.5f / flat) }, Linear(0f, y - 8, 0f, y + 8, if (look.dark) rgb(0xE4EDF1) else rgb(0x8FA3AD), look.soft))
    }
    pale(part(t, 2.8f, 2.86f) * (1 - part(t, 3.26f, 3.36f))) { tail(::after, t, .0063f, 9f, look.good, .6f); spark(after(t), 8.5f, look) }
    wave(RIGHT, ROAD, 34f, part(t, 3.26f, 3.9f), look.good)
    val turn = spring(t - 2.62f, .45f, .1f)
    pale(part(t, .4f, .6f) * (1 - (turn * 1.8f).coerceIn(0f, 1f))) { words("Раньше", 188f, 384 - turn * 12, 15f, look.soft) }
    pale((turn * 1.6f - .4f).coerceIn(0f, 1f)) { words("Теперь", 188f, 384 + (1 - turn) * 12, 15f, look.good) }
}

// ---- The Shield feels bad, a sealed letter leaves, a repair comes back

private const val LX = 266f
private const val LY = 92f

private fun there(t: Float): Pair<Float, Float> { val k = glide(part(t, 1.12f, 1.95f)); return mix(150f, LX, k) to mix(222f, LY - 4, k) - hump(k) * 58 }
private fun back(t: Float): Pair<Float, Float> { val k = glide(part(t, 2.62f, 3.05f)); return mix(LX - 20, 136f, k) to mix(LY + 40, 242f, k) + hump(k) * 34 }

private fun reportPose(t: Float, look: Look): Pose {
    val e = t - .4f
    val bad = ease(part(t, .4f, .58f))
    val heal = ease(part(t, 3.03f, 3.35f))
    val b = bad * (1 - heal)
    val gaze = spring(t - 1.05f, .5f, .1f) * (1 - ease(part(t, 3.05f, 3.25f)))
    return Pose(122 + if (e > 0) exp(-e * 5) * sin(e * 30) * 7 else 0f, 260 + 4 * b, 67f, if (bad > .02f && heal < 1) blend(look.good, look.amber, bad) else look.good,
        gaze * .85f, -gaze * .8f + .25f * b * (1 - gaze), b * mix(.92f, .5f, gaze.coerceIn(0f, 1f)), spring(t - 3.2f, .42f, .15f), .1f * b,
        .05f * hump(part(t, 3.02f, 3.25f)) - .03f * hump(part(t, 1f, 1.25f)), if (bad > .02f) heal else 1f)
}

internal fun Pen.letter(look: Look) {
    val sheet = card(-34f, -24f, 68f, 48f, 9f)
    shade(sheet, 16f, 8f, SHADOW.a(look.drop * .8f))
    fill(sheet, Linear(0f, -24f, 0f, 24f, rgb(0xFFECCB), rgb(0xF3BD6B)))
    save()
    clip(sheet)
    fill(Track { move(-36f, 26f); line(-7f, -1f); line(7f, -1f); line(36f, 26f); close() }, Flat(rgb(0xF7CD86)))
    stroke(Track { move(-36f, 26f); line(-7f, -1f); move(7f, -1f); line(36f, 26f) }, 1.2f, Flat(rgb(0xD99A46).a(.33f)))
    val flap = Track { move(-37f, -26f); line(-5f, 4f); quad(0f, 8f, 5f, 4f); line(37f, -26f); close() }
    shade(flap, 6f, 2f, rgb(0x8A5A1A).a(.4f))
    fill(flap, Linear(0f, -24f, 0f, 8f, rgb(0xFFF4DE), rgb(0xF9D596)))
    restore()
    // The seal with a lock
    fill(circle(0f, 4f, 9.5f), Linear(0f, -6f, 0f, 14f, rgb(0x2C7F6C), rgb(0x124A3E)))
    stroke(Track { move(-2.7f, 2.6f); cubic(-2.7f, -1.5f, 2.7f, -1.5f, 2.7f, 2.6f) }, 1.5f, Flat(rgb(0xDFFCF2)))
    fill(card(-4.2f, 2.4f, 8.4f, 6.4f, 1.8f), Flat(rgb(0xDFFCF2)))
}

private fun Pen.report(t: Float, idle: Float, look: Look) {
    val rise = spring(t, .7f, .14f)
    val got = ease(part(t, 1.92f, 2.2f))
    pale(part(t, 0f, .3f)) {
        val x = LX
        val y = LY + (1 - rise) * 40 + sin(idle * 1.1f) * 1.8f + if (t > 1.92f) exp(-(t - 1.92f) * 7) * sin((t - 1.92f) * 20) * 4 else 0f
        ground(x, y + 66, 86f, look)
        glow(x, y, 96f, look.good, .22f * got)
        body(x - 58, y - 42, 116f, 80f, 11f, look)
        fill(card(x - 52, y - 36, 104f, 68f, 6f), Linear(0f, y - 36, 0f, y + 32, blend(look.well, look.goodSoft, got), look.well))
        save()
        clip(card(x - 52, y - 36, 104f, 68f, 6f))
        val lines = floatArrayOf(56f, 38f, 66f, 30f)
        for (i in 0..3) {
            val k = ease(part(t, 2.08f + i * .12f, 2.3f + i * .12f))
            if (k > 0) {
                fill(card(x - 41, y - 24 + i * 13, 8f, 4.5f, 2f), Flat(look.indigo.a(.9f * k)))
                fill(card(x - 28, y - 24 + i * 13, lines[i] * k, 4.5f, 2f), Flat(if (i == 2) look.amber else look.good))
            }
        }
        fill(Track { move(x - 60, y - 40); line(x + 6, y - 40); line(x - 34, y + 40); line(x - 60, y + 40); close() }, Flat(PAPER.a(if (look.dark) .035f else .3f)))
        restore()
        val desk = Track { move(x - 61, y + 39); line(x + 61, y + 39); line(x + 72, y + 49); quad(x + 72, y + 53, x + 67, y + 53); line(x - 67, y + 53); quad(x - 72, y + 53, x - 72, y + 49); close() }
        shade(desk, 14f, 8f, SHADOW.a(look.drop * .8f))
        fill(desk, Linear(0f, y + 39, 0f, y + 53, blend(look.top, PAPER, .14f), look.low))
        fill(card(x - 13, y + 39, 26f, 3.4f, 1.7f), Flat(look.bone))
    }
    ground(122f, 342f, 64f, look, part(t, 0f, .4f))
    if (t > .86f && t < 2f) {
        val k = glide(part(t, 1.12f, 1.95f))
        val grow = spring(t - .86f, .45f, .25f)
        for (i in 1..9) { val (x, y) = there(t - i * .035f); pale(.5f * hump(k) * (1 - i / 10f)) { fill(circle(x - 10, y + 6, 2.6f * (1 - i / 11f)), Flat(look.amber)) } }
        val (x, y) = there(t)
        at(x, y + (1 - grow) * 26, (-.2f + .05f * sin(t * 9)) * hump(k), mix(.3f, 1f, grow) * mix(1f, .3f, part(t, 1.72f, 1.95f))) {
            pale(part(t, .86f, .95f) * (1 - part(t, 1.86f, 1.96f))) { letter(look) }
        }
    }
    pale(part(t, 2.56f, 2.64f) * (1 - part(t, 3.03f, 3.1f))) { tail(::back, t, .0065f, 8f, look.good, .6f); spark(back(t), 7.5f, look) }
    wave(122f, 260f, 67f, part(t, 3.05f, 3.75f), look.good)
}

// ---- A point without a picture of its own

private fun Pen.calm(t: Float, look: Look) {
    for (i in 0..2) wave(188f, 200f, 84f, part(t, .8f + i * .22f, 1.9f + i * .22f), look.good)
}

/** Dust in the light of the face, over the whole screen of [w] by [h]. */
fun Pen.dust(w: Float, h: Float, idle: Float, shift: Float, look: Look) {
    for (i in 0 until 16) {
        val x = abs(i * 97f + idle * (3 + i % 4) + (i % 5) * 13f - shift * w * (.15f + .05f * (i % 4)) + w * 9) % w
        fill(circle(x, h * .1f + (i * 61f) % (h * .5f) + sin(idle * .5f + i) * 7, .8f + (i % 3) * .5f), Flat((if (look.dark) PAPER else look.good).a(.07f + .05f * (i % 3))))
    }
}
