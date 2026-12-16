package com.vani.app.data

/**
 * Inputs inside step text:
 *  {name}          you decide nothing: the value is whatever you say (or type), exactly like before.
 *  {name=Raja}     you decide: when nothing else is given, "Raja" goes in. Spoken or typed values still win.
 */
object InputTemplate {
    private val rx = Regex("\\{([A-Za-z_][A-Za-z0-9_ ]{0,30})(?:=([^{}]*))?\\}")

    private fun texts(s: Step) = listOfNotNull(s.value, s.target?.text, s.target?.contentDesc, s.expect)

    fun variablesIn(steps: List<Step>): List<String> =
        steps.flatMap { texts(it) }.flatMap { t -> rx.findAll(t).map { it.groupValues[1].trim() }.toList() }.distinct()

    /** The default you chose for each input with {name=default} (first one written wins). Inputs without a default are not in the map. */
    fun defaultsIn(steps: List<Step>): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        steps.flatMap { texts(it) }.forEach { t ->
            rx.findAll(t).forEach { m ->
                val d = m.groupValues[2]
                if (m.groups[2] != null && d.isNotBlank()) out.putIfAbsent(m.groupValues[1].trim(), d.trim())
            }
        }
        return out
    }

    fun missing(steps: List<Step>, inputs: Map<String, String>): List<String> {
        val def = defaultsIn(steps)
        return variablesIn(steps).filter { inputs[it].isNullOrBlank() && def[it].isNullOrBlank() }
    }

    fun apply(text: String?, inputs: Map<String, String>): String? =
        text?.let { rx.replace(it) { m ->
            val k = m.groupValues[1].trim()
            inputs[k]?.takeIf { v -> v.isNotBlank() } ?: m.groupValues[2].takeIf { d -> m.groups[2] != null && d.isNotBlank() }?.trim() ?: inputs[k] ?: m.value
        } }

    fun apply(step: Step, inputs: Map<String, String>): Step = step.copy(
        value = apply(step.value, inputs),
        expect = apply(step.expect, inputs),
        target = step.target?.copy(text = apply(step.target.text, inputs), contentDesc = apply(step.target.contentDesc, inputs)),
    )

    private val FILLER = setOf("please", "ok", "okay", "hey", "vani", "now", "the", "a", "an", "to", "for", "karo", "kar", "do", "can", "you", "could", "and")

    /**
     * "Default input = what I speak". When exactly one input is still empty, it gets what you said with the action's own
     * words (its name, its phrases, filler like "please") taken out. Two or more empty inputs are never guessed.
     */
    fun fillFromSpoken(steps: List<Step>, inputs: Map<String, String>, spoken: String, actionName: String, phrases: List<String> = emptyList()): Map<String, String> {
        val empty = missing(steps, inputs)
        if (empty.size != 1 || spoken.isBlank()) return inputs
        fun words(s: String) = s.lowercase().replace(Regex("\\{[^}]*\\}"), " ").split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
        val own = (words(actionName) + phrases.flatMap { words(it) }).toSet() + FILLER
        val rest = spoken.trim().split(Regex("\\s+")).filter { w -> words(w).none { it in own } }
        val value = rest.joinToString(" ").trim().trim('.', ',', '!', '?')
        return if (value.isEmpty()) inputs else inputs + (empty[0] to value)
    }
}
