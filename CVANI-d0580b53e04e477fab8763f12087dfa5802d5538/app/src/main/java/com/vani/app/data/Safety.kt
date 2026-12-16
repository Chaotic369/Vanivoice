package com.vani.app.data

object Safety {
    private val payRx = Regex("(?i)\\b(pay|payment|upi|transfer|recharge|send money|place order)\\b")

    /** True when a run could finish a payment: judged by its name, a saved-PIN step, or a tapped label. */
    fun needsPayApproval(name: String, steps: List<Step>): Boolean = payRx.containsMatchIn(name) || steps.any { st ->
        st.type == StepType.ENTER_PIN ||
            listOfNotNull(st.target?.text, st.target?.contentDesc).any { payRx.containsMatchIn(it) }
    }

    /** Words for actions that destroy something. Sends go straight through, and payments have their own gate. */
    private val destructive = listOf("delete", "remove", "uninstall", "erase", "format", "reset", "clear data", "clear storage", "log out")

    fun riskyWords(name: String, steps: List<Step>): List<String> {
        val text = (listOf(name) + steps.flatMap { listOfNotNull(it.value.takeIf { _ -> it.type != StepType.SET_TEXT }, it.target?.text, it.target?.contentDesc) })
            .joinToString(" ")
        return destructive.filter { Regex("(?i)\\b" + it.replace(" ", "\\s+") + "\\b").containsMatchIn(text) }
    }
    fun isRisky(name: String, steps: List<Step>) = riskyWords(name, steps).isNotEmpty()
}
