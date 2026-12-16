package com.vani.app.executor

import com.vani.app.data.Target

/**
 * F10: how a tap is made, where it lands, and a last check that the right thing is under the finger.
 *  - [method]: on a native app a clickable node is clicked with its own action; on web pages and for position targets a finger tap is used.
 *  - [aim]: the point is the centre of the part of the element that is really visible (on screen, above the keyboard,
 *    inside the clickable box it sits in), not the centre of a label that may be half hidden.
 *  - [hitTest]: right before the tap, the screen is looked at again. If something else lies on top of that point
 *    (a dialog, a banner, an element that moved), nothing is tapped.
 * Pure Kotlin, no Android classes.
 */
object TapPlan {
    enum class Method { NODE_CLICK, COORDINATE }

    private fun norm(s: String?) = Guards.norm(s)

    private fun inside(n: UiNode, x: Int, y: Int) = n.bounds.l <= x && x <= n.bounds.r && n.bounds.t <= y && y <= n.bounds.b

    /** Own click action only for a native, enabled node that is itself clickable (an ancestor's click often lands on the wrong thing). */
    fun method(isWebUi: Boolean, m: Match): Method {
        val n = m.node ?: return Method.COORDINATE
        if (isWebUi || m.how == "position") return Method.COORDINATE
        if (!n.clickable || !n.enabled || !n.visible) return Method.COORDINATE
        if (n.bounds.r <= n.bounds.l || n.bounds.b <= n.bounds.t) return Method.COORDINATE
        return Method.NODE_CLICK
    }

    /** Where to tap: the centre of the visible, clickable part of the matched element. */
    fun aim(root: UiNode?, m: Match, size: Pair<Int, Int>, kbTop: Int): Pair<Int, Int> {
        val (w, h) = size
        var x = m.x; var y = m.y
        val n = m.node
        if (n != null && m.how != "position" && n.bounds.r > n.bounds.l && n.bounds.b > n.bounds.t) {
            var l = n.bounds.l; var t = n.bounds.t; var r = n.bounds.r; var b = n.bounds.b
            // A label inside a bigger clickable box: only the part of the label that lies inside the box can be pressed.
            if (!n.clickable && !n.longClickable && n.checked == null && root != null) {
                val outer = root.walk().filter {
                    it.visible && (it.clickable || it.longClickable || it.checked != null) &&
                        inside(it, n.bounds.cx, n.bounds.cy) &&
                        it.bounds.area <= w.toLong() * h * 6 / 10
                }.minByOrNull { it.bounds.area }
                if (outer != null) {
                    l = maxOf(l, outer.bounds.l); t = maxOf(t, outer.bounds.t); r = minOf(r, outer.bounds.r); b = minOf(b, outer.bounds.b)
                }
            }
            val vl = l.coerceIn(0, w); val vt = t.coerceIn(0, h); val vr = r.coerceIn(0, w)
            val vb = (if (kbTop in 1 until h) minOf(b, kbTop) else b).coerceIn(0, h)
            if (vr > vl && vb > vt) { x = (vl + vr) / 2; y = (vt + vb) / 2 }
        }
        // A position tap (coordinates from a picture) that lands on nothing pressable but just beside a button / link is moved onto that element.
        if (root != null && m.how == "position") snapNear(root, x, y, w, h, kbTop)?.let { x = it.first; y = it.second }
        return x.coerceIn(1, (w - 2).coerceAtLeast(1)) to y.coerceIn(1, (h - 2).coerceAtLeast(1))
    }

    /** Centre of the closest pressable element within ~6% of the screen's short side, only when nothing pressable already lies under (x, y). Null: keep the point. */
    internal fun snapNear(root: UiNode, x: Int, y: Int, w: Int, h: Int, kbTop: Int): Pair<Int, Int>? {
        val maxArea = w.toLong() * h * 6 / 10
        val press = root.walk().filter {
            it.visible && it.enabled && (it.clickable || it.longClickable || it.checked != null) &&
                it.bounds.r > it.bounds.l && it.bounds.b > it.bounds.t && it.bounds.area <= maxArea
        }.toList()
        if (press.isEmpty() || press.any { inside(it, x, y) }) return null
        val reach = minOf(w, h) * 6 / 100
        var best: UiNode? = null; var bestD = Long.MAX_VALUE
        for (c in press) {
            val dx = maxOf(c.bounds.l - x, 0, x - c.bounds.r).toLong(); val dy = maxOf(c.bounds.t - y, 0, y - c.bounds.b).toLong()
            val d = dx * dx + dy * dy
            if (d < bestD) { bestD = d; best = c }
        }
        val b = best ?: return null
        if (bestD > reach.toLong() * reach) return null
        val cy = (if (kbTop in 1 until h) minOf(b.bounds.b, kbTop) else b.bounds.b).let { (b.bounds.t + it) / 2 }
        return b.bounds.cx to cy
    }

    private fun sameThing(n: UiNode, names: List<String>, id: String?): Boolean {
        if (id != null && n.viewId == id) return true
        val a = norm(n.text); val b = norm(n.contentDesc)
        return names.any { q -> listOf(a, b).any { s -> s.isNotEmpty() && (s == q || s.contains(q) || (s.length >= 2 && q.contains(s))) } }
    }

    /**
     * Null when the tap may go ahead. Otherwise a FAILED message: something other than the target is on top at (x, y).
     * Judged only for targets found by label or id on this very screen read; position targets and unlabelled elements cannot be judged here.
     */
    fun hitTest(root: UiNode?, t: Target?, m: Match, x: Int, y: Int, size: Pair<Int, Int>): String? {
        if (root == null || t == null || m.how == "position") return null
        val target = m.node ?: return null
        val names = listOf(t.text, t.contentDesc).map { norm(it) }.filter { it.isNotEmpty() }
            .flatMap { it.split(" · ") }.map { it.trim() }.filter { it.length >= 2 }
        val id = t.viewId?.takeIf { it.isNotBlank() }
        if (names.isEmpty() && id == null) return null
        val (w, h) = size
        // Drawn last = on top. Big backgrounds do not count.
        // With several windows, only the topmost one holding the point can cover it (they are listed topmost first).
        val layer = (root as? WindowStack)?.children?.firstOrNull { inside(it, x, y) } ?: root
        val top = layer.walk().filter {
            it.visible && it.bounds.r > it.bounds.l && it.bounds.b > it.bounds.t && inside(it, x, y) &&
                it.bounds.area <= w.toLong() * h * 6 / 10 &&
                (it.clickable || it.longClickable || it.checked != null || it.editable || norm(it.text).isNotEmpty() || norm(it.contentDesc).isNotEmpty())
        }.lastOrNull() ?: return null
        if (sameThing(top, names, id)) return null
        // Something small that is part of the target (an icon or a badge inside it) is the target.
        val tb = target.bounds
        if (top.bounds.l >= tb.l && top.bounds.t >= tb.t && top.bounds.r <= tb.r && top.bounds.b <= tb.b && top.bounds.area * 10 < tb.area * 9) return null
        if (!inside(target, x, y)) {
            return "FAILED: \"${names.firstOrNull() ?: id}\" is no longer where it was found, and ${Guards.labelOf(top)} is at that point. Nothing was tapped. Read the screen again."
        }
        return "FAILED: ${Guards.labelOf(top)} lies on top of \"${names.firstOrNull() ?: id}\" at the point to tap. Nothing was tapped. Close it or read the screen again."
    }
}
