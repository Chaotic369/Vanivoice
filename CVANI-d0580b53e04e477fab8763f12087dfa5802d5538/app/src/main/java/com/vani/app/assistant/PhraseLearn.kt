package com.vani.app.assistant

/**
 * A saved skill gets better the more it is used: when the user asks for it in new words and the skill runs correctly, those
 * words are remembered as another way to ask, so next time it starts at once with no model call. Pure Kotlin, no Android.
 */
object PhraseLearn {
    const val MAX_PHRASES = 12
    private const val MAX_WORDS = 8

    private val GENERIC = setOf("do", "it", "this", "that", "again", "same", "repeat", "kar", "karo", "do", "please", "ok", "okay", "hey", "vani",
        "now", "the", "a", "an", "to", "for", "and", "one", "more", "once", "phir", "se", "dobara", "fir", "wahi", "wo", "woh", "yeh", "ye")

    /** A sentence with several jobs in it describes the whole chain, not this one skill. */
    private val CONNECTORS = setOf("and", "then", "also", "after", "before", "aur", "phir", "fir", "uske", "baad", "plus")

    private fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()

    /**
     * The sentence to add as a new phrase of a skill called [name] that already answers to [phrases], or null when it should not be
     * learned. [inputs] are the values this run used: a sentence that contains one is about that one value, not about the skill.
     */
    fun candidate(said: String, name: String, phrases: List<String>, inputs: Map<String, String>): String? {
        val n = norm(said)
        if (n.isEmpty()) return null
        val words = n.split(' ')
        if (words.size < 2 || words.size > MAX_WORDS) return null
        if (n.any(Char::isDigit) || '{' in said) return null
        if (phrases.size >= MAX_PHRASES) return null
        if (words.all { it in GENERIC }) return null
        if (words.any { it in CONNECTORS }) return null
        if (n == norm(name) || phrases.any { norm(it) == n }) return null
        for (v in inputs.values) { val x = norm(v); if (x.length >= 2 && " $n ".contains(" $x ")) return null }
        return said.trim().trim('.', '!', '?', ',').trim().takeIf { it.isNotEmpty() }
    }
}
