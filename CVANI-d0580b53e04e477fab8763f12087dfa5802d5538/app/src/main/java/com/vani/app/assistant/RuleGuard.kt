package com.vani.app.assistant

/** User rules that the phone enforces in code, so they hold even when the model ignores them. The newest matching rule wins. */
object RuleGuard {
    const val NOT_CHROME = "not-chrome"
    private val MEDIA = Regex("song|music|gana|gaana|play|video|गाना|गाने")
    private val HUSH = Regex("silent|quiet|shant|chup|शांत|चुप|update mat|mat bol|(?:don'?t|do not|never|no) (?:speak|talk|say|updates?|announce)")
    private val TALK = Regex("speak|talk|announce|update|bolo|bolna")
    private val PKG = Regex("(?:com|app|org|in)(?:\\.[a-z0-9_]+){2,}")
    private val NEG = Regex("never|not |don'?t|mat |नहीं|मत")

    private fun plain(s: String) = s.lowercase().replace(Regex("[\\p{P}\\s]+"), " ").trim()

    private const val SEEN_VERB = "(?:appears?|shows? up|shows?|pops? up|comes? up|comes?|opens?|(?:is|are) shown|(?:is|are) displayed|(?:is|are) visible|(?:is|are) on (?:the )?screen)(?: on (?:the )?screen)?"
    private const val TAP_VERB = "(?:tap|click|press|select|hit|choose|touch)"

    /** [seen] / [button] / [other] are the capture-group numbers of each form. */
    private class ScreenForm(val rx: Regex, val seen: Int, val button: Int, val other: Int)

    private val SCREEN_RULES = listOf(
        // "when X appears, tap Y" / "if X shows up, close it" / "whenever X pops up, skip it"
        ScreenForm(Regex("^(?:if|when|whenever) (?:the |a |an )?(.+?) $SEEN_VERB ?,? ?(?:then )?(?:$TAP_VERB (?:on )?(?:the )?(.+?)(?: button)?|(go back|(?:close|dismiss|skip)(?: it| this| that| them)?))[.!]?$", RegexOption.IGNORE_CASE), 1, 2, 3),
        // "always tap Y when X appears"
        ScreenForm(Regex("^(?:always )?$TAP_VERB (?:on )?(?:the )?(.+?)(?: button)? (?:if|when|whenever) (?:the |a |an )?(.+?) $SEEN_VERB[.!]?$", RegexOption.IGNORE_CASE), 2, 1, 0),
        // Hinglish: "jab X aaye to Y dabao"
        ScreenForm(Regex("^(?:jab|agar) (.+?) (?:aaye|aae|aye|aa jaye|aa jae|dikhe|dikhai de|dikhai deta hai|khule|khul jaye) (?:to |toh )?(.+?) (?:(?:par|pe) )?(?:dabao|dabana|daba do|dabado|tap kar do|tap karo|click karo|press karo)[.!]?$", RegexOption.IGNORE_CASE), 1, 2, 0),
    )
    private val SAY_RULES = listOf(
        Regex("""^(?:when|whenever|if) i say (.+?) ?,? (?:then )?(?:open|launch) (.+?)[.!]?${"$"}""", RegexOption.IGNORE_CASE),
        Regex("""^jab (?:main|mai) (.+?) (?:bolu|bolun|boloon|kahu|kahun) (?:to |toh )?(.+?) (?:kholo|khol do)[.!]?${"$"}""", RegexOption.IGNORE_CASE),
    )

    /** Turns a spoken sentence into the exact form the phone runs by itself (ON ... / WHEN ...), or null when it cannot. */
    fun compile(rule: String): String? {
        val r = rule.trim().replace(Regex("\\s+"), " ")
        for (f in SCREEN_RULES) {
            val g = f.rx.find(r)?.groupValues ?: continue
            fun clean(x: String) = x.trim().trim('"', '\'', '\u201C', '\u201D', '\u2018', '\u2019').trim()
            val seen = clean(g[f.seen].replace(Regex("(?i) (?:pop ?up|dialog|message|screen|alert)$"), ""))
            val button = clean(g[f.button])
            val other = if (f.other > 0) g[f.other].trim().lowercase() else ""
            if (seen.length < 3) return null
            return when {
                other.startsWith("skip") -> "ON $seen => TAP Skip"
                button.isEmpty() || button.equals("back", true) -> "ON $seen => BACK"
                else -> "ON $seen => TAP $button"
            }
        }
        for (rx in SAY_RULES) {
            val g = rx.find(r)?.groupValues ?: continue
            val phrase = g[1].trim()
            val app = g[2].replace(Regex("[\"\\\\]"), "").trim()
            // Only a plain "open this app": anything longer stays a text rule for the model.
            if (!neverOk(phrase) || Regex("(?i)\\b(and|then|instead|in)\\b").containsMatchIn(app)) return null
            return "WHEN $phrase => " + """[{"tool":"launch_app","args":{"appName":"$app"}}]"""
        }
        return null
    }

    /** Steps (a JSON array) of the newest "WHEN phrase => steps" rule whose phrase the user just said. */
    fun trigger(rules: List<String>, said: String): String? {
        val s = " " + plain(said) + " "
        for (r in rules.asReversed()) {
            if (!r.startsWith("WHEN ") || " => " !in r) continue
            val phrase = plain(r.substring(5, r.indexOf(" => ")))
            // The sentence must be the phrase plus at most two extra words, so talking ABOUT a rule does not fire it.
            if (phrase.isNotEmpty() && " $phrase " in s && s.trim().split(" ").size <= phrase.split(" ").size + 2) return r.substringAfter(" => ")
        }
        return null
    }

    /** Words that name the phone's basic controls. A "NEVER <one of these>" rule would lock the user out of their own commands, so it is refused. */
    val PROTECTED = setOf("stop", "play", "pause", "resume", "next", "previous", "prev", "media", "music", "song", "gana", "gaana",
        "volume", "mute", "system_action", "global_action", "home", "back", "call", "say", "speak", "talk", "anything", "everything", "all",
        "स्टॉप", "प्ले", "पॉज", "गाना", "रोको")

    /** True when a "NEVER [term]" rule is safe to store (not a core control word and not too short). */
    fun neverOk(term: String): Boolean {
        val t = plain(term)
        return t.length > 2 && t.split(" ").none { it in PROTECTED }
    }

    /** The "NEVER x" rule that forbids this tool call, if any. Whole words only, and never for what the user just asked for by name. */
    fun blocked(rules: List<String>, call: String): String? {
        val c = " " + plain(call.replace('_', ' ')) + " "
        return rules.lastOrNull {
            if (!it.startsWith("NEVER ") || it.length <= 8) return@lastOrNull false
            val t = plain(it.substring(6))
            neverOk(t) && " $t " in c
        }
    }

    /** True when [a] and [b] say nearly the same thing, so a new rule should replace the old one instead of piling up. */
    fun similar(a: String, b: String): Boolean {
        fun w(s: String) = plain(s).split(" ").filter { it.length > 2 }.toSet()
        val x = w(a); val y = w(b)
        if (x.isEmpty() || y.isEmpty()) return false
        return x.intersect(y).size.toDouble() / x.union(y).size >= 0.7
    }

    /** True only when a rule explicitly asks Vani to speak after media controls. */
    fun wantsMediaSpeech(rules: List<String>): Boolean =
        rules.filterNot { it.startsWith("WHEN ") }.map { it.lowercase() }.lastOrNull { (MEDIA.containsMatchIn(it) || "media" in it) && (HUSH.containsMatchIn(it) || Regex("^(?:speak|talk|announce|reply) after").containsMatchIn(it)) }
            ?.let { !HUSH.containsMatchIn(it) } ?: false

    fun silentAfterMedia(rules: List<String>): Boolean {
        for (r in rules.asReversed().filterNot { it.startsWith("WHEN ") }.map { it.lowercase() }) {
            if (!MEDIA.containsMatchIn(r)) continue
            if (HUSH.containsMatchIn(r)) return true
            if (TALK.containsMatchIn(r)) return false
        }
        return false
    }

    private val QUIET_RX = Regex("(?:don'?t|do not|dont|never|stop) (?:speak|speaking|talk|talking|reply|replying|say anything) (?:after|when|for) (.+)")
    private val UNQUIET_RX = Regex("(?:speak|talk|reply)(?: again)? (?:after|when|for) (.+)")
    private val FILLER = setOf("you", "the", "a", "an", "any", "my", "i", "to", "do", "doing", "action", "actions", "certain")

    private fun stems(s: String) = plain(s).replace("launch", "open").replace("torch", "flashlight").split(" ")
        .map { it.removeSuffix("ing").removeSuffix("s") }.filter { it.length > 1 && it !in FILLER }.toSet()

    /** The rule to store when the user asks for silence after some action; "that"/"this" means [last]. */
    fun quietRequest(said: String, last: String): String? {
        val m = QUIET_RX.find(said.lowercase()) ?: UNQUIET_RX.matchEntire(said.lowercase()) ?: return null
        var what = m.groupValues[1].trim()
        if (what == "this" || what == "that" || what == "it") what = last.ifBlank { return null }
        return (if (m.value.startsWith("speak") || m.value.startsWith("talk") || m.value.startsWith("reply")) "Speak after " else "Do not speak after ") + what
    }

    /** True when the newest rule about [done] (an utterance or "tool args") asks for silence. */
    fun quietFor(rules: List<String>, done: String): Boolean {
        val d = stems(done.replace('_', ' ')).let { if ("open" in it) it + "app" else it }
        for (r in rules.asReversed().filterNot { it.startsWith("WHEN ") }) {
            val low = r.lowercase()
            val q = QUIET_RX.find(low)
            val what = (q ?: UNQUIET_RX.find(low))?.groupValues?.get(1) ?: continue
            val w = stems(what)
            if (w.isNotEmpty() && d.containsAll(w)) return q != null
        }
        return false
    }

    private val BRAVE_NO = Regex("(?:never|not|don'?t)\\b[^.]*brave")
    private val KEYBOARD = Regex("(?:dismiss|close|hide)[^.]*keyboard|keyboard[^.]*(?:dismiss|close|hide)")

    /** True when a rule says to close the keyboard whenever it opens. */
    fun closeKeyboard(rules: List<String>): Boolean = rules.any {
        val r = it.lowercase()
        !r.startsWith("when ") && !r.startsWith("on ") && KEYBOARD.containsMatchIn(r) && !Regex("never|don'?t|do not").containsMatchIn(r)
    }

    /** A package name the user chose for YouTube, [NOT_CHROME], or null when no rule says anything. */
    fun youtubeTarget(rules: List<String>): String? {
        for (r in rules.asReversed().filterNot { it.startsWith("WHEN ") }.map { it.lowercase() }) {
            PKG.findAll(r).map { it.value }.firstOrNull { "youtube" in it }?.let { return it }
            if ("youtube" in r && "brave" in r && !BRAVE_NO.containsMatchIn(r)) return "com.brave.browser"
            if ("youtube" in r && "chrome" in r && NEG.containsMatchIn(r)) return NOT_CHROME
        }
        return null
    }

    /** How a rule is kept: [enforced] = the phone itself follows it; otherwise only the AI is told and it may forget. */
    class Verdict(val enforced: Boolean, val how: String)

    private val ZOOM_AFTER = Regex("(?i)^(?:check )?zoom after ")
    private val SPEAK_RULE = Regex("(?i)^(?:do not |don'?t )?(?:speak|talk|reply) after ")

    fun verdict(rule: String): Verdict {
        val r = rule.trim()
        return when {
            r.startsWith("ON ") && " => " in r -> Verdict(true, "the phone does it by itself whenever that text is on the screen")
            r.startsWith("WHEN ") && " => " in r -> Verdict(true, "the phone runs it by itself as soon as you say that")
            r.startsWith("NEVER ") && neverOk(r.substring(6)) -> Verdict(true, "the phone blocks any action that contains it")
            compile(r) != null -> Verdict(true, "the phone does it by itself whenever that text is on the screen")
            ZOOM_AFTER.containsMatchIn(r) -> Verdict(true, "the phone checks the page zoom after that step")
            SPEAK_RULE.containsMatchIn(r) || QUIET_RX.containsMatchIn(r.lowercase()) -> Verdict(true, "the phone keeps quiet or speaks as the rule says")
            youtubeTarget(listOf(r)) != null -> Verdict(true, "the phone opens YouTube in that app")
            closeKeyboard(listOf(r)) -> Verdict(true, "the phone closes the keyboard when it opens")
            else -> Verdict(false, "only remembered: the AI is told about it but the phone cannot enforce it. " +
                "To make the phone enforce it, say it as \"when <text on screen> appears, tap <button>\" or \"never <action word>\".")
        }
    }

    private val NEGATIVE = Regex("(?i)\\b(?:never|not|don'?t|dont|stop|no longer|avoid|without)\\b|\\bmat\\b|\u092E\u0924|\u0928\u0939\u0940\u0902")
    private val POLARITY = setOf("never", "not", "don", "dont", "always", "stop", "longer", "avoid", "without", "must", "only", "mat", "please")

    /**
     * True when two rules are about the same thing but one forbids it and the other asks for it ("always open X in Chrome" /
     * "never open X in Chrome"). The newer rule replaces the older one, so two opposite rules never both stay in force.
     */
    fun contradicts(a: String, b: String): Boolean {
        if (NEGATIVE.containsMatchIn(a) == NEGATIVE.containsMatchIn(b)) return false
        fun w(s: String) = plain(s).split(" ").filter { it.length > 2 && it !in POLARITY }.toSet()
        val x = w(a); val y = w(b)
        if (x.isEmpty() || y.isEmpty()) return false
        return x.intersect(y).size.toDouble() / x.union(y).size >= 0.6
    }

    /** The stored rule that shares the most words with [query]; null if nothing is close. */
    fun closest(rules: List<String>, query: String): String? {
        fun words(s: String) = s.lowercase().split(Regex("[\\s,.!?\"']+")).filter { it.length > 2 && it !in setOf("the", "rule", "about", "that") }.toSet()
        rules.lastOrNull { it.equals(query, true) || it.contains(query, true) }?.let { return it }
        val q = words(query)
        if (q.isEmpty()) return null
        return rules.asReversed().map { it to words(it).count { w -> q.any { a -> w.startsWith(a) || a.startsWith(w) } } }
            .maxByOrNull { it.second }?.takeIf { it.second * 2 >= q.size }?.first
    }
}
