package ru.avtoshield.vpn.ui.stories

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** What the scenes are drawn with. They know nothing of Android, so a test can look at every frame of them. */
interface Pen {
    fun save()
    fun restore()
    fun move(x: Float, y: Float)
    fun turn(angle: Float)
    fun size(x: Float, y: Float)
    /** Everything until [restore] is paler. */
    fun dim(alpha: Float)
    fun clip(track: Track)
    fun fill(track: Track, ink: Ink)
    fun stroke(track: Track, width: Float, ink: Ink)
    /** The shadow of a shape that is filled right after it. */
    fun shade(track: Track, blur: Float, down: Float, color: Int)
    /** In the middle of the point. */
    fun words(text: String, x: Float, y: Float, size: Float, color: Int)
}

sealed interface Ink
data class Flat(val color: Int) : Ink
class Linear(val x0: Float, val y0: Float, val x1: Float, val y1: Float, vararg val colors: Int) : Ink
class Radial(val x: Float, val y: Float, val r: Float, val colors: IntArray, val stops: FloatArray) : Ink

/** A shape as a list of steps: a letter of the step and its numbers. */
class Track(build: Track.() -> Unit) {
    val steps = ArrayList<Pair<Char, FloatArray>>()
    init { build() }
    fun move(x: Float, y: Float) { steps += 'M' to floatArrayOf(x, y) }
    fun line(x: Float, y: Float) { steps += 'L' to floatArrayOf(x, y) }
    fun quad(a: Float, b: Float, x: Float, y: Float) { steps += 'Q' to floatArrayOf(a, b, x, y) }
    fun cubic(a: Float, b: Float, c: Float, d: Float, x: Float, y: Float) { steps += 'C' to floatArrayOf(a, b, c, d, x, y) }
    fun close() { steps += 'Z' to floatArrayOf() }
    fun oval(x: Float, y: Float, rx: Float, ry: Float = rx) { steps += 'O' to floatArrayOf(x, y, rx, ry) }
    fun box(x: Float, y: Float, w: Float, h: Float, r: Float) { steps += 'B' to floatArrayOf(x, y, w, h, r) }
}

fun circle(x: Float, y: Float, r: Float) = Track { oval(x, y, r) }
fun card(x: Float, y: Float, w: Float, h: Float, r: Float) = Track { box(x, y, w, h, r) }

inline fun Pen.at(x: Float, y: Float, angle: Float = 0f, size: Float = 1f, draw: () -> Unit) {
    save(); move(x, y); if (angle != 0f) turn(angle); if (size != 1f) size(size, size); draw(); restore()
}
inline fun Pen.pale(alpha: Float, draw: () -> Unit) { if (alpha > .003f) { save(); dim(alpha.coerceAtMost(1f)); draw(); restore() } }

// ---- Colours

fun rgb(hex: Int) = hex or (0xFF shl 24)
fun Int.a(alpha: Float) = (this and 0xFFFFFF) or ((alpha.coerceIn(0f, 1f) * 255).roundToInt() shl 24)
fun blend(a: Int, b: Int, k: Float): Int {
    val q = k.coerceIn(0f, 1f)
    fun part(shift: Int) = ((a ushr shift and 255) + ((b ushr shift and 255) - (a ushr shift and 255)) * q).roundToInt() shl shift
    return part(24) or part(16) or part(8) or part(0)
}
fun Pen.glow(x: Float, y: Float, r: Float, color: Int, alpha: Float) {
    if (alpha <= .003f || r <= 0f) return
    fill(circle(x, y, r), Radial(x, y, r, intArrayOf(color.a(alpha), color.a(alpha * .55f), color.a(alpha * .13f), color.a(0f)), floatArrayOf(0f, .35f, .7f, 1f)))
}

// ---- Motion

fun mix(a: Float, b: Float, k: Float) = a + (b - a) * k
fun part(t: Float, from: Float, to: Float) = ((t - from) / (to - from)).coerceIn(0f, 1f)
fun ease(k: Float) = 1 - (1 - k) * (1 - k) * (1 - k)
fun glide(k: Float) = if (k < .5f) 4 * k * k * k else 1 - (2 - 2 * k) * (2 - 2 * k) * (2 - 2 * k) / 2
fun hump(k: Float) = sin(PI.toFloat() * k.coerceIn(0f, 1f))
/** [t] seconds after the push; [length] of one swing; [bounce] 0 - without a rebound. */
fun spring(t: Float, length: Float = .55f, bounce: Float = .22f): Float {
    if (t <= 0f) return 0f
    val w = 2 * PI.toFloat() / length
    val z = 1 - bounce
    val q = w * sqrt(max(1e-6f, 1 - z * z))
    return 1 - kotlin.math.exp(-z * w * t) * (cos(q * t) + z * w / q * sin(q * t))
}
