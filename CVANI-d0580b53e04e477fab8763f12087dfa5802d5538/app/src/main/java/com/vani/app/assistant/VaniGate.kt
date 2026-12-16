package com.vani.app.assistant

/** "Only act when I say Vani": decides whether a spoken sentence is addressed to Vani. */
object VaniGate {
    /** After "Vani" (or wani / mani) the conversation stays open: no need to repeat the name until this much silence. */
    const val WINDOW_MS = 40_000L

    private val rx = Regex("""^[\s\p{P}]*(?:(?:hey|ok|okay|hi|hello)[\s,]+)?(?:vani|vaani|vanee|vaanee|wani|waani|vanni|vaany|vany|vanie|vaanie|mani|maani|manee|manni|maanie|वाणी|वानी|वनी|मनी)(?![\p{L}\p{M}\p{N}])[\s,.:;!?\-]*""", RegexOption.IGNORE_CASE)

    /** The sentence without the leading "Vani" (empty if only "Vani" was said), or null when it did not start with Vani. */
    fun strip(t: String): String? {
        val m = rx.find(t) ?: return null
        return t.substring(m.range.last + 1).trim()
    }

    const val WAKE_RULE = "\n\nWAKE WORD MODE IS ON: you stay connected in the background and wake up when a sentence begins with \"Vani\" (it may be transcribed Vaani, Wani or Mani). Once woken, the conversation stays open: keep answering follow-ups WITHOUT the name for as long as the user keeps talking. Only after about 40 seconds of silence do you go back to waiting, and then only a sentence that begins with Vani, Wani or Mani wakes you again. While a task or action is still running you are never asleep. Background talk while you are asleep is not meant for you: say nothing and call no tools, stay completely silent. A direct answer to a question you just asked always counts as addressed. When addressed, ignore the word Vani itself and do what follows it. If the user says only \"Vani\", reply with just \"Yes?\"."
}

/** "Search only when I say search": a web search needs the word in what the user said. A bare word or topic ("cat") is never a search. */
object SearchGate {
    private val WORD = Regex("""(?<![\p{L}\p{M}\p{N}])(?:search|google|look\s*up|lookup|khoj\w*|dhund\w*|dhoond\w*|सर्च|खोज\w*|ढूंढ\w*|ढूँढ\w*|गूगल)(?![\p{L}\p{M}\p{N}])""", RegexOption.IGNORE_CASE)
    /** [said]: the user's latest words. Blank = not known yet, so it is let through. */
    fun allowed(said: String): Boolean = said.isBlank() || WORD.containsMatchIn(said)
}
