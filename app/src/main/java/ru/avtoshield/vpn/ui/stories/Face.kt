package ru.avtoshield.vpn.ui.stories

import kotlin.math.sin

/** How the face looks and where. [r] is the radius of its ring, eyes go from -1 to 1. */
data class Pose(
    val x: Float, val y: Float, val r: Float, val color: Int, val lookX: Float = 0f, val lookY: Float = 0f, val shut: Float = 0f,
    val joy: Float = 0f, val tilt: Float = 0f, val squash: Float = 0f,
    /** The colour coming back in a wave, 1 - all of it is back. */
    val healed: Float = 1f
) {
    fun to(b: Pose, k: Float) = Pose(mix(x, b.x, k), mix(y, b.y, k), mix(r, b.r, k), blend(color, b.color, k), mix(lookX, b.lookX, k), mix(lookY, b.lookY, k),
        mix(shut, b.shut, k), mix(joy, b.joy, k), mix(tilt, b.tilt, k), mix(squash, b.squash, k), if (k > .98f) b.healed else if (k < .02f) healed else 1f)
}

private const val R = 75f
private val WHITE = rgb(0xFFFFFF)

/** [body] - how dense the glass is: the face of the first screen is only a ring. */
fun Pen.face(p: Pose, look: Look, hat: Boolean, time: Float, body: Float = 1f) {
    glow(p.x, p.y, p.r * 2.05f, blend(look.good, p.color, if (p.healed < 1) 1 - p.healed else 1f), look.halo)
    if (!look.dark && body > 0f) pale(body) { shade(circle(p.x, p.y, p.r), 24f, 12f, SHADOW.a(look.drop)) }
    head(p, look, body)
    if (p.healed > 0f && p.healed < 1f) {
        save()
        clip(circle(p.x + p.r * .3f, p.y - p.r * .4f, p.r * 2.4f * p.healed))
        head(p.copy(color = look.good), look, body)
        restore()
    }
    if (hat) at(p.x, p.y, p.tilt, p.r / R) { winterHat(0f, time) }
}

private fun Pen.head(p: Pose, look: Look, body: Float) {
    save()
    move(p.x, p.y); turn(p.tilt); size(p.r / R * (1 + p.squash), p.r / R * (1 - p.squash))
    pale(body) {
        fill(circle(0f, 0f, R), Radial(-R * .3f, -R * .45f, R * 1.7f,
            intArrayOf(blend(look.glassTop, p.color, .08f), look.glassLow, blend(look.glassLow, p.color, .14f)), floatArrayOf(0f, .55f, 1f)))
        save()
        clip(circle(0f, 0f, R * .94f))
        fill(Track { oval(-R * .1f, -R * .78f, R * .78f, R * .46f) }, Linear(0f, -R, 0f, -R * .32f, WHITE.a(if (look.dark) .13f else .85f), WHITE.a(0f)))
        fill(Track { oval(0f, R * 1.02f, R * .8f, R * .34f) }, Linear(0f, R * .66f, 0f, R, p.color.a(0f), p.color.a(.22f)))
        restore()
    }
    stroke(circle(0f, 0f, R), 3.6f, Linear(-45f, -70f, 45f, 77f, blend(p.color, WHITE, if (look.dark) .6f else .3f), p.color, blend(p.color, look.ground, .3f)))
    for (side in intArrayOf(-1, 1)) eye(side * 23f + p.lookX * 17f, p.lookY * 17f, p, look)
    restore()
}

/** The same tall eyes as on the first screen. A smile shuts them into arcs. */
private fun Pen.eye(x: Float, y: Float, p: Pose, look: Look) {
    val joy = p.joy.coerceIn(0f, 1.15f)
    if (look.dark) glow(x, y, 34f, p.color, .26f)
    if (joy < .5f) {
        val h = mix(mix(34f, 7f, p.shut.coerceIn(0f, 1f)), 8f, joy * 2)
        fill(card(x - 8, y - h / 2, 16f, h, minOf(8f, h / 2)), Flat(p.color))
        if (h > 17f) fill(circle(x - 2, y - h / 2 + 6, 2.8f), Flat(WHITE.a(.87f)))
    } else {
        val k = joy * 2 - 1
        val w = mix(4f, 11f, k)
        stroke(Track { move(x - w, y + 3 * k); quad(x, y - 13 * k, x + w, y + 3 * k) }, mix(8f, 6.4f, k), Flat(p.color))
    }
}

/** In the units of the ring of 75, the middle of the ring is at zero. */
fun Pen.winterHat(bounce: Float, time: Float) {
    // The hem crosses the 75-unit ring at x = ±59, y = -46.
    // Close the crown up inside that hem so no fabric can protrude below it.
    val swing = sin(time * 1.8f) * 1.5f - 3.2f * bounce
    val px = 78f + swing
    val py = -63f + 1.4f * sin(time * 2.2f) + bounce * 4
    val velvet = Track {
        move(-59f, -54f)
        cubic(-54f, -84f, -39f, -118f, 3f, -118f)
        cubic(36f, -118f, 62f, -110f, px, py - 2)
        quad(61f, -71f, 45f, -84f)
        quad(56f, -69f, 59f, -54f)
        quad(0f, -65f, -59f, -54f)
        close()
    }
    fill(velvet, Linear(-48f, -112f, 47f, -60f, rgb(0xFF7563), rgb(0xEB3745), rgb(0xC61332)))
    save()
    clip(velvet)
    fill(Track {
        move(18f, -104f)
        cubic(46f, -107f, 57f, -84f, 83f, -57f)
        line(59f, -48f)
        quad(50f, -92f, 18f, -104f)
    }, Flat(rgb(0x91132C).a(.55f)))
    fill(Track {
        move(-46f, -72f)
        quad(-37f, -108f, -5f, -111f)
        quad(-31f, -99f, -46f, -72f)
    }, Flat(WHITE.a(.18f)))
    restore()
    fill(Track {
        move(-58f, -65f)
        cubic(-24f, -74f, 24f, -74f, 58f, -65f)
        cubic(72f, -62f, 69f, -36f, 56f, -39f)
        cubic(23f, -47f, -23f, -47f, -56f, -39f)
        cubic(-69f, -36f, -72f, -62f, -58f, -65f)
        close()
    }, Linear(0f, -67f, 0f, -40f, WHITE, rgb(0xF9FCFF), rgb(0xD4E3F7)))
    fill(circle(px, py, 15.5f), Radial(px - 4, py - 5, 21f, intArrayOf(WHITE, rgb(0xD2E1F7)), floatArrayOf(0f, 1f)))
}
