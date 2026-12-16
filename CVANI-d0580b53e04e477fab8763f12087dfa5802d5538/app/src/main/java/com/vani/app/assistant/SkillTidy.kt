package com.vani.app.assistant

import com.vani.app.data.Step
import com.vani.app.data.StepType

/** Extra clean-up for a recorded task, kept free of Android so it can be tested on a JVM. */
object SkillTidy {
    private fun plainScroll(s: Step) = s.type == StepType.SCROLL && s.mode.isNullOrBlank() && s.target == null
    private fun opposite(a: String?, b: String?): Boolean {
        val x = a?.trim()?.lowercase(); val y = b?.trim()?.lowercase()
        return (x == "up" && y == "down") || (x == "down" && y == "up") || (x == "left" && y == "right") || (x == "right" && y == "left")
    }

    /**
     * Drops scrolls that cancel each other (down then up by the same amount, nothing else in between) and repeated identical
     * "wait until" steps. What is left does the same on the phone, with fewer places to go wrong.
     */
    fun tidy(steps: List<Step>): List<Step> {
        val out = ArrayList<Step>()
        for (s in steps) {
            val last = out.lastOrNull()
            if (last != null && plainScroll(s) && plainScroll(last) && opposite(last.value, s.value) && last.amount == s.amount) { out.removeAt(out.lastIndex); continue }
            if (last != null && s.type == StepType.WAIT_UNTIL && last.type == StepType.WAIT_UNTIL && last.value == s.value && last.target == s.target) continue
            out += s
        }
        return out
    }
}
