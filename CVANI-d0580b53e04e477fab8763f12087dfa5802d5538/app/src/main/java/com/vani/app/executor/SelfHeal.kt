package com.vani.app.executor

import com.vani.app.data.Step
import com.vani.app.data.StepType
import com.vani.app.data.Target

/**
 * When a saved step cannot find its button (renamed, moved to another label), look among the elements Vani has already
 * seen in that app for the same one: same view id, or the same words. If it is on screen now, use it, finish the step,
 * and let [onHealed] save the new target so the next run is fast again. Never guesses between loose matches.
 */
object SelfHeal {
    const val SAME_ID = 100
    const val SAME_WORDS = 90
    const val CLOSE_WORDS = 60

    /** Known elements of an app (set by VaniApp). */
    @Volatile var known: (String) -> List<Target> = { emptyList() }
    /** Told when a step was repaired: app, old target, new target (set by VaniApp, which saves it into the task). */
    @Volatile var onHealed: (String, Target, Target) -> Unit = { _, _, _ -> }

    private fun label(t: Target) = (t.text?.takeIf { it.isNotBlank() } ?: t.contentDesc ?: "")
    private fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    fun score(old: Target, c: Target): Int {
        if (!old.viewId.isNullOrBlank() && old.viewId == c.viewId && norm(label(old)) != norm(label(c))) return SAME_ID
        val a = norm(label(old)); val b = norm(label(c))
        if (a.isEmpty() || b.isEmpty() || a == b) return 0
        val x = a.split(' ').toSet(); val y = b.split(' ').toSet()
        if (x.any { w -> w.any { it.isDigit() } } != y.any { w -> w.any { it.isDigit() } } || (x.filter { w -> w.any { it.isDigit() } }.toSet() != y.filter { w -> w.any { it.isDigit() } }.toSet())) return 0
        val j = x.intersect(y).size.toDouble() / x.union(y).size
        return if (j >= 0.67) CLOSE_WORDS else 0
    }

    /** Candidates worth trying, best first. */
    fun rank(old: Target, pool: List<Target>, minScore: Int): List<Target> =
        pool.map { it to score(old, it) }.filter { it.second >= minScore }.sortedByDescending { it.second }.map { it.first }.distinct().take(5)

    /** Tries to finish [step] through a renamed element. Returns a note, or null when nothing safe was found. */
    suspend fun heal(driver: ScreenDriver, step: Step, strict: Boolean): String? {
        val old = step.target ?: return null
        if (step.type != StepType.TAP && step.type != StepType.LONG_PRESS && step.type != StepType.SET_TEXT) return null
        val pkg = driver.currentPackage() ?: return null
        val cands = rank(old, runCatching { known(pkg) }.getOrDefault(emptyList()), if (strict) SAME_WORDS else CLOSE_WORDS)
        if (cands.isEmpty()) return null
        val root = driver.root() ?: return null
        for (c in cands) {
            val node = root.walk().firstOrNull { n ->
                n.visible && n.bounds.area > 0 &&
                    ((!c.viewId.isNullOrBlank() && n.viewId == c.viewId) || (!c.text.isNullOrBlank() && n.text.equals(c.text, true)) || (!c.contentDesc.isNullOrBlank() && n.contentDesc.equals(c.contentDesc, true)))
            } ?: continue
            val ok = when (step.type) {
                StepType.TAP -> node.click() || driver.tapAt(node.bounds.cx, node.bounds.cy)
                StepType.LONG_PRESS -> node.longClick() || driver.longPressAt(node.bounds.cx, node.bounds.cy)
                else -> step.value?.let { node.setText(it) } ?: false
            }
            if (ok) { runCatching { onHealed(pkg, old, c) }; return "${step.type.label} via self-heal (${label(old)} -> ${label(c)})" }
        }
        return null
    }
}
