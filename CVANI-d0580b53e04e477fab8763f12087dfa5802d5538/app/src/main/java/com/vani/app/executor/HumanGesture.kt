package com.vani.app.executor

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Human-like finger paths (pure Kotlin, no Android, unit tested on a JVM).
 *
 * A straight line at constant speed is what a robot does. A thumb and finger start slowly, speed up in the middle, slow down
 * at the end, bow a little, and take longer the further they travel. Android only moves a stroke at constant speed, so the
 * speed profile is built from a few chained slices (continued strokes): equal time per slice, unequal distance per slice.
 *
 * Every slice of every finger starts exactly where the previous slice ended (Android requires that for continued strokes),
 * the first point is the exact start and the last point is the exact end.
 */
object HumanGesture {
    /** One slice of the gesture: [ms] long, one polyline per finger (the same number of points for every finger). */
    class Frame(val ms: Long, val fingers: List<List<Pair<Float, Float>>>)

    /**
     * Equal-time slices per gesture. Every slice is a separate dispatch, and between two dispatches the finger stands still for
     * 20..300 ms (the next one waits for the previous one to report back): a dead stop in the middle of a pinch or a flick.
     * So a quick gesture is ONE stroke at full speed, and even a long one has at most [SLICES] slices.
     */
    const val SLICES = 3
    /** Gestures up to this long are one unbroken stroke per finger. */
    const val ONE_STROKE_MAX_MS = 260L
    fun sliceCount(totalMs: Long) = if (totalMs <= ONE_STROKE_MAX_MS) 1 else SLICES
    /** Points per slice and finger (start, middle, end) so the arc survives inside a slice. */
    private const val PTS = 3

    /** Slow start, fast middle, slow end. */
    fun ease(t: Double): Double { val x = t.coerceIn(0.0, 1.0); return x * x * x * (x * (x * 6 - 15) + 10) }

    /**
     * Time a quick, confident pinch takes: about 140 ms for a short travel, 520 ms at most. Never slower than asked; only an explicit
     * slow request (over 900 ms) is kept as it is. [travelPx] is the distance one finger moves.
     */
    fun pinchDurationMs(travelPx: Double, requestedMs: Long): Long =
        if (requestedMs > 900L) requestedMs else min(requestedMs.coerceAtLeast(120L), (110 + 0.45 * travelPx).toLong().coerceIn(140, 520))

    /** Same for a drag: about 120 ms + 0.3 ms per pixel (500 px = 270 ms), 600 ms at most; explicit slow requests (over 900 ms) are kept. */
    fun dragDurationMs(travelPx: Double, requestedMs: Long): Long =
        if (requestedMs > 900L) requestedMs else min(requestedMs.coerceAtLeast(120L), (120 + 0.3 * travelPx).toLong().coerceIn(120, 600))

    /** A swipe / flick over [distancePx]: 70 ms + 0.2 ms per pixel, so 600 px takes 190 ms (about 3000 px/s), which is what makes a list or a card fly. */
    fun flickMs(distancePx: Double): Long = (70 + 0.2 * distancePx).toLong().coerceIn(70, 260)

    /**
     * Two fingers opposite each other around ([cx], [cy]) on the diagonal, radius [r0] -> [r1] (r1 > r0 zooms in),
     * eased in time, bowing in opposite directions by a few pixels in the middle (zero at both ends).
     */
    fun pinch(cx: Int, cy: Int, r0: Int, r1: Int, totalMs: Long): List<Frame> {
        val d = PinchMeasure.DIAG
        val travel = abs(r1 - r0).toDouble()
        val bow = min(6.0, travel * 0.02)
        fun at(p: Double): List<Pair<Float, Float>> {
            val r = r0 + (r1 - r0) * p
            val off = bow * sin(Math.PI * p)
            // axis A: (-d, +d); its perpendicular is (+d, +d). A bows one way, B the other: a tiny turn, back to level at the ends.
            val a = (cx - r * d + off * d).toFloat() to (cy + r * d + off * d).toFloat()
            val b = (cx + r * d - off * d).toFloat() to (cy - r * d - off * d).toFloat()
            return listOf(a, b)
        }
        return slices(::at, 2, totalMs)
    }

    /** A drag through [pts] (first = start, last = end, waypoints kept exactly), eased along its length; a lone 2-point drag also bows a little. */
    fun drag(pts: List<Pair<Float, Float>>, totalMs: Long): List<Frame> {
        require(pts.size >= 2)
        val lens = FloatArray(pts.size - 1) { hypot(pts[it + 1].first - pts[it].first, pts[it + 1].second - pts[it].second) }
        val total = lens.sum()
        if (total <= 0f) return listOf(Frame(totalMs, listOf(listOf(pts.first(), pts.first()))))
        val bowAmp = if (pts.size == 2) min(14.0, total * 0.03) else 0.0
        val dx = (pts.last().first - pts.first().first) / total; val dy = (pts.last().second - pts.first().second) / total
        val sign = if (((pts.first().first.toInt() * 31 + pts.first().second.toInt()) and 1) == 0) 1.0 else -1.0   // same drag, same bow
        fun at(p: Double): List<Pair<Float, Float>> {
            var s = (p * total).toFloat()
            var i = 0
            while (i < lens.size - 1 && s > lens[i]) { s -= lens[i]; i++ }
            val f = if (lens[i] <= 0f) 0f else (s / lens[i]).coerceIn(0f, 1f)
            var x = pts[i].first + (pts[i + 1].first - pts[i].first) * f
            var y = pts[i].second + (pts[i + 1].second - pts[i].second) * f
            if (bowAmp > 0.0) { val off = (sign * bowAmp * sin(Math.PI * p)).toFloat(); x += -dy * off; y += dx * off }
            return listOf(x to y)
        }
        return slices(::at, 1, totalMs)
    }

    private fun slices(at: (Double) -> List<Pair<Float, Float>>, fingers: Int, totalMs: Long): List<Frame> {
        val n = sliceCount(totalMs)
        val each = max(1L, totalMs / n)
        return (0 until n).map { k ->
            val p0 = ease(k.toDouble() / n); val p1 = ease((k + 1).toDouble() / n)
            val marks = (0 until PTS).map { j -> p0 + (p1 - p0) * j / (PTS - 1) }
            val samples = marks.mapIndexed { j, p -> at(if (k == 0 && j == 0) 0.0 else if (k == n - 1 && j == PTS - 1) 1.0 else p) }
            val ms = if (k == n - 1) max(1L, totalMs - each * (n - 1)) else each
            Frame(ms, List(fingers) { f -> samples.map { it[f] } })
        }
    }

    fun polylineLength(pts: List<Pair<Float, Float>>): Float =
        (0 until pts.size - 1).sumOf { hypot(pts[it + 1].first - pts[it].first, pts[it + 1].second - pts[it].second).toDouble() }.toFloat()
}


/**
 * Human-like taps. A finger never lands on the exact centre every time, never presses for exactly the same number of
 * milliseconds, and the two taps of a double tap are not exactly [gap] apart or on exactly the same pixel.
 * Every value comes from a seed, so the same seed gives the same touch (testable); the phone passes a fresh seed each time.
 * The offsets are tiny (a few pixels), so a tap never leaves the element it was aimed at.
 */
object HumanTap {
    /** Largest sideways miss of a tap, in pixels. */
    const val MAX_MISS_PX = 4f

    private fun rnd(seed: Long) = java.util.Random(seed * 0x9E3779B97F4A7C15uL.toLong() + 0x1234567L)
    /** Bell-shaped value in -1..1 (most values near 0), from the sum of three uniform draws. */
    private fun bell(r: java.util.Random) = ((r.nextDouble() + r.nextDouble() + r.nextDouble()) / 1.5 - 1.0).coerceIn(-1.0, 1.0)

    /** Where the finger really lands when aiming at ([x], [y]): within [maxPx] of it, most often close. */
    fun landing(x: Float, y: Float, seed: Long, maxPx: Float = MAX_MISS_PX): Pair<Float, Float> {
        val r = rnd(seed)
        return (x + (bell(r) * maxPx).toFloat()) to (y + (bell(r) * maxPx).toFloat())
    }

    /** How long a normal tap touches the glass: 55..115 ms, most around 80. */
    fun tapMs(seed: Long): Long = (85 + bell(rnd(seed xor 0x51)) * 30).toLong()

    /** A long press lasts as long as asked and a little longer (0..90 ms), like a thumb that does not count milliseconds. */
    fun longMs(requested: Long, seed: Long): Long = requested + (rnd(seed xor 0x77).nextDouble() * 90).toLong()

    /** Pause between the two taps of a double tap: 70..130 ms. */
    fun doubleGapMs(seed: Long): Long = (100 + bell(rnd(seed xor 0x33)) * 30).toLong()

    /** A fresh seed for the next touch. */
    fun freshSeed(): Long = System.nanoTime() xor (Thread.currentThread().hashCode().toLong() shl 32)
}
