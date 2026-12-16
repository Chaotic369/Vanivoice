package com.vani.app.assistant

import com.vani.app.data.Step
import com.vani.app.data.StepType

/**
 * Judges a freshly taught skill BEFORE it is trusted: which steps will break on another day, another screen size or another
 * input, and which steps would run blind (nothing checks that they worked). Pure Kotlin, no Android.
 *
 * A "FIX" is a real weakness the teacher should repair by teaching the task again; a "NOTE" is worth knowing.
 */
object SkillLint {
    enum class Level { FIX, NOTE }
    data class Issue(val step: Int, val level: Level, val text: String)

    class Report(val issues: List<Issue>, val navSteps: Int, val blindSteps: Int) {
        val fixes get() = issues.count { it.level == Level.FIX }
        /** 0..100. Each FIX costs 25, each NOTE 5. */
        val score get() = (100 - 25 * fixes - 5 * issues.count { it.level == Level.NOTE }).coerceIn(0, 100)
        val fragile get() = fixes > 0
        val clean get() = issues.isEmpty()

        /** One short block for the model to read out: empty when nothing is wrong. */
        fun text(): String {
            if (issues.isEmpty()) return ""
            val shown = issues.sortedBy { if (it.level == Level.FIX) 0 else 1 }.take(4)
                .joinToString("; ") { (if (it.step > 0) "step ${it.step}: " else "") + it.text }
            val more = if (issues.size > 4) " (+${issues.size - 4} more)" else ""
            return (if (fragile) "WEAK TEACHING ($score/100)" else "Teaching check ($score/100)") + ": $shown$more."
        }
    }

    private val NAV = setOf(StepType.TAP, StepType.LONG_PRESS, StepType.SUBMIT, StepType.OPEN_URL, StepType.WEB_SEARCH)
    private val TAPS = setOf(StepType.TAP, StepType.LONG_PRESS, StepType.HOLD)
    const val LONG_SKILL = 30

    private fun checked(s: Step) = !s.expect.isNullOrBlank() || !s.pkgAfter.isNullOrBlank() || !s.thumb.isNullOrBlank() || s.toggleOn != null

    fun check(steps: List<Step>): Report {
        val out = ArrayList<Issue>()
        var nav = 0; var blind = 0
        for ((i, s) in steps.withIndex()) {
            val n = i + 1
            if (s.type in NAV) { nav++; if (!checked(s)) blind++ }
            if (s.type in TAPS) {
                val t = s.target
                val labels = listOfNotNull(t?.text?.takeIf { it.isNotBlank() }, t?.contentDesc?.takeIf { it.isNotBlank() }, t?.viewId?.takeIf { it.isNotBlank() })
                if (labels.isEmpty()) {
                    out += Issue(n, Level.FIX, "taps a fixed screen position, which breaks on another screen size or layout")
                } else if (t?.text.orEmpty().any(Char::isDigit) || t?.contentDesc.orEmpty().any(Char::isDigit)) {
                    out += Issue(n, Level.NOTE, "its label contains numbers that may change")
                }
                val prev = steps.getOrNull(i - 1)
                if (prev != null && prev.type == s.type && prev.target == s.target && prev.target != null && s.toggleOn == null && prev.toggleOn == null)
                    out += Issue(n, Level.FIX, "taps the same thing twice in a row (the second tap may undo the first)")
            }
            if (s.type == StepType.SET_TEXT) {
                val v = s.value.orEmpty().trim()
                if (v.isNotEmpty() && !v.contains('{')) out += Issue(n, Level.NOTE, "types the fixed text \"${v.take(24)}\" every time")
            }
        }
        if (nav >= 3 && blind * 2 > nav) out += Issue(0, Level.FIX, "$blind of $nav steps have no check that they worked, so a wrong screen would go unnoticed")
        if (steps.size > LONG_SKILL) out += Issue(0, Level.NOTE, "${steps.size} steps is long; shorter skills fail less often")
        return Report(out, nav, blind)
    }
}
