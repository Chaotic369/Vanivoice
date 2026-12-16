package com.vani.app.executor

import com.vani.app.data.Step
import com.vani.app.data.StepType

/**
 * "Tap every button" style requests. While one is running, nothing that can destroy, send, pay or lock is pressed,
 * nothing is typed, and it stops after [LIMIT] unexpected results in a row. A new, ordinary request ends it.
 */
class ExploreGate {
    var active = false
        private set
    private var surprises = 0
    private var last = ""

    /** Call with the user's latest words. Safe to call again with the same words. */
    fun heard(words: String) {
        val t = words.trim()
        if (t.isEmpty() || t == last || CARRY_ON.matches(t)) return
        // A transcript that is still growing is the same request, not a new one.
        val growing = last.isNotEmpty() && t.startsWith(last)
        last = t
        val explore = EXPLORE.any { it.containsMatchIn(t) }
        if (explore && !(growing && active)) surprises = 0
        active = explore
    }

    /** Why this step must not run, or null when it may. */
    fun refuse(step: Step, label: String): String? {
        if (!active) return null
        if (surprises >= LIMIT) return "STOPPED: $LIMIT unexpected results in a row while exploring. Do nothing more. Tell the user what you saw."
        return when (step.type) {
            StepType.SET_TEXT, StepType.SUBMIT, StepType.ENTER_PIN ->
                "Exploring does not type, submit or enter a PIN. Ask the user first."
            StepType.TAP, StepType.LONG_PRESS, StepType.HOLD -> {
                val l = label.ifBlank { step.target?.text ?: step.target?.contentDesc ?: "" }.trim()
                when {
                    l.isEmpty() -> "Not tapped: this element has no label, so it cannot be judged safe while exploring. Skip it."
                    UNSAFE.containsMatchIn(l) -> "Not tapped: \"${l.take(40)}\" can change, send or lock something. Skip it and say that you skipped it."
                    else -> null
                }
            }
            else -> null
        }
    }

    fun result(ok: Boolean) {
        if (active) surprises = if (ok) 0 else surprises + 1
    }

    companion object {
        const val LIMIT = 3
        private val EXPLORE = listOf(
            Regex("(?i)\\b(tap|press|click|try|test|check)\\b.{0,30}\\b(every|all|each|random)\\b.{0,20}\\b(buttons?|icons?|options?|things?|one)\\b"),
            Regex("(?i)\\b(tap|press|click|try)\\b.{0,30}\\b(random|any) (button|icon)"),
            Regex("(?i)\\bexplore\\b.{0,30}\\b(app|screen|page|editor|menu|buttons?)\\b"),
            Regex("(?i)\\b(har|sab|saare|sare) (button|icon|option)"),
        )
        private val CARRY_ON = Regex("(?i)\\s*(vani[, ]+)?(yes|yeah|ok|okay|continue|go on|carry on|keep going|next|haan|theek hai)[.! ]*")
        val UNSAFE = Regex(
            "(?i)\\b(copy|cut|paste|delete|remove|clear|erase|overwrite|replace|format|reset|save|send|share|post|submit|" +
                "pay|buy|purchase|order|transfer|recharge|lock|unlock|log ?out|sign ?out|uninstall|install|block|report|call)\\b"
        )
    }
}
