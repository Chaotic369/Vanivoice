package com.vani.app.executor

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sqrt

/**
 * F21: measured pinch (pure Kotlin, no Android).
 *
 * The old pinch was open loop: it sent two fingers and only checked that "something changed".
 * Here the pinch has a specification (direction and, optionally, how much bigger or smaller the content should end up),
 * a measured result (how much the content really scaled) and a retry limit (one corrected gesture, never more).
 *
 *  - [fit]: the two fingers sit opposite each other around the centre, always the same distance from it, and inside the screen margins.
 *  - [treeItems] / [ocrItems] / [measure]: the scale is read back from known elements (labelled nodes, or OCR text on screens without a tree),
 *    from how much each one grew and from how far apart pairs of them moved. Ticking, duplicate, off-screen and viewport-sized nodes are ignored.
 *  - [judge]: one verdict from the measured scale.
 *  - [correction]: the second gesture, sized from what the first one really achieved.
 */
object PinchMeasure {
    /** Fingers sit on a diagonal: offset (r * DIAG, r * DIAG) from the centre. */
    const val DIAG = 0.70710678
    /** Fingers stay this far (fraction of the shorter side) from every screen edge, outside the system gesture strips. */
    const val MARGIN_FRAC = 0.06
    /** Smallest finger radius (fraction of the shorter side, never below 40 px); below it many apps do not see a pinch at all. */
    const val MIN_RADIUS_FRAC = 0.04
    const val MIN_RADIUS_PX = 40.0
    /** Largest finger ratio (end radius over start radius) used in one gesture. */
    const val MAX_FINGER_RATIO = 8.0
    /** Smallest finger ratio worth sending. */
    const val MIN_FINGER_RATIO = 1.15

    /** |ln(scale)| below this means nothing zoomed (about 4%). */
    const val NO_EFFECT_LN = 0.04
    /** Without a requested scale, a zoom must change the size by at least this much (ln 1.15) to count. */
    const val MIN_EFFECT_LN = 0.14
    /** With a requested scale, the result is right when it is within this of the request (ln, about +-16%). */
    const val TOLERANCE_LN = 0.15
    /** The scale a corrected retry aims for when no scale was requested. */
    const val DEFAULT_SCALE = 1.6

    /** Smallest side (px) of an element used to read the scale. */
    const val MIN_SIDE = 16
    /** Elements covering more than this share of the screen are viewports, not content. */
    const val MAX_AREA_SHARE = 0.5
    /** Pairs of elements closer than this (px) give a poor distance reading. */
    const val MIN_PAIR_PX = 80.0
    /** How many elements near the pinch centre are used as anchors. */
    const val NEAR_N = 10

    // ---------------------------------------------------------------- the request

    /** [target] is how much the content should scale: above 1 for zoom in, below 1 for zoom out, null = "visibly, in that direction". */
    data class Spec(val zoomIn: Boolean, val target: Double?, val spanFrac: Double) {
        companion object {
            fun of(zoomIn: Boolean, scale: Float?, amount: Float?): Spec {
                val s = scale?.toDouble()?.takeIf { it.isFinite() && it > 0.0 }
                val mag = s?.let { (if (it < 1.0) 1.0 / it else it).coerceIn(MIN_FINGER_RATIO, MAX_FINGER_RATIO) }
                val span = (amount ?: 0.7f).toDouble().coerceIn(0.15, 0.9)   // a real pinch spans most of the screen
                return Spec(zoomIn, mag?.let { if (zoomIn) it else 1.0 / it }, span)
            }
        }
    }

    /** Finger radii (px from the centre, per finger): start and end of the gesture. In: r0 < r1. Out: r0 > r1. */
    data class Gesture(val zoomIn: Boolean, val r0: Double, val r1: Double) {
        /** Signed ln of the finger ratio: positive = fingers move apart. */
        val fingerLn: Double get() = ln(r1 / r0)
        val far: Double get() = max(r0, r1)
    }

    /** The first gesture. With a requested scale the fingers move by that ratio; without one the old default (near = 8% of the span) is kept. */
    fun first(spec: Spec, w: Int, h: Int): Gesture {
        val side = min(w, h).toDouble()
        val span = side * spec.spanFrac
        val far = span / 2.0
        val near = if (spec.target != null) far / max(spec.target, 1.0 / spec.target) else max(span * 0.08, minRadius(w, h))
        return if (spec.zoomIn) Gesture(true, near, far) else Gesture(false, far, near)
    }

    // ---------------------------------------------------------------- finger geometry

    /** Where the fingers go: both [r0] -> [r1] px from ([cx], [cy]). [shiftPx]: how far the centre had to move to keep them on screen. */
    data class Fingers(val cx: Int, val cy: Int, val r0: Int, val r1: Int, val shiftPx: Int, val shrunk: Boolean, val ratioLimited: Boolean) {
        fun startA() = (cx - r0 * DIAG).toFloat() to (cy + r0 * DIAG).toFloat()
        fun endA() = (cx - r1 * DIAG).toFloat() to (cy + r1 * DIAG).toFloat()
        fun startB() = (cx + r0 * DIAG).toFloat() to (cy - r0 * DIAG).toFloat()
        fun endB() = (cx + r1 * DIAG).toFloat() to (cy - r1 * DIAG).toFloat()
    }

    fun margin(w: Int, h: Int) = max(8.0, min(w, h) * MARGIN_FRAC)
    fun minRadius(w: Int, h: Int) = max(MIN_RADIUS_PX, min(w, h) * MIN_RADIUS_FRAC)

    /**
     * Two fingers exactly opposite each other and exactly as far from the centre as each other, at every moment, inside the margins.
     * The old code clamped each finger on its own, so a pinch near an edge came out lopsided and its centre drifted.
     * Order of preference: keep the centre on the target and shrink both radii by the same factor; if that would take the smaller
     * radius under the minimum, keep the radii and move the centre inwards; if even that cannot fit, shrink the finger ratio.
     */
    fun fit(cx: Int, cy: Int, r0: Double, r1: Double, w: Int, h: Int): Fingers {
        val m = margin(w, h); val minR = minRadius(w, h)
        val startIsHi = r0 >= r1
        var hi = max(r0, r1); var lo = min(r0, r1)
        val f0 = hi / max(lo, 1e-6)
        var ratioLimited = false; var shrunk = false
        // keep the ratio when the small radius is raised to the minimum
        if (lo < minR) { lo = minR; hi = max(hi, lo * f0) }
        // the biggest radius that fits with the centre in the middle of the screen
        val centreMax = (min(w, h) / 2.0 - m) / DIAG
        if (hi > centreMax) {
            val s = centreMax / hi
            hi = centreMax; lo *= s
            if (lo < minR) { lo = min(minR, hi); ratioLimited = true }
        }
        fun allowedAt(x: Int, y: Int) = min(min(x - m, w - m - x), min(y - m, h - m - y)) / DIAG
        var x = cx; var y = cy; var shift = 0
        val allowed = allowedAt(cx, cy)
        if (hi > allowed) {
            val s = allowed / hi
            if (allowed > 0 && lo * s >= minR) { hi = allowed; lo *= s; shrunk = true }
            else {
                x = cx.coerceIn((m + hi * DIAG).toInt(), (w - m - hi * DIAG).toInt())
                y = cy.coerceIn((m + hi * DIAG).toInt(), (h - m - hi * DIAG).toInt())
                shift = hypot((x - cx).toDouble(), (y - cy).toDouble()).toInt()
            }
        }
        val a = hi.toInt(); val b = lo.toInt()
        return if (startIsHi) Fingers(x, y, a, b, shift, shrunk, ratioLimited) else Fingers(x, y, b, a, shift, shrunk, ratioLimited)
    }

    // ---------------------------------------------------------------- reading the scale back

    /** A known element: [key] says which one it is, ([cx], [cy]) its centre, [w] x [h] its size (0 x 0 when only its position is known, as with OCR). */
    data class Item(val key: String, val cx: Double, val cy: Double, val w: Double, val h: Double)

    /** [scale] is the median change in size, [n] how many readings agreed on it. */
    data class Reading(val scale: Double, val n: Int, val sizes: Int, val distances: Int) {
        val describe: String get() = when {
            sizes > 0 && distances > 0 -> "$sizes element sizes and $distances distances"
            sizes > 0 -> "the size of $sizes elements"
            else -> "$distances distances between elements"
        }
    }

    private fun keyOf(n: UiNode): String {
        val id = n.viewId?.trim().orEmpty(); val t = n.text?.trim().orEmpty().take(60); val d = n.contentDesc?.trim().orEmpty().take(60)
        if (id.isEmpty() && t.isEmpty() && d.isEmpty()) return ""
        return "$id|$t|$d|${n.className?.substringAfterLast('.').orEmpty()}"
    }

    /**
     * Elements that can serve as anchors, nearest to ([cx], [cy]) first, at most [limit].
     * Left out: hidden, ticking, password, scrolling viewports, elements with no label or id, elements whose label or id is shared
     * with another one, elements partly off screen, tiny elements and elements as big as half the screen.
     */
    fun treeItems(root: UiNode, w: Int, h: Int, cx: Int, cy: Int, limit: Int = NEAR_N): List<Item> {
        val all = root.walk().toList()
        val counts = HashMap<String, Int>()
        for (n in all) keyOf(n).takeIf { it.isNotEmpty() }?.let { counts[it] = (counts[it] ?: 0) + 1 }
        val screenArea = w.toLong() * h
        return all.asSequence().filter { n ->
            val b = n.bounds; val k = keyOf(n)
            k.isNotEmpty() && counts[k] == 1 && n.visible && !n.password && !n.scrollable && !n.isVolatile() &&
                b.l >= 0 && b.t >= 0 && b.r <= w && b.b <= h &&
                (b.r - b.l) >= MIN_SIDE && (b.b - b.t) >= MIN_SIDE && b.area <= screenArea * MAX_AREA_SHARE
        }.map { n -> Item(keyOf(n), n.bounds.cx.toDouble(), n.bounds.cy.toDouble(), (n.bounds.r - n.bounds.l).toDouble(), (n.bounds.b - n.bounds.t).toDouble()) }
            .sortedBy { hypot(it.cx - cx, it.cy - cy) }.take(limit).toList()
    }

    /** Anchors for screens that have no usable tree: OCR text lines (position only). Needs letters or digits, 3+ characters, unique, not in the status bar. */
    fun ocrItems(lines: List<OcrLine>, w: Int, h: Int, cx: Int, cy: Int, limit: Int = NEAR_N): List<Item> {
        val seen = HashMap<String, Int>()
        val norm = lines.map { it to it.text.trim().lowercase().replace(Regex("\\s+"), " ") }
        for ((_, k) in norm) seen[k] = (seen[k] ?: 0) + 1
        return norm.asSequence().filter { (l, k) ->
            k.length >= 3 && k.any { it.isLetter() } && seen[k] == 1 && l.cy > h * 0.05 && l.cy < h * 0.97 && l.cx in 0..w
        }.map { (l, k) -> Item(k, l.cx.toDouble(), l.cy.toDouble(), 0.0, 0.0) }
            .sortedBy { hypot(it.cx - cx, it.cy - cy) }.take(limit).toList()
    }

    /** The [n] items nearest to a point. */
    fun nearest(items: List<Item>, cx: Int, cy: Int, n: Int = NEAR_N) = items.sortedBy { hypot(it.cx - cx, it.cy - cy) }.take(n)

    private fun median(v: List<Double>): Double { val s = v.sorted(); val m = s.size / 2; return if (s.size % 2 == 1) s[m] else (s[m - 1] + s[m]) / 2 }

    /**
     * How much the content scaled between two looks at the screen, or null when it cannot be told.
     * Two kinds of reading, taken only from elements seen in both looks: the change in size of each element (width and height must agree,
     * otherwise the text re-flowed and that element is skipped) and the change in distance between pairs of elements (independent of where the zoom is centred).
     * At least two readings must agree within about 22% of their median, and they must be at least 60% of all readings.
     */
    fun measure(before: List<Item>, after: List<Item>): Reading? {
        val now = after.associateBy { it.key }
        val both = before.mapNotNull { b -> now[b.key]?.let { b to it } }
        if (both.isEmpty()) return null
        val sizes = ArrayList<Double>(); val dists = ArrayList<Double>()
        for ((b, a) in both) if (b.w > 0 && b.h > 0 && a.w > 0 && a.h > 0) {
            val wr = a.w / b.w; val hr = a.h / b.h
            if (abs(ln(wr / hr)) <= 0.25) sizes += sqrt(wr * hr)
        }
        val pool = both.take(8)
        for (i in pool.indices) for (j in i + 1 until pool.size) {
            val d0 = hypot(pool[i].first.cx - pool[j].first.cx, pool[i].first.cy - pool[j].first.cy)
            if (d0 < MIN_PAIR_PX) continue
            val d1 = hypot(pool[i].second.cx - pool[j].second.cx, pool[i].second.cy - pool[j].second.cy)
            if (d1 > 0) dists += d1 / d0
        }
        val all = sizes + dists
        if (all.size < 2) return null
        val med = median(all)
        val agreeing = all.filter { abs(ln(it / med)) <= 0.2 }
        if (agreeing.size < 2 || agreeing.size < 0.6 * all.size) return null
        val scale = median(agreeing)
        return Reading(scale, agreeing.size, sizes.count { abs(ln(it / med)) <= 0.2 }, dists.count { abs(ln(it / med)) <= 0.2 })
    }

    // ---------------------------------------------------------------- the verdict and the correction

    enum class Verdict { REACHED, SHORT, OVERSHOT, NO_EFFECT, WRONG_WAY, UNMEASURED }

    /** [scale] is the total measured change so far (null = could not be measured). */
    fun judge(spec: Spec, scale: Double?): Verdict {
        if (scale == null || !scale.isFinite() || scale <= 0.0) return Verdict.UNMEASURED
        val l = ln(scale)
        val eff = if (spec.zoomIn) l else -l
        if (abs(l) < NO_EFFECT_LN) return Verdict.NO_EFFECT
        if (eff < 0) return Verdict.WRONG_WAY
        val t = spec.target ?: return if (eff >= MIN_EFFECT_LN) Verdict.REACHED else Verdict.SHORT
        val err = l - ln(t)
        return when {
            abs(err) <= TOLERANCE_LN -> Verdict.REACHED
            (spec.zoomIn && err < 0) || (!spec.zoomIn && err > 0) -> Verdict.SHORT
            else -> Verdict.OVERSHOT
        }
    }

    /**
     * The one corrected gesture, sized from what the first one really did ([measured] is its own scale, not the total).
     * The app's response is modelled as ln(scale) = gain * ln(finger ratio); the gain is read from the first try (kept between 0.25 and 1.5),
     * and 0.4 is used when the first try did nothing or went the wrong way. When the first try did (almost) nothing the fingers also start 50% wider.
     * Null when the total is already close enough, or when there is nothing to correct.
     */
    fun correction(spec: Spec, first: Gesture, measured: Double, total: Double): Gesture? {
        if (!measured.isFinite() || measured <= 0.0 || !total.isFinite() || total <= 0.0) return null
        val goal = ln(spec.target ?: if (spec.zoomIn) DEFAULT_SCALE else 1.0 / DEFAULT_SCALE)
        val remaining = goal - ln(total)
        if (abs(remaining) < TOLERANCE_LN) return null
        val ml = ln(measured)
        val moved = abs(ml) >= NO_EFFECT_LN && sign(ml) == sign(first.fingerLn)
        val gain = if (moved) (ml / first.fingerLn).coerceIn(0.25, 1.5) else 0.4
        var want = (remaining / gain).coerceIn(-ln(MAX_FINGER_RATIO), ln(MAX_FINGER_RATIO))
        if (abs(want) < ln(MIN_FINGER_RATIO)) want = sign(want).let { if (it == 0.0) 1.0 else it } * ln(MIN_FINGER_RATIO)
        val ratio = exp(abs(want))
        val far = if (moved) first.far else first.far * 1.5
        val near = far / ratio
        return if (want > 0) Gesture(true, near, far) else Gesture(false, far, near)
    }

    /** "x1.8" style text for a scale. */
    fun fmt(scale: Double): String = "x" + String.format(java.util.Locale.US, "%.2f", scale).trimEnd('0').trimEnd('.')
}
