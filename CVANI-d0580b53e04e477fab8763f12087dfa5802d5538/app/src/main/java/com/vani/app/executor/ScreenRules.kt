package com.vani.app.executor

import com.vani.app.data.Step
import com.vani.app.data.StepType

/**
 * Rules the phone follows by itself when something unexpected is on screen, written as:
 *   ON <text seen on screen> => TAP <label>      (also: BACK, HOME, WAIT <ms>, SWIPE up|down|left|right, SCROLL up|down)
 * Example: ON Rate this app => TAP Not now
 * Checked by [StepExecutor] the moment a step cannot find what it needs (a pop-up is in the way), then the step is tried again.
 * The newest matching rule wins. A rule never fires more than [MAX_FIRES] times in [WINDOW_MS] so a bad rule cannot loop forever.
 */
object ScreenRules {
    const val MAX_FIRES = 3
    const val WINDOW_MS = 15_000L

    /** Where the rules come from (set once by VaniApp). */
    @Volatile var provider: () -> List<String> = { emptyList() }

    data class Rule(val raw: String, val whenText: String, val verb: String, val arg: String)

    private val VERBS = setOf("TAP", "BACK", "HOME", "WAIT", "SWIPE", "SCROLL")

    fun parse(raw: String): Rule? {
        val r = raw.trim()
        if (!r.startsWith("ON ", ignoreCase = false) || " => " !in r) return null
        val cond = r.substring(3, r.indexOf(" => ")).trim()
        val act = r.substringAfter(" => ").trim()
        if (cond.isEmpty() || act.isEmpty()) return null
        val verb = act.substringBefore(' ').uppercase()
        if (verb !in VERBS) return null
        val arg = act.substringAfter(' ', "").trim().trim('"', '\'')
        if (verb == "TAP" && arg.isEmpty()) return null
        return Rule(r, cond.trim('"', '\''), verb, arg)
    }

    private fun partOfWord(c: Char) = Character.isLetterOrDigit(c) || Character.getType(c).let { it == Character.NON_SPACING_MARK.toInt() || it == Character.COMBINING_SPACING_MARK.toInt() }

    /** [phrase] is in [text] as whole words, so the rule "ON ok" does not fire on "Book", "Token" or "Cookies". */
    fun containsPhrase(text: String, phrase: String): Boolean {
        if (phrase.isEmpty()) return false
        var from = 0
        while (true) {
            val i = text.indexOf(phrase, from, ignoreCase = true)
            if (i < 0) return false
            val before = if (i == 0) ' ' else text[i - 1]
            val after = if (i + phrase.length >= text.length) ' ' else text[i + phrase.length]
            if ((!partOfWord(before) || !partOfWord(phrase.first())) && (!partOfWord(after) || !partOfWord(phrase.last()))) return true
            from = i + 1
        }
    }

    /** The newest rule whose text is on screen. [visible] = every text / description currently shown. */
    fun match(rules: List<String>, visible: Collection<String>): Rule? {
        if (visible.isEmpty()) return null
        for (raw in rules.asReversed()) {
            val rule = parse(raw) ?: continue
            if (visible.any { containsPhrase(it, rule.whenText) }) return rule
        }
        return null
    }

    private val ZOOM_RULE = Regex("^(?:check )?zoom after (.+?)[.!]?$", RegexOption.IGNORE_CASE)
    private val ZOOM_VERBS = listOf(
        "long press" to StepType.LONG_PRESS, "open url" to StepType.OPEN_URL, "open_url" to StepType.OPEN_URL,
        "tap" to StepType.TAP, "click" to StepType.TAP, "hold" to StepType.HOLD, "type" to StepType.SET_TEXT, "typing" to StepType.SET_TEXT,
        "write" to StepType.SET_TEXT, "writing" to StepType.SET_TEXT, "search" to StepType.WEB_SEARCH, "launch" to StepType.LAUNCH,
        "open" to StepType.OPEN_URL, "scroll" to StepType.SCROLL, "swipe" to StepType.SWIPE, "submit" to StepType.SUBMIT,
        "enter" to StepType.SUBMIT, "back" to StepType.BACK, "pinch" to StepType.PINCH,
    )

    /**
     * True when the user wrote "CHECK ZOOM AFTER <step> [words]" for this step, for example
     * "check zoom after tap Search", "check zoom after type" or "check zoom after any step".
     */
    fun zoomAfter(step: Step): Boolean = runCatching { provider() }.getOrDefault(emptyList()).any { raw ->
        val want = ZOOM_RULE.find(raw.trim().replace(Regex("\\s+"), " "))?.groupValues?.get(1)?.trim()?.lowercase() ?: return@any false
        if (want == "any" || want == "any step" || want == "every step") return@any true
        val (verb, type) = ZOOM_VERBS.firstOrNull { (v, _) -> want == v || want.startsWith("$v ") } ?: return@any false
        val words = want.removePrefix(verb).trim().trim('"', '\'')
        type == step.type && (words.isEmpty() || listOfNotNull(step.target?.text, step.target?.contentDesc, step.target?.viewId, step.value)
            .any { it.contains(words, ignoreCase = true) })
    }

    private val fired = ArrayDeque<Pair<String, Long>>()

    /** True when [rule] may fire now (not already fired [MAX_FIRES] times in the last [WINDOW_MS]). Records the fire when it says yes. */
    @Synchronized fun allow(rule: Rule, now: Long): Boolean {
        while (fired.isNotEmpty() && now - fired.first().second > WINDOW_MS) fired.removeFirst()
        if (fired.count { it.first == rule.raw } >= MAX_FIRES) return false
        fired.addLast(rule.raw to now)
        return true
    }

    @Synchronized fun reset() = fired.clear()

    /** The user's own ON rules act as soon as their text is on screen, not only after a step fails. */
    suspend fun onSight(driver: ScreenDriver) {
        val rules = runCatching { provider() }.getOrDefault(emptyList())
        if (rules.none { it.startsWith("ON ") }) return
        val root = driver.root() ?: return
        val texts = root.walk().filter { it.visible }.flatMap { sequenceOf(it.text, it.contentDesc) }.filterNotNull().toList()
        if (match(rules, texts) != null) handle(driver)
    }

    /** Buttons that only close a nag screen. Never OK / Allow / Accept / Close / Cancel: those can grant access or lose a draft. */
    private val DISMISS = setOf("not now", "no thanks", "no, thanks", "maybe later", "remind me later", "skip", "dismiss", "got it")

    private suspend fun dismissPopup(driver: ScreenDriver, root: UiNode, now: () -> Long): Boolean {
        val nodes = root.walk().filter { it.visible && it.bounds.area > 0 }.toList()
        fun label(n: UiNode) = (n.text?.takeIf { it.isNotBlank() } ?: n.contentDesc).orEmpty().trim().lowercase()
        val frozen = nodes.any { label(it).contains("isn't responding") || label(it).contains("isn\u2019t responding") }
        val hit = nodes.firstOrNull { !it.editable && (label(it) in DISMISS || (frozen && label(it) == "wait")) } ?: return false
        if (!allow(Rule("builtin:" + label(hit), label(hit), "TAP", label(hit)), now())) return false
        val done = hit.click() || driver.tapAt(hit.bounds.cx, hit.bounds.cy)
        if (done) driver.settle(300)
        return done
    }

    /** Looks at the screen and, if a rule matches, does what it says. True = something was done, so the step should be tried again. */
    suspend fun handle(driver: ScreenDriver, now: () -> Long = { System.currentTimeMillis() }): Boolean {
        val rules = runCatching { provider() }.getOrDefault(emptyList())
        val root = driver.root() ?: return false
        val texts = ArrayList<String>()
        root.walk().forEach { n -> if (n.visible) { n.text?.takeIf { it.isNotBlank() }?.let(texts::add); n.contentDesc?.takeIf { it.isNotBlank() }?.let(texts::add) } }
        val rule = match(rules, texts) ?: return dismissPopup(driver, root, now)
        if (!allow(rule, now())) return false
        val done = when (rule.verb) {
            "BACK" -> driver.back()
            "HOME" -> driver.global("home")
            "WAIT" -> { driver.pause((rule.arg.toLongOrNull() ?: 1000L).coerceIn(100L, 10_000L)); true }
            "SWIPE" -> driver.swipe(rule.arg.lowercase().ifEmpty { "up" })
            "SCROLL" -> root.walk().firstOrNull { it.scrollable && it.visible }?.scrollDir(rule.arg.lowercase().ifEmpty { "down" }) ?: driver.swipe(rule.arg.lowercase().ifEmpty { "up" })
            else -> {
                val hit = root.walk().firstOrNull { n -> n.visible && n.bounds.area > 0 && (n.text?.equals(rule.arg, true) == true || n.contentDesc?.equals(rule.arg, true) == true) }
                    ?: root.walk().firstOrNull { n -> n.visible && n.bounds.area > 0 && (n.text?.contains(rule.arg, true) == true || n.contentDesc?.contains(rule.arg, true) == true) }
                hit != null && (hit.click() || driver.tapAt(hit.bounds.cx, hit.bounds.cy))
            }
        }
        if (done) driver.settle(300)
        return done
    }
}
