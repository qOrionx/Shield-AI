package ru.avtoshield.vpn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import ru.avtoshield.vpn.ui.stories.*
import java.io.File
import java.util.Locale

/** Writes the scenes down as commands of a web canvas: with SHIELD_FRAMES set they can be looked at in a browser. */
private class Script : Pen {
    val out = StringBuilder()
    var depth = 0
    private fun n(v: Float): String { assertTrue(v.isFinite()); return String.format(Locale.US, "%.3f", v) }
    private fun c(v: Int) = "'rgba(${v ushr 16 and 255},${v ushr 8 and 255},${v and 255},${String.format(Locale.US, "%.3f", (v ushr 24) / 255f)})'"
    private fun path(t: Track) {
        out.append("g.beginPath();")
        for ((kind, a) in t.steps) {
            val v = a.map(::n)
            out.append(when (kind) {
                'M' -> "g.moveTo(${v[0]},${v[1]});"; 'L' -> "g.lineTo(${v[0]},${v[1]});"
                'Q' -> "g.quadraticCurveTo(${v.joinToString(",")});"; 'C' -> "g.bezierCurveTo(${v.joinToString(",")});"; 'Z' -> "g.closePath();"
                'O' -> { assertTrue(a[2] >= 0 && a[3] >= 0); "g.ellipse(${v[0]},${v[1]},${v[2]},${v[3]},0,0,7);" }
                else -> { assertTrue(a[2] >= 0 && a[3] >= 0 && a[4] >= 0); "g.roundRect(${v.joinToString(",")});" }
            })
        }
    }
    private fun ink(i: Ink) = when (i) {
        is Flat -> c(i.color)
        is Linear -> "G(g.createLinearGradient(${n(i.x0)},${n(i.y0)},${n(i.x1)},${n(i.y1)}),[${i.colors.withIndex().joinToString(",") { (k, v) -> "[${k / (i.colors.size - 1f)},${c(v)}]" }}])"
        is Radial -> { assertTrue(i.r > 0); "G(g.createRadialGradient(${n(i.x)},${n(i.y)},0,${n(i.x)},${n(i.y)},${n(i.r)}),[${i.colors.indices.joinToString(",") { "[${i.stops[it]},${c(i.colors[it])}]" }}])" }
    }
    override fun save() { depth++; out.append("g.save();") }
    override fun restore() { depth--; assertTrue(depth >= 0); out.append("g.restore();") }
    override fun move(x: Float, y: Float) { out.append("g.translate(${n(x)},${n(y)});") }
    override fun turn(angle: Float) { out.append("g.rotate(${n(angle)});") }
    override fun size(x: Float, y: Float) { out.append("g.scale(${n(x)},${n(y)});") }
    override fun dim(alpha: Float) { out.append("g.globalAlpha*=${n(alpha.coerceIn(0f, 1f))};") }
    override fun clip(track: Track) { path(track); out.append("g.clip();") }
    override fun fill(track: Track, ink: Ink) { path(track); out.append("g.fillStyle=${ink(ink)};g.fill();") }
    override fun stroke(track: Track, width: Float, ink: Ink) { path(track); out.append("g.lineWidth=${n(width)};g.strokeStyle=${ink(ink)};g.stroke();") }
    override fun shade(track: Track, blur: Float, down: Float, color: Int) { path(track); out.append("g.shadowBlur=${n(blur)}*K;g.shadowOffsetY=${n(down)}*K;g.shadowColor=${c(color)};g.fillStyle=${c(color)};g.fill();g.shadowColor='transparent';") }
    override fun words(text: String, x: Float, y: Float, size: Float, color: Int) { out.append("g.font='600 ${n(size)}px -apple-system';g.fillStyle=${c(color)};g.fillText('$text',${n(x)},${n(y)});") }
}

class StoriesTest {
    private fun frame(scene: Scene, t: Float, look: Look, hat: Boolean) = Script().apply {
        fill(card(0f, 0f, 376f, 400f, 0f), Linear(0f, -96f, 0f, 400f, look.sky.getValue(scene), look.ground))
        dust(376f, 780f, t, 0f, look)
        scene.draw(this, t, t, look)
        face(scene.pose(t, look), look, hat, t)
    }

    @Test fun `every moment of every scene can be drawn`() {
        for (scene in Scene.entries) for (look in listOf(Look.Night, Look.Day)) {
            var t = 0f
            while (t < scene.length + 1) { assertEquals(0, frame(scene, t, look, true).depth); t += 1 / 30f }
            frame(scene, 99f, look, false)
        }
    }

    @Test fun `a scene ends with a smile and stands still`() {
        for (scene in Scene.entries) {
            val end = scene.pose(scene.length, Look.Night)
            assertTrue(end.joy > .97f, scene.name)
            assertEquals(end.x, scene.pose(99f, Look.Night).x, .3f)
            assertEquals(Look.Night.good, end.color)
        }
    }

    @Test fun `postcards change places without jumps`() {
        var before = postcards(3f, false).associateBy { it.kind }
        for (i in 1..1200) { // more than two full circles of the pack
            val now = postcards(3f + i / 60f, false)
            assertEquals(setOf(0, 1, 2), now.map { it.kind }.toSet())
            for (c in now) before.getValue(c.kind).let { assertTrue(kotlin.math.hypot(c.x - it.x, c.y - it.y) < 7f && kotlin.math.abs(c.angle - it.angle) < .06f, "${c.kind} at $i") }
            before = now.associateBy { it.kind }
        }
        for (look in listOf(Look.Night, Look.Day)) for (i in 0..300) assertEquals(0, Script().apply { postcards(i / 30f, look, false) }.depth)
    }

    @Test fun `frames for the eye`() {
        val dir = System.getenv("SHIELD_FRAMES") ?: return
        val rows = listOf(
            Scene.ADDRESS to listOf(.75f, 1.2f, 1.65f, 2.2f, 4.2f), Scene.SPEED to listOf(.85f, 1f, 1.95f, 3.12f, 4.4f),
            Scene.REPORT to listOf(.7f, 1.5f, 2.85f, 3.12f, 4.4f), Scene.CALM to listOf(.3f, .9f, 1.1f, 1.4f, 3f))
        for ((name, look) in listOf("night" to Look.Night, "day" to Look.Day)) {
            val body = rows.flatMapIndexed { y, (scene, times) -> times.mapIndexed { x, t -> "g.save();g.beginPath();g.rect(${x * 380},${y * 404},376,400);g.clip();g.translate(${x * 380},${y * 404});${frame(scene, t, look, y != 1).out}g.restore();" } }
            val cards = listOf(.35f, 2f, 3.55f, 4.4f, 9f).mapIndexed { x, t -> "g.save();g.translate(${x * 160 + 80},60);g.beginPath();g.rect(-75,-57,150,114);g.clip();g.fillStyle='${if (look.dark) "#161E3A" else "#EAEEFF"}';g.fillRect(-75,-57,150,114);${Script().apply { postcards(t, look, x == 4) }.out}g.restore();" }
            File(dir, "$name-cards.html").writeText("<meta charset=utf-8><body style='margin:0;background:#000'><canvas width=1600 height=240 style='width:800px'></canvas><script>const K=2,g=document.querySelector('canvas').getContext('2d'),G=(q,s)=>{s.forEach(v=>q.addColorStop(...v));return q};g.scale(2,2);g.lineCap=g.lineJoin='round';${cards.joinToString("\n")}</script>")
            File(dir, "$name.html").writeText("<meta charset=utf-8><body style='margin:0;background:#000'><canvas width=1896 height=1612></canvas><script>const K=1,g=document.querySelector('canvas').getContext('2d'),G=(q,s)=>{s.forEach(v=>q.addColorStop(...v));return q};g.lineCap=g.lineJoin='round';g.textAlign='center';g.textBaseline='middle';${body.joinToString("\n")}</script>")
        }
    }
}
