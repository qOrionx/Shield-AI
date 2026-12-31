package ru.avtoshield.vpn.ui.stories

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import kotlin.math.PI
import kotlin.math.roundToInt

/** Draws the scenes on the screen. */
class CanvasPen(private val canvas: Canvas) : Pen {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
    private val alphas = ArrayDeque<Float>()
    private var alpha = 1f

    override fun save() { canvas.save(); alphas.addLast(alpha) }
    override fun restore() { canvas.restore(); alpha = alphas.removeLast() }
    override fun move(x: Float, y: Float) = canvas.translate(x, y)
    override fun turn(angle: Float) = canvas.rotate(angle * 180 / PI.toFloat())
    override fun size(x: Float, y: Float) = canvas.scale(x, y)
    override fun dim(alpha: Float) { this.alpha *= alpha.coerceIn(0f, 1f) }
    override fun clip(track: Track) { canvas.clipPath(path(track)) }

    override fun fill(track: Track, ink: Ink) { dip(ink); paint.style = Paint.Style.FILL; draw(track) }

    override fun stroke(track: Track, width: Float, ink: Ink) {
        dip(ink)
        paint.style = Paint.Style.STROKE; paint.strokeWidth = width; paint.strokeCap = Paint.Cap.ROUND; paint.strokeJoin = Paint.Join.ROUND
        draw(track)
    }

    override fun shade(track: Track, blur: Float, down: Float, color: Int) {
        val shown = color.a((color ushr 24) / 255f * alpha)
        dip(Flat(color)); paint.style = Paint.Style.FILL
        // The width of a blur is counted differently here and on the web, where the scenes were tried out.
        paint.setShadowLayer(blur * .87f, 0f, down, shown)
        draw(track)
        paint.clearShadowLayer()
    }

    override fun words(text: String, x: Float, y: Float, size: Float, color: Int) {
        dip(Flat(color))
        paint.style = Paint.Style.FILL; paint.textSize = size; paint.textAlign = Paint.Align.CENTER; paint.typeface = BOLD
        canvas.drawText(text, x, y - (paint.ascent() + paint.descent()) / 2, paint)
    }

    private fun dip(ink: Ink) {
        paint.shader = when (ink) {
            is Flat -> null
            is Linear -> LinearGradient(ink.x0, ink.y0, ink.x1, ink.y1, ink.colors, null, Shader.TileMode.CLAMP)
            is Radial -> RadialGradient(ink.x, ink.y, ink.r, ink.colors, ink.stops, Shader.TileMode.CLAMP)
        }
        paint.color = if (ink is Flat) ink.color else -1
        paint.alpha = (paint.alpha * alpha).roundToInt()
    }

    /** Simple shapes go to the video core as they are, a path has to be cut into triangles first. */
    private fun draw(track: Track) {
        val (kind, n) = track.steps.singleOrNull() ?: return canvas.drawPath(path(track), paint)
        when (kind) {
            'O' -> canvas.drawOval(n[0] - n[2], n[1] - n[3], n[0] + n[2], n[1] + n[3], paint)
            'B' -> canvas.drawRoundRect(n[0], n[1], n[0] + n[2], n[1] + n[3], n[4], n[4], paint)
            else -> canvas.drawPath(path(track), paint)
        }
    }

    private fun path(track: Track) = Path().apply {
        for ((kind, n) in track.steps) when (kind) {
            'M' -> moveTo(n[0], n[1])
            'L' -> lineTo(n[0], n[1])
            'Q' -> quadTo(n[0], n[1], n[2], n[3])
            'C' -> cubicTo(n[0], n[1], n[2], n[3], n[4], n[5])
            'Z' -> close()
            'O' -> addOval(RectF(n[0] - n[2], n[1] - n[3], n[0] + n[2], n[1] + n[3]), Path.Direction.CW)
            'B' -> addRoundRect(RectF(n[0], n[1], n[0] + n[2], n[1] + n[3]), n[4], n[4], Path.Direction.CW)
        }
    }

    private companion object { val BOLD: Typeface = Typeface.create(Typeface.DEFAULT, 600, false) }
}
