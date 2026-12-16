package com.vani.app.executor

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * F23: canvas calibration and drawing verification. Find the canvas, draw a test stroke and undo it to learn the offset and
 * scale, draw each shape, compare the new pixels with the plan, and on a miss undo, correct and retry once.
 * Pure Kotlin (the phone is behind [CanvasPort]), unit tested on a JVM.
 */

/** A screenshot in screen pixels, ARGB, row by row. */
class Picture(val w: Int, val h: Int, val px: IntArray) {
    fun at(x: Int, y: Int) = px[y * w + x]
}

sealed interface Shot {
    class Ok(val picture: Picture) : Shot
    /** The app blocks screenshots. */
    data object Secure : Shot
    /** No screenshot for another reason (old Android, screen off). */
    data object Unavailable : Shot
}

interface CanvasPort {
    suspend fun shot(): Shot
    /** One continuous stroke through [points]. */
    suspend fun stroke(points: List<Pair<Int, Int>>): Boolean
    suspend fun tap(x: Int, y: Int): Boolean
    suspend fun hasUndo(): Boolean
    suspend fun undo(): Boolean
}

/** One stroke of a scene. [color] is RGB, or null for "whatever is selected". */
data class PlanShape(val points: List<Pair<Int, Int>>, val color: Int? = null)

object Canvases {
    private val UNDO = Regex("(?i)(^|[^a-z])undo($|[^a-z])")

    /** The largest big, empty (childless, textless) element: how a drawing surface shows up in the tree. */
    fun find(root: UiNode, screen: Pair<Int, Int>): Bounds? {
        val (w, h) = screen
        return root.walk()
            .filter { it.visible && !it.editable && !it.scrollable && it.text.isNullOrBlank() && it.children.isEmpty() }
            .map { it.bounds.clip(w, h) }
            .filter { it.area >= w.toLong() * h / 5 }
            .maxByOrNull { it.area }
    }

    /** [canvas] cut back until no button or label (toolbar, floating button) lies on it. Null when too little is left. */
    fun clearOf(canvas: Bounds, root: UiNode?, keyboardTop: Int = Int.MAX_VALUE): Bounds? {
        var c = if (keyboardTop < canvas.b) canvas.copy(b = keyboardTop) else canvas
        val controls = root?.walk()?.filter {
            it.visible && it.bounds.area > 0 && (it.clickable || !it.text.isNullOrBlank() || !it.contentDesc.isNullOrBlank())
        }?.map { it.bounds }?.filterNot { it.l <= canvas.l && it.t <= canvas.t && it.r >= canvas.r && it.b >= canvas.b }?.toList().orEmpty()
        for (o in controls) {
            if (o.l >= c.r || o.r <= c.l || o.t >= c.b || o.b <= c.t) continue
            c = listOf(c.copy(t = o.b), c.copy(b = o.t), c.copy(l = o.r), c.copy(r = o.l)).maxBy { it.area }
        }
        return c.takeIf { it.r - it.l >= 100 && it.b - it.t >= 100 && it.area >= canvas.area / 4 }
    }

    fun undoButton(root: UiNode): UiNode? = root.walk().firstOrNull { n ->
        n.visible && n.enabled && n.bounds.area > 0 &&
            listOf(n.text, n.contentDesc, n.viewId?.substringAfterLast('/')).any { it != null && UNDO.containsMatchIn(it) }
    }

    fun parseColor(s: String): Int? =
        s.trim().removePrefix("#").takeIf { it.length == 6 }?.toIntOrNull(16)

    /** "x,y;x,y" in screen fractions to pixels. */
    fun points(spec: String, screen: Pair<Int, Int>): List<Pair<Int, Int>> = spec.split(';').filter { it.isNotBlank() }.map { seg ->
        val p = seg.split(',').map { it.trim().toDoubleOrNull() }
        val x = p.getOrNull(0); val y = p.getOrNull(1)
        require(p.size == 2 && x != null && y != null && x in 0.0..1.0 && y in 0.0..1.0) { "bad point \"${seg.trim()}\": use x,y from 0 to 1" }
        (x * screen.first).roundToInt() to (y * screen.second).roundToInt()
    }

    /** Strokes separated by '|', back to front, each optionally starting with "#RRGGBB:", in any form [ShapePaths.parse] takes. */
    fun shapes(spec: String, defaultColor: Int?, screen: Pair<Int, Int>): List<PlanShape> =
        spec.split('|').filter { it.isNotBlank() }.map { part ->
            val t = part.trim()
            val own = if (t.startsWith("#")) requireNotNull(parseColor(t.substringBefore(':'))) { "bad colour in \"${t.take(9)}\"" } else null
            PlanShape(ShapePaths.parse(if (own != null) t.substringAfter(':') else t, screen), own ?: defaultColor)
        }
}

object CanvasMath {
    private const val CHANGED = 60
    private const val SAME_COLOR = 96

    fun distance(a: Int, b: Int): Int =
        abs((a shr 16 and 255) - (b shr 16 and 255)) + abs((a shr 8 and 255) - (b shr 8 and 255)) + abs((a and 255) - (b and 255))

    fun sameColor(a: Int, b: Int) = distance(a, b) <= SAME_COLOR

    /** Indexes (y * w + x) inside [c] that differ between the two pictures. */
    fun changed(before: Picture, after: Picture, c: Bounds): IntArray {
        val out = ArrayList<Int>()
        for (y in c.t until min(c.b, before.h)) for (x in c.l until min(c.r, before.w)) {
            if (distance(before.at(x, y), after.at(x, y)) > CHANGED) out.add(y * before.w + x)
        }
        return out.toIntArray()
    }

    /** The most common colour among [at], averaged within its bucket so soft edges do not count. */
    fun dominant(p: Picture, at: IntArray): Int? {
        val top = at.asSequence().map { p.px[it] }.groupBy { it and 0x00F0F0F0 }.values.maxByOrNull { it.size } ?: return null
        fun avg(shift: Int) = top.sumOf { (it shr shift and 255).toLong() }.div(top.size).toInt()
        return (avg(16) shl 16) or (avg(8) shl 8) or avg(0)
    }

    fun length(points: List<Pair<Int, Int>>): Double =
        points.zipWithNext().sumOf { (a, b) -> hypot((b.first - a.first).toDouble(), (b.second - a.second).toDouble()) }

    private fun toSegment(px: Double, py: Double, a: Pair<Int, Int>, b: Pair<Int, Int>): Double {
        val dx = (b.first - a.first).toDouble(); val dy = (b.second - a.second).toDouble()
        val len = dx * dx + dy * dy
        val k = if (len == 0.0) 0.0 else (((px - a.first) * dx + (py - a.second) * dy) / len).coerceIn(0.0, 1.0)
        return hypot(px - a.first - k * dx, py - a.second - k * dy)
    }

    fun box(points: List<Pair<Int, Int>>) = Bounds(points.minOf { it.first }, points.minOf { it.second }, points.maxOf { it.first }, points.maxOf { it.second })

    fun box(at: IntArray, w: Int): Bounds {
        var l = Int.MAX_VALUE; var t = Int.MAX_VALUE; var r = 0; var b = 0
        for (i in at) { l = min(l, i % w); r = max(r, i % w); t = min(t, i / w); b = max(b, i / w) }
        return Bounds(l, t, r, b)
    }

    /** Centre and radius when the planned points lie on one closed circle. */
    fun planCircle(points: List<Pair<Int, Int>>): Triple<Double, Double, Double>? {
        if (points.size < 13) return null
        val b = box(points)
        val cx = (b.l + b.r) / 2.0; val cy = (b.t + b.b) / 2.0
        val radii = points.map { hypot(it.first - cx, it.second - cy) }
        val r = radii.average()
        val closed = hypot((points.first().first - points.last().first).toDouble(), (points.first().second - points.last().second).toDouble()) <= r / 4
        return if (r > 0 && closed && radii.all { abs(it - r) <= r * 0.04 }) Triple(cx, cy, r) else null
    }

    /** Least squares circle through the pixels [at]. */
    fun fitCircle(at: IntArray, w: Int): Triple<Double, Double, Double>? {
        if (at.size < 3) return null
        val mx = at.sumOf { (it % w).toDouble() } / at.size; val my = at.sumOf { (it / w).toDouble() } / at.size
        var uu = 0.0; var vv = 0.0; var uv = 0.0; var uz = 0.0; var vz = 0.0; var z = 0.0
        for (i in at) {
            val u = i % w - mx; val v = i / w - my; val s = u * u + v * v
            uu += u * u; vv += v * v; uv += u * v; uz += u * s; vz += v * s; z += s
        }
        val det = uu * vv - uv * uv
        if (abs(det) < 1e-6) return null
        val a = (uz * vv - vz * uv) / (2 * det); val b = (vz * uu - uz * uv) / (2 * det)
        return Triple(mx + a, my + b, kotlin.math.sqrt(a * a + b * b + z / at.size))
    }

    data class Score(val ok: Boolean, val overlap: Double, val circleOff: Double?, val ink: IntArray)

    /** How well the pixels that appeared in [color] match the planned stroke. */
    fun judge(before: Picture, after: Picture, canvas: Bounds, plan: List<Pair<Int, Int>>, color: Int?): Score {
        val diff = changed(before, after, canvas)
        val wanted = color ?: dominant(after, diff)
        val ink = diff.filter { wanted != null && sameColor(after.px[it], wanted) }.toIntArray()
        if (wanted == null || ink.isEmpty()) return Score(false, 0.0, null, ink)
        val w = after.w
        val b = box(plan)
        val thick = (ink.size / length(plan).coerceAtLeast(1.0)).coerceAtMost((canvas.r - canvas.l) * 0.08)
        val tol = thick / 2 + max(3.0, hypot((b.r - b.l).toDouble(), (b.b - b.t).toDouble()) * 0.02)

        val step = max(1, ink.size / 4000)
        var seen = 0; var near = 0
        for (k in ink.indices step step) {
            val x = (ink[k] % w).toDouble(); val y = (ink[k] / w).toDouble()
            seen++
            if (plan.zipWithNext().any { (p, q) -> toSegment(x, y, p, q) <= tol }) near++
        }

        // A sample counts when new ink is near it, or the colour was already there before (overlapping shapes).
        val isInk = java.util.BitSet(w * after.h).apply { ink.forEach { set(it) } }
        val r = tol.roundToInt()
        fun covered(x: Int, y: Int): Boolean {
            for (dy in -r..r) for (dx in -r..r) {
                val px = x + dx; val py = y + dy
                if (dx * dx + dy * dy <= r * r && px in 0 until w && py in 0 until after.h && isInk[py * w + px]) return true
            }
            return x in 0 until w && y in 0 until after.h && sameColor(before.at(x, y), wanted)
        }
        var total = 0; var hit = 0
        val gap = max(2.0, length(plan) / 600)
        for ((p, q) in plan.zipWithNext()) {
            val n = max(1, (hypot((q.first - p.first).toDouble(), (q.second - p.second).toDouble()) / gap).toInt())
            for (i in 0..n) {
                total++
                if (covered(p.first + (q.first - p.first) * i / n, p.second + (q.second - p.second) * i / n)) hit++
            }
        }
        val overlap = min(near.toDouble() / seen, hit.toDouble() / total)

        val circleOff = planCircle(plan)?.let { (cx, cy, radius) ->
            val f = fitCircle(ink, w) ?: return@let Double.MAX_VALUE
            max(hypot(f.first - cx, f.second - cy), abs(f.third - radius)) / radius
        }
        val circleOk = circleOff == null || circleOff <= 0.02 || circleOff * (planCircle(plan)?.third ?: 0.0) <= 3.0
        return Score(overlap >= 0.9 && circleOk, overlap, circleOff, ink)
    }

    /**
     * The closed area of one colour around ([sx], [sy]). Null when it reaches the canvas edge, which means the outline has a gap
     * (or there is no outline).
     */
    fun closedRegion(p: Picture, canvas: Bounds, sx: Int, sy: Int): IntArray? {
        val seed = p.at(sx, sy)
        val seen = java.util.BitSet(p.w * p.h)
        val queue = IntArray((canvas.r - canvas.l) * (canvas.b - canvas.t))
        var head = 0; var tail = 0
        queue[tail++] = sy * p.w + sx; seen.set(sy * p.w + sx)
        while (head < tail) {
            val i = queue[head++]; val x = i % p.w; val y = i / p.w
            if (x <= canvas.l || x >= canvas.r - 1 || y <= canvas.t || y >= canvas.b - 1) return null
            for (n in intArrayOf(i - 1, i + 1, i - p.w, i + p.w)) {
                if (!seen[n] && distance(p.px[n], seed) <= 48) { seen.set(n); queue[tail++] = n }
            }
        }
        return queue.copyOf(tail)
    }
}

/** Where a sent point lands: drawn = drawnC + scale * (sent - sentC). [correct] is the inverse. */
data class Calibration(
    val sentX: Double = 0.0, val sentY: Double = 0.0,
    val drawnX: Double = 0.0, val drawnY: Double = 0.0,
    val scaleX: Double = 1.0, val scaleY: Double = 1.0,
) {
    fun correct(p: Pair<Int, Int>, canvas: Bounds): Pair<Int, Int> =
        (sentX + (p.first - drawnX) / scaleX).roundToInt().coerceIn(canvas.l + 1, canvas.r - 2) to
            (sentY + (p.second - drawnY) / scaleY).roundToInt().coerceIn(canvas.t + 1, canvas.b - 2)

    /** Also moves future strokes back by an error that was measured on a finished one. */
    fun shifted(errorX: Double, errorY: Double) = copy(drawnX = drawnX + errorX, drawnY = drawnY + errorY)
}

/** Draws on [canvas] and answers only from what the screenshots show: VERIFIED, UNCONFIRMED or FAILED. */
class CanvasDraw(private val port: CanvasPort, private val canvas: Bounds) {
    private fun hex(c: Int) = "#%06X".format(c)
    private fun inside(p: Pair<Int, Int>) = p.first in canvas.l until canvas.r && p.second in canvas.t until canvas.b
    private suspend fun picture() = (port.shot() as? Shot.Ok)?.picture
    private val outside get() = "FAILED: nothing was drawn: a point is outside the clear canvas (x ${canvas.l}-${canvas.r}, y ${canvas.t}-${canvas.b} px)."

    /** True when Undo removed everything that differs from [before]. */
    private suspend fun undone(before: Picture): Boolean {
        if (!port.undo()) return false
        val now = picture() ?: return false
        return CanvasMath.changed(before, now, canvas).size <= 20
    }

    /** [blindOnSecure]: the canvas came from the tree, so it may be drawn on even when screenshots are blocked. */
    suspend fun draw(shapes: List<PlanShape>, blindOnSecure: Boolean): String {
        if (shapes.isEmpty()) return "FAILED: there is nothing to draw."
        if (shapes.any { s -> !s.points.all(::inside) }) return outside
        val first = port.shot()
        if (first !is Shot.Ok) {
            if (first == Shot.Secure && !blindOnSecure) return "FAILED: ${SecureScreen.HAND_OVER} Nothing was drawn."
            val color = shapes[0].color
            val same = shapes.takeWhile { it.color == color }
            for ((i, s) in same.withIndex()) {
                if (!port.stroke(s.points)) return "UNCONFIRMED: drawn, not verified: stroke ${i + 1} was rejected."
            }
            val rest = if (same.size < shapes.size) " Stopped before shape ${same.size + 1}: select its colour, then draw the rest." else ""
            return "UNCONFIRMED: drawn, not verified (no screenshot is possible here): ${same.size} of ${shapes.size} shapes.$rest"
        }

        val canUndo = port.hasUndo()
        var cal = Calibration()
        var brush = shapes[0].color
        if (canUndo) {
            val arm = min(canvas.r - canvas.l, canvas.b - canvas.t) * 15 / 100
            val x = canvas.l + (canvas.r - canvas.l) * 3 / 10; val y = canvas.t + (canvas.b - canvas.t) * 3 / 10
            val test = listOf(x to y, x + arm to y, x + arm to y + arm)
            val before = first.picture
            if (!port.stroke(test)) return "FAILED: the test stroke was rejected. Nothing was drawn."
            val after = picture() ?: return "UNCONFIRMED: a test stroke was sent but the screen could not be read. It may still be on the canvas."
            val diff = CanvasMath.changed(before, after, canvas)
            if (diff.isEmpty()) return "FAILED: the test stroke left no mark. Select a drawing tool and a colour that shows on the canvas, then try again."
            val seen = CanvasMath.dominant(after, diff)!!
            if (!undone(before)) return "UNCONFIRMED: the test mark could not be undone, so I stopped. Remove it before drawing."
            val wanted = brush
            if (wanted != null && !CanvasMath.sameColor(seen, wanted)) {
                return "FAILED: nothing was drawn: the selected colour draws ${hex(seen)}, not ${hex(wanted)}. Select the colour, then try again."
            }
            brush = wanted ?: seen
            val box = CanvasMath.box(diff, before.w)
            val thick = diff.size / (2.0 * arm)
            fun scale(size: Int) = ((size - thick) / arm).let { if (abs(it - 1) < 0.04 || it !in 0.5..2.0) 1.0 else it }
            val sx = scale(box.r - box.l); val sy = scale(box.b - box.t)
            val even = abs(sx - sy) < 0.15
            cal = Calibration(x + arm / 2.0, y + arm / 2.0, (box.l + box.r) / 2.0, (box.t + box.b) / 2.0, if (even) sx else 1.0, if (even) sy else 1.0)
            if (hypot(cal.drawnX - cal.sentX, cal.drawnY - cal.sentY) < 3) cal = cal.copy(drawnX = cal.sentX, drawnY = cal.sentY)
        }

        val results = ArrayList<String>()
        fun done() = if (results.isEmpty()) "No shape was finished." else "Verified so far: ${results.joinToString()}."
        for ((i, shape) in shapes.withIndex()) {
            val n = i + 1
            val color = shape.color ?: brush
            val current = brush
            if (color != null && current != null && !CanvasMath.sameColor(color, current)) {
                return "UNCONFIRMED: the scene is not finished. ${done()} Select colour ${hex(color)}, then call draw with the shapes from number $n."
            }
            var tries = 0
            while (true) {
                tries++
                val before = picture() ?: return "UNCONFIRMED: the screen could not be read before shape $n. ${done()}"
                val sent = shape.points.map { cal.correct(it, canvas) }
                if (!port.stroke(sent)) return "UNCONFIRMED: the stroke for shape $n was rejected. ${done()}"
                val after = picture() ?: return "UNCONFIRMED: shape $n was drawn, not verified. ${done()}"
                val score = CanvasMath.judge(before, after, canvas, shape.points, color)
                val percent = (score.overlap * 100).toInt()
                if (score.ok) { results.add("shape $n ($percent% overlap)"); brush = color ?: CanvasMath.dominant(after, score.ink); break }
                val marked = CanvasMath.changed(before, after, canvas).isNotEmpty()
                if (!marked) return "UNCONFIRMED: shape $n left no new mark. ${done()}"
                if (tries > 1 || !canUndo) {
                    return "UNCONFIRMED: shape $n does not match the plan ($percent% overlap) and is still on the canvas. ${done()}"
                }
                if (score.ink.isNotEmpty()) {
                    val got = CanvasMath.box(score.ink, after.w); val want = CanvasMath.box(shape.points)
                    cal = cal.shifted((got.l + got.r - want.l - want.r) / 2.0, (got.t + got.b - want.t - want.b) / 2.0)
                }
                if (!undone(before)) return "UNCONFIRMED: shape $n does not match the plan and Undo did not remove it. ${done()}"
            }
        }
        val note = if (canUndo) "" else " No Undo button was found, so there was no test stroke and no retry."
        return "VERIFIED: ${results.joinToString()}.$note"
    }

    /** Taps the already selected fill bucket at [seed], only when the outline around it has no gap. */
    suspend fun fill(seed: Pair<Int, Int>, color: Int?): String {
        if (!inside(seed)) return outside
        val before = picture() ?: return "FAILED: nothing was filled: the outline cannot be checked without a screenshot."
        val region = CanvasMath.closedRegion(before, canvas, seed.first, seed.second)
            ?: return "FAILED: nothing was filled: the outline around that point has a gap (or there is no outline)."
        if (region.size < 100) return "FAILED: nothing was filled: that point is on a line or the area is too small."
        if (!port.tap(seed.first, seed.second)) return "FAILED: the fill tap was rejected."
        val after = picture() ?: return "UNCONFIRMED: filled, not verified."
        val diff = CanvasMath.changed(before, after, canvas)
        if (diff.isEmpty()) return "UNCONFIRMED: nothing changed. Is the fill tool selected and the colour different?"
        val inRegion = region.toHashSet()
        val inner = diff.count { it in inRegion }
        val spill = diff.size - inner
        val rightColor = color == null || CanvasMath.dominant(after, diff)?.let { CanvasMath.sameColor(it, color) } == true
        val ok = inner >= region.size * 0.9 && spill <= max(region.size * 0.05, 12 * kotlin.math.sqrt(region.size.toDouble())) && rightColor
        if (ok) return "VERIFIED: the closed area was filled."
        val back = port.hasUndo() && undone(before)
        return if (back) "FAILED: the fill did not match (wrong colour or area) and was undone." else "UNCONFIRMED: the fill does not match and is still on the canvas."
    }
}
