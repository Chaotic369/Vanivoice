package com.vani.app.assistant

import com.vani.app.data.InputTemplate
import com.vani.app.data.Step
import com.vani.app.data.StepType
import com.vani.app.executor.describeStep

/**
 * Instant mode, Gemini Live: every step is tried the fastest way once. The first failure hands that step to the model,
 * which then goes back to the fast way for the next one.
 */
object InstantSteps {
    const val AI_HINT = " The fast way failed, so YOU do this step now from the attached screen, another way (tap_node, tap_coordinates, scroll, back, wait_until). " +
        "Try at least 3 different ways unless the user says stop. Never repeat a send, call, payment or delete that may have happened. Then use the fastest way again for the next step."

    private val CONTROL = setOf(StepType.IF, StepType.ELSE, StepType.END_IF, StepType.LOOP, StepType.END_LOOP, StepType.END, StepType.SET_VAR, StepType.IF_PRESENT, StepType.ON_ERROR)

    /** What the model is told when a saved skill stops at [failed] (0-based), or null when it cannot be resumed part-way. */
    fun handOver(skill: String, steps: List<Step>, failed: Int, inputs: Map<String, String>, why: String): String? {
        if (failed !in steps.indices || steps.any { it.type in CONTROL }) return null
        val step = steps[failed]
        val value = if (step.type == StepType.SET_TEXT) InputTemplate.apply(step.value, inputs)?.let { " with the text \"$it\"" }.orEmpty() else ""
        val rest = if (failed == steps.lastIndex) "It is the last step." else "Then call run_skill with name \"$skill\", the same inputs and from=${failed + 2} to finish the rest the fast way."
        return "FAILED: skill \"$skill\" stopped at step ${failed + 1} of ${steps.size}: $why. Do ONLY that step yourself: ${describeStep(step)}$value. " +
            "Look at the screen first and do not repeat it if it already happened. $rest"
    }

    private val STOP = Regex("(?i)^\\s*(?:(?:hey |ok |okay )?vani[,.! ]+)?(?:stop|stop it|stop now|stop that|stop the task|cancel|cancel it|cancel that|ruko|ruk jao|ruk ja|bas|bas karo|rehne do|रुको|रुक जाओ|बस|बस करो)[.!।, ]*$")

    /** The whole sentence is a stop word ("stop the music" is not: that is a command). */
    fun isStop(said: String): Boolean = STOP.matches(said)

    /** Tools that must not run twice when the model never saw the first result. */
    val ONCE = setOf("whatsapp_message", "telegram_message", "send_sms", "send_media", "call", "type_text", "tap_node", "tap_element", "tap_coordinates", "double_tap", "press_key")
}
