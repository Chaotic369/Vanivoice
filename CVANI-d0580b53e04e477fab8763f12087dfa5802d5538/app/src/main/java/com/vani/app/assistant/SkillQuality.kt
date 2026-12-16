package com.vani.app.assistant

import com.vani.app.data.InputTemplate
import com.vani.app.data.Safety
import com.vani.app.data.Step
import com.vani.app.data.StepType
import com.vani.app.executor.ExploreGate
import kotlinx.serialization.Serializable

/** Run statistics for a skill Live mode has learned. The steps themselves live in the normal `actions` table. */
@Serializable
data class SkillMeta(
    val actionId: Long, val name: String, val learnedAt: Long, val version: Int = 1,
    val runs: Int = 0, val ok: Int = 0, val lastRun: Long = 0, val avgMs: Long = 0, val lastError: String = "",
    /** F12: how many runs the user marked "that was wrong" (each one is also taken off [ok]); the lane feature (F19) reads [lastWrong]. */
    val wrong: Int = 0, val lastWrong: Long = 0,
    /** F14: "" (saved before F14) | untested | passed | failed. "passed" = one replay ran to the end with every check. */
    val test: String = "",
) {
    val percent: Int? get() = if (runs > 0) ok * 100 / runs else null
    val grade: SkillGrade get() = SkillQuality.grade(this)
    fun afterRun(success: Boolean, ms: Long, err: String, now: Long): SkillMeta = copy(
        runs = runs + 1, ok = ok + if (success) 1 else 0, lastRun = now,
        avgMs = if (success) (avgMs * ok + ms) / (ok + 1) else avgMs, lastError = if (success) "" else err.take(160),
        test = if (success) "passed" else if (test == "passed") test else "failed",
    )
    /** The steps were learned or changed again: the old numbers say nothing about the new steps. */
    fun relearned(newName: String): SkillMeta =
        SkillMeta(actionId, newName, learnedAt, version + 1, test = "untested")
}

enum class SkillGrade { NEW, GOOD, FLAGGED, DISABLED }

object SkillQuality {
    const val FLAG_BELOW = 90
    const val DISABLE_BELOW = 70
    /** One bad run must not disable a skill. */
    const val DISABLE_MIN_RUNS = 3

    fun grade(m: SkillMeta): SkillGrade {
        val p = m.percent ?: return SkillGrade.NEW
        return when {
            p < DISABLE_BELOW && m.runs >= DISABLE_MIN_RUNS -> SkillGrade.DISABLED
            p < FLAG_BELOW -> SkillGrade.FLAGGED
            else -> SkillGrade.GOOD
        }
    }

    /** The one line shown in the Actions screen and the skill catalog. */
    fun label(m: SkillMeta): String {
        val score = m.percent?.let { "$it% (${m.ok}/${m.runs})" }
        return when (m.grade) {
            SkillGrade.NEW -> if (m.test == "failed") "Test failed" else "Not tested yet"
            SkillGrade.GOOD -> "OK $score"
            SkillGrade.FLAGGED -> "Flagged $score"
            SkillGrade.DISABLED -> "Disabled $score, teach it again"
        }
    }

    fun disabledMessage(name: String, m: SkillMeta) =
        "Skill \"$name\" is DISABLED: it worked only ${m.ok} of ${m.runs} times. Nothing was run. " +
            "Do the whole task by hand from the beginning, then call save_skill with the same name to teach it again."

    private val NOT_PROVEN = listOf("NOT confirmed", "did not visibly change", "UNCONFIRMED", "FAILED", "keypad is still showing",
        "result could not be read", "nothing more to scroll")

    /** True when a step's result note may be kept in a saved skill. */
    fun confirmed(note: String): Boolean = NOT_PROVEN.none { note.contains(it, ignoreCase = it != "FAILED") }

    private val REPEAT_UNSAFE = Regex(
        "(?i)\\b(send|message|reply|comment|post|publish|share|forward|submit|save|add|remove|delete|call|dial|answer|mail|email|sms|" +
            "pay|buy|order|book|checkout|confirm|transfer|recharge|like|follow|unfollow|subscribe|join|leave|accept|decline|" +
            "lock|unlock|mute|unmute|play|pause|toggle|enable|disable|turn (on|off)|on karo|band karo|install|uninstall|" +
            "block|report|log ?out|sign ?out|reset|clear|copy|cut|paste|new|create)\\b|[+]"
    )

    /**
     * Why this skill must not be replayed automatically right after saving (a replay really does the thing a second time),
     * or null when it is safe. [inputs] are the values used while teaching.
     */
    fun testBlocker(name: String, steps: List<Step>, inputs: Map<String, String>): String? {
        if (steps.any { it.type == StepType.ENTER_PIN } || Safety.needsPayApproval(name, steps)) return "it involves a PIN or a payment"
        if (Safety.isRisky(name, steps) || REPEAT_UNSAFE.containsMatchIn(name)) return "doing it twice could send, delete or change something"
        if (steps.any { it.type == StepType.AI_STEP }) return "it has an AI step"
        if (steps.any { it.type == StepType.SYSTEM }) return "it changes a system setting"
        val missing = InputTemplate.missing(steps, inputs)
        if (missing.isNotEmpty()) return "there is no test value for ${missing.joinToString()}"
        for ((i, s) in steps.withIndex()) {
            val labels = listOfNotNull(s.target?.text, s.target?.contentDesc, s.target?.viewId?.substringAfterLast('/')?.replace('_', ' '))
            when (s.type) {
                StepType.TAP, StepType.LONG_PRESS, StepType.HOLD -> {
                    if (labels.isEmpty()) return "a tapped element has no label, so it cannot be judged safe to repeat"
                    if (labels.any { REPEAT_UNSAFE.containsMatchIn(it) || ExploreGate.UNSAFE.containsMatchIn(it) })
                        return "doing \"${labels.first().take(30)}\" twice could send or change something"
                }
                StepType.GLOBAL -> if (s.value.orEmpty().lowercase() !in setOf("home", "back", "recents")) return "it uses a system action"
                // Enter is safe to repeat only when it runs a search or opens an address; in a chat or a form it sends.
                StepType.SUBMIT -> {
                    val typed = steps.take(i).lastOrNull { it.type == StepType.SET_TEXT }?.target
                    val where = listOfNotNull(typed?.text, typed?.contentDesc, typed?.viewId).joinToString(" ")
                    if (!Regex("(?i)search|url_bar|address|query").containsMatchIn(where)) return "pressing Enter again could send the text twice"
                }
                else -> {}
            }
        }
        return null
    }

    /**
     * True when a failed test never got going: it could not find the first thing to act on, so the phone was simply not on
     * the starting screen. That says nothing about the skill and is not scored.
     */
    fun neverStarted(steps: List<Step>, failedStep: Int, error: String): Boolean {
        val first = steps.indexOfFirst { it.type != StepType.LAUNCH && it.type != StepType.WAIT }
        return first >= 0 && failedStep == first && error.contains("Could not find")
    }

    /** A region picture belongs to one screen content, so it is dropped from the first step that depends on an input. */
    fun dropInputThumbs(steps: List<Step>): List<Step> {
        val from = steps.indexOfFirst { InputTemplate.variablesIn(listOf(it)).isNotEmpty() }
        return if (from < 0) steps else steps.mapIndexed { i, s -> if (i >= from) s.copy(thumb = null) else s }
    }

    /** After a hand edit, a step keeps its learned picture and switch state only if the step itself did not change. */
    fun keepLearned(old: List<Step>, new: List<Step>): List<Step> =
        new.mapIndexed { i, s -> if ((s.thumb != null || s.toggleOn != null) && old.getOrNull(i) != s) s.copy(thumb = null, toggleOn = null) else s }
}
