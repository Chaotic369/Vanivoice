package com.vani.app.executor

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/** Part of one unbroken stroke, drawn at a constant speed over [ms]. It starts where the previous part ended. */
data class StrokeRun(val points: List<Pair<Int, Int>>, val ms: Long)

/**
 * F22: turns a shape into one smooth stroke. Circles are sampled finely, closed shapes run a little past their start,
 * the finger moves at a constant speed and slows down around sharp corners. Pure Kotlin, unit tested on a JVM.
 */
object ShapePaths {
    /** Pixels per millisecond along straight parts and curves. */
    private const val SPEED = 1.0
    /** Around a sharp corner the finger moves this many times slower, for [CORNER] pixels on each side. */
    private const val SLOW = 3
    private const val CORNER = 24.0
    private const val SHARP = 30.0
    /** Share of the outline that a closed shape repeats past its start. */
    private const val OVERLAP = 0.025

    private fun d(a: Pair<Int, Int>, b: Pair<Int, Int>) = hypot((b.first - a.first).toDouble(), (b.second - a.second).toDouble())
    private fun between(a: Pair<Int, Int>, b: Pair<Int, Int>, k: Double) =
        (a.first + (b.first - a.first) * k).roundToInt() to (a.second + (b.second - a.second) * k).roundToInt()

    /**
     * "circle:cx,cy,r" (r as a share of the screen width), "rect:left,top,right,bottom", "triangle:x1,y1;x2,y2;x3,y3",
     * "star:cx,cy,r[,tips]", "line:x1,y1;x2,y2", or "x,y;x,y;..." (also "polyline:..."). Fractions of the screen.
     */
    fun parse(spec: String, screen: Pair<Int, Int>): List<Pair<Int, Int>> {
        val (w, h) = screen
        val kind = if (':' in spec) spec.substringBefore(':').trim().lowercase() else "polyline"
        val body = spec.substringAfter(':')
        fun numbers(vararg counts: Int): List<Double> {
            val v = body.split(',', ';').map { requireNotNull(it.trim().toDoubleOrNull()) { "bad number in \"$spec\"" } }
            require(v.size in counts) { "$kind needs ${counts.joinToString(" or ")} numbers" }
            return v
        }
        fun px(x: Double, y: Double): Pair<Int, Int> {
            require(x in 0.0..1.0 && y in 0.0..1.0) { "\"$spec\" goes outside the screen: use 0 to 1" }
            return (x * w).roundToInt() to (y * h).roundToInt()
        }
        fun around(cx: Double, cy: Double, radius: Double, angle: Double) =
            px((cx * w + radius * cos(angle)) / w, (cy * h + radius * sin(angle)) / h)
        fun pairs() = body.split(';').filter { it.isNotBlank() }.map { seg ->
            val p = seg.split(',').map { it.trim().toDoubleOrNull() }
            val x = p.getOrNull(0); val y = p.getOrNull(1)
            require(p.size == 2 && x != null && y != null) { "bad point \"${seg.trim()}\"" }
            px(x, y)
        }
        val points = when (kind) {
            "circle" -> {
                val (cx, cy, r) = numbers(3)
                require(r > 0) { "the radius must be above 0" }
                val n = (2 * PI * r * w / 10).roundToInt().coerceIn(64, 128)
                (0..n).map { around(cx, cy, r * w, 2 * PI * it / n - PI / 2) }
            }
            "rect", "rectangle" -> {
                val (l, t, r, b) = numbers(4)
                require(l < r && t < b) { "rect is left,top,right,bottom" }
                listOf(px(l, t), px(r, t), px(r, b), px(l, b), px(l, t))
            }
            "triangle" -> pairs().let { require(it.size == 3) { "triangle needs 3 points" }; it + it.first() }
            "star" -> {
                val v = numbers(3, 4)
                val tips = v.getOrElse(3) { 5.0 }.toInt()
                require(v[2] > 0 && tips in 3..12) { "star is cx,cy,r[,tips 3 to 12]" }
                (0..tips * 2).map { around(v[0], v[1], v[2] * w * (if (it % 2 == 0) 1.0 else 0.4), PI * it / tips - PI / 2) }
            }
            "line" -> pairs().also { require(it.size == 2) { "line needs 2 points" } }
            "polyline" -> pairs()
            else -> throw IllegalArgumentException("unknown shape \"$kind\"")
        }
        require(points.size >= 2) { "each shape needs at least 2 points" }
        return overlapped(points)
    }

    /** A closed outline continues [OVERLAP] of its length past the start, so no gap is left where it closes. */
    private fun overlapped(points: List<Pair<Int, Int>>): List<Pair<Int, Int>> {
        if (points.size < 4 || points.first() != points.last()) return points
        var left = points.zipWithNext().sumOf { (a, b) -> d(a, b) } * OVERLAP
        val extra = ArrayList<Pair<Int, Int>>()
        for ((a, b) in points.zipWithNext()) {
            val len = d(a, b)
            if (len == 0.0) continue
            if (len >= left) { extra.add(between(a, b, left / len)); break }
            extra.add(b); left -= len
        }
        return points + extra
    }

    private fun turn(a: Pair<Int, Int>, b: Pair<Int, Int>, c: Pair<Int, Int>): Double {
        val len = d(a, b) * d(b, c)
        if (len == 0.0) return 0.0
        val dot = (b.first - a.first).toDouble() * (c.first - b.first) + (b.second - a.second).toDouble() * (c.second - b.second)
        return acos((dot / len).coerceIn(-1.0, 1.0)) * 180 / PI
    }

    /** Splits a stroke into fast parts and slow parts around its sharp corners. */
    fun runs(path: List<Pair<Int, Int>>): List<StrokeRun> {
        val points = path.filterIndexed { i, p -> i == 0 || p != path[i - 1] }
        val sharp = BooleanArray(points.size) { it > 0 && it < points.lastIndex && turn(points[it - 1], points[it], points[it + 1]) > SHARP }
        val runs = ArrayList<StrokeRun>()
        val current = ArrayList<Pair<Int, Int>>()
        var slow = false
        fun close() {
            if (current.size < 2) return
            val len = current.zipWithNext().sumOf { (a, b) -> d(a, b) }
            runs.add(StrokeRun(current.toList(), (len / SPEED * (if (slow) SLOW else 1)).toLong().coerceAtLeast(30)))
        }
        fun add(to: Pair<Int, Int>, isSlow: Boolean) {
            if (current.last() == to) return
            if (isSlow != slow) {
                close()
                val from = current.last(); current.clear(); current.add(from)
                slow = isSlow
            }
            current.add(to)
        }
        current.add(points.first())
        for (i in 0 until points.lastIndex) {
            val a = points[i]; val b = points[i + 1]
            val len = d(a, b)
            val head = if (sharp[i]) minOf(CORNER, len / 2) else 0.0
            val tail = if (sharp[i + 1]) minOf(CORNER, len / 2) else 0.0
            if (head > 0) add(between(a, b, head / len), true)
            if (len - head - tail > 0.5) add(between(a, b, 1 - tail / len), false)
            if (tail > 0) add(b, true)
        }
        close()
        return runs
    }
}
