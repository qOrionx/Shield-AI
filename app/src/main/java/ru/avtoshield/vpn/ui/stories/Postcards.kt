package ru.avtoshield.vpn.ui.stories

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin

private val WHITE = rgb(0xFFFFFF)
private const val EVERY = 2.6f

/** The place of a postcard in the pack: aside, down, its angle and size. */
private val PLACES = arrayOf(floatArrayOf(-24f, 2f, -.13f, 1f), floatArrayOf(4f, -3f, .04f, .95f), floatArrayOf(31f, 1f, .2f, .9f))

/** A postcard at the moment [t]; [height] - which of them covers the others. */
internal class Postcard(val kind: Int, val x: Float, val y: Float, val angle: Float, val size: Float, val height: Float)

/** The three postcards from the lowest one. Every few seconds the upper one goes to the bottom of the pack. */
internal fun postcards(t: Float, still: Boolean): List<Postcard> {
    val turns = if (still) 0f else max(0f, t - 1.6f) / EVERY
    val turn = floor(turns).toInt()
    val k = glide(part((turns - turn) * EVERY, 1.4f, 2.4f))
    return List(3) { kind ->
        val from = (kind - turn).mod(3)
        val a = PLACES[from]
        val b = PLACES[(from + 2) % 3]
        val leaving = if (from == 0) hump(k) else 0f
        val rise = if (still) 1f else spring(t - .2f - from * .09f, .6f, .24f)
        Postcard(kind, mix(a[0], b[0], k) - leaving * 46, mix(a[1], b[1], k) - leaving * 10 + (1 - rise) * 100, mix(a[2], b[2], k) - leaving * .25f,
            mix(a[3], b[3], k), if (from == 0) (if (k < .5f) 1f else -3f) else .5f * k - from)
    }.sortedBy { it.height }
}

/** Little pictures from the stories themselves. The middle of the pack is at zero. */
fun Pen.postcards(t: Float, look: Look, still: Boolean) {
    for (c in postcards(t, still)) at(c.x, c.y, c.angle, c.size) {
        val sheet = card(-31f, -40f, 62f, 80f, 12f)
        val (top, low) = when (c.kind) {
            0 -> if (look.dark) 0x1A4B43 to 0x0E2A27 else 0xFFFFFF to 0xE2F6EF
            1 -> if (look.dark) 0x2C3A7A to 0x171E42 else 0xF3F5FF to 0xCFD8FF
            else -> if (look.dark) 0x1B4A66 to 0x0F2838 else 0xF1FAFF to 0xC4E4F6
        }
        val ink = if (look.dark) WHITE else rgb(0x23404A)
        shade(sheet, 14f, 6f, SHADOW.a(look.drop))
        fill(sheet, Linear(0f, -40f, 0f, 40f, rgb(top), rgb(low)))
        save()
        clip(sheet)
        when (c.kind) {
            0 -> {
                save(); picture(false, -44f, -41f, 88f, 46f, 0f, 1f); restore()
                fill(card(-22f, 13f, 32f, 5f, 2.5f), Flat(ink.a(.33f)))
                fill(card(-22f, 23f, 22f, 5f, 2.5f), Flat(ink.a(.19f)))
                at(19f, 18f, 0f, .85f + if (still) 0f else .1f * max(0f, sin(t * 3)).pow(6)) {
                    fill(Track { move(0f, 7.5f); cubic(-13f, -1.5f, -7.5f, -10.5f, 0f, -4.5f); cubic(7.5f, -10.5f, 13f, -1.5f, 0f, 7.5f); close() }, Flat(rgb(0xFF5D78)))
                }
            }
            1 -> {
                fun way(k: Float) = Pair(mix(-19f, 19f, k), 20f - 46f * hump(k))
                fun road(from: Float, to: Float) = Track { for (i in 0..24) { val (x, y) = way(mix(from, to, i / 24f)); if (i == 0) move(x, y) else line(x, y) } }
                fill(card(-1.5f, -4f, 3f, 38f, 1.5f), Flat(look.rose))
                stroke(road(0f, 1f), 3f, Flat(ink.a(.15f)))
                val k = if (still) 1f else t * .5f % 1f
                stroke(road(if (still) 0f else max(0f, k - .4f), k), 3f, Flat(look.good))
                for (x in floatArrayOf(-19f, 19f)) {
                    val box = card(x - 5.5f, 17f, 11f, 15f, 3f)
                    fill(box, Flat(if (look.dark) rgb(0x33427F) else WHITE))
                    stroke(box, 1f, Flat(if (look.dark) rgb(0x6F80C8) else rgb(0x8C9BE0)))
                }
                val (x, y) = way(k)
                if (!still) { glow(x, y, 13f, look.good, .8f); fill(circle(x, y, 3f), Flat(if (look.dark) WHITE else look.good)) }
            }
            else -> {
                at(0f, -6f + if (still) 0f else sin(t * 1.6f) * 2, -.06f, .62f) { letter(look) }
                fill(card(-20f, 20f, 40f, 4.5f, 2.2f), Flat(ink.a(.25f)))
                fill(card(-13f, 28f, 26f, 4.5f, 2.2f), Flat(ink.a(.15f)))
            }
        }
        restore()
        stroke(card(-30.4f, -39.4f, 60.8f, 78.8f, 11.5f), 1.2f, Flat(ink.a(.15f)))
    }
}
