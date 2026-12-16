package com.vani.app.executor

import com.vani.app.data.Target

/**
 * F9: toggle and state awareness. A switch, checkbox, lock or mode button is never tapped blind:
 *  1. its state is read BEFORE the tap and, if it is already what was asked, nothing is tapped;
 *  2. its state is read AFTER the tap and the real state is reported (never an assumed one).
 *
 * Two kinds of control are handled:
 *  - a CHECKABLE control (switch, checkbox, toggle button): the state is its checked flag.
 *  - a WORD control (a button that names what it will do: "Lock editor" / "Unlock editor"): the state is which of the
 *    two words the screen offers. "Lock" on screen means it is unlocked now.
 * Pure Kotlin, no Android classes, so it is unit tested on a plain JVM.
 */
object ToggleState {
    private val STOP = setOf("the", "a", "an", "it", "this", "that", "my", "please", "button", "icon", "toggle", "switch", "option", "to", "of", "on", "off")

    private fun norm(s: String?) = Guards.norm(s)
    private fun tokens(s: String): List<String> = Regex("[a-z0-9]+").findAll(norm(s)).map { it.value }.toList()
    private fun compact(s: String) = norm(s).replace(Regex("[^a-z0-9]"), "")
    private fun word(s: String, w: String) = Regex("(?<![a-z0-9])" + Regex.escape(w) + "(?![a-z0-9])").containsMatchIn(norm(s))
    private fun rest(s: String, w: String): List<String> =
        tokens(norm(s).replaceFirst(Regex("(?<![a-z0-9])" + Regex.escape(w) + "(?![a-z0-9])"), " ")).filter { it !in STOP }

    private fun onScreen(n: UiNode, w: Int, h: Int) =
        n.visible && n.bounds.r > n.bounds.l && n.bounds.b > n.bounds.t && n.bounds.r > 0 && n.bounds.l < w && n.bounds.b > 0 && n.bounds.t < h

    // ---------------------------------------------------------------- CHECKABLE controls

    /** The real state of one checkable control, read from the screen. */
    data class Reading(val label: String, val on: Boolean) {
        val word get() = if (on) "ON" else "OFF"
    }

    /** The control's name as the user would say it, in quotes, for messages. */
    private fun shown(label: String, t: Target): String {
        val s = listOf(label, t.text.orEmpty(), t.contentDesc.orEmpty()).map { it.split(" · ").first().trim() }.firstOrNull { it.isNotEmpty() } ?: "the control"
        return "\"" + s.take(40) + "\""
    }

    private class Sub(val hit: UiNode?, val checks: List<UiNode>, val size: Int)
    /** True when two nodes are the same element or share a row (their vertical centres are within one element height). */
    private fun sameRow(a: UiNode, b: UiNode): Boolean {
        val tol = maxOf(b.bounds.b - b.bounds.t, a.bounds.b - a.bounds.t, 1)
        return Math.abs(a.bounds.cy - b.bounds.cy) <= tol
    }

    private class Cand(val check: UiNode, val size: Int)

    /**
     * Reads the checkable control the target points at: by its label (the switch itself, or the smallest row that holds the
     * label and exactly one switch), else by the point that is tapped. Null when there is none or it is not clear which one.
     */
    fun read(root: UiNode?, t: Target?, label: String, size: Pair<Int, Int>): Reading? {
        if (root == null || t == null) return null
        val (w, h) = size
        val names = buildList {
            for (s in listOf(label, t.text.orEmpty(), t.contentDesc.orEmpty()))
                for (p in s.split(" · ")) { val q = norm(p); if (q.length >= 2 && q !in this) add(q) }
        }
        if (names.isNotEmpty()) {
            for (exact in listOf(true, false)) {
                val cands = ArrayList<Cand>()
                var visited = 0
                fun hit(n: UiNode): Boolean {
                    val a = norm(n.text); val b = norm(n.contentDesc)
                    return names.any { q ->
                        if (exact) a == q || b == q
                        else (a.isNotEmpty() && (a.contains(q) || (a.length >= 3 && q.contains(a)))) || (b.isNotEmpty() && (b.contains(q) || (b.length >= 3 && q.contains(b))))
                    }
                }
                fun scan(n: UiNode, depth: Int): Sub {
                    if (depth > 40 || visited++ > 3000 || !onScreen(n, w, h)) return Sub(null, emptyList(), 0)
                    var hits: UiNode? = if (hit(n)) n else null
                    val checks = ArrayList<UiNode>(2)
                    if (n.checked != null) checks += n
                    var total = 1
                    for (c in n.children) {
                        val s = scan(c, depth + 1)
                        if (hits == null) hits = s.hit; total += s.size
                        for (k in s.checks) if (checks.size < 2) checks += k
                    }
                    // The label and the switch must sit in the same row, else a whole screen with one switch somewhere would count.
                    val lab = hits
                    if (lab != null && checks.size == 1 && total <= 60 && sameRow(lab, checks[0])) cands += Cand(checks[0], total)
                    return Sub(hits, checks, total)
                }
                scan(root, 0)
                // One entry per switch: the row and the switch inside it point at the same one.
                val distinct = cands.groupBy { it.check.bounds }.values.map { g -> g.minBy { it.size } }
                if (distinct.size == 1) {
                    val c = distinct.first().check
                    return Reading(shown(label, t), c.checked == true)
                }
                if (distinct.size > 1) return null   // several different switches carry that label: do not guess
            }
        }
        // No label: the switch that is under the tapped point.
        val rx = t.relX; val ry = t.relY
        if (names.isEmpty() && rx != null && ry != null) {
            val px = (rx * w).toInt(); val py = (ry * h).toInt()
            val under = root.walk().filter { it.checked != null && onScreen(it, w, h) && px in it.bounds.l..it.bounds.r && py in it.bounds.t..it.bounds.b }.toList()
            if (under.size == 1) return Reading("\"the switch\"", under.first().checked == true)
        }
        return null
    }

    // ---------------------------------------------------------------- what the user asked for

    private val ADJ = Regex("(?<![a-z])(?:turn|switch|toggle)\\s+(?:it\\s+|this\\s+)?(on|off)(?![a-z])")
    private val SPLIT = Regex("(?<![a-z])(?:turn|switch|toggle)\\s+(?:the\\s+|my\\s+)?[a-z0-9\\-]+(?:\\s+[a-z0-9\\-]+)?\\s+(on|off)(?![a-z])")
    private val ON_WORDS = Regex("(?<![a-z])(?:enable|activate|tick|chalu|on\\s+kar\\w*)(?![a-z])")
    private val OFF_WORDS = Regex("(?<![a-z])(?:disable|deactivate|untick|uncheck|band|bandh|off\\s+kar\\w*)(?![a-z])")
    private val ON_VERBS = Regex("(?<![a-z])(?:lock|mute|pin)(?![a-z])")
    private val OFF_VERBS = Regex("(?<![a-z])(?:unlock|unmute|unpin)(?![a-z])")
    private val CLAUSES = Regex("[,.;!?]|(?<![a-z])(?:and|then|aur|phir)(?![a-z])")

    private fun polarity(clause: String): Boolean? {
        val c = clause.lowercase()
        val explicit = HashSet<Boolean>()
        val adj = ADJ.findAll(c).map { it.groupValues[1] == "on" }.toSet()
        if (adj.isNotEmpty()) explicit += adj
        else SPLIT.findAll(c).forEach { explicit += it.groupValues[1] == "on" }
        if (ON_WORDS.containsMatchIn(c)) explicit += true
        if (OFF_WORDS.containsMatchIn(c)) explicit += false
        if (explicit.isNotEmpty()) return if (explicit.size == 1) explicit.first() else null
        val bare = HashSet<Boolean>()
        if (ON_VERBS.containsMatchIn(c)) bare += true
        if (OFF_VERBS.containsMatchIn(c)) bare += false
        return if (bare.size == 1) bare.first() else null
    }

    private fun overlaps(clause: String, label: String): Boolean {
        val c = tokens(clause); val l = tokens(label).filter { it.length >= 3 && it !in STOP }
        if (l.any { x -> c.any { y -> x == y || y == "un$x" || x == "un$y" } }) return true
        val lc = compact(label)
        return lc.length >= 3 && lc !in STOP && compact(clause).contains(lc)
    }

    /**
     * The state the user asked for this control ("turn off Wi-Fi" -> false), or null when the words do not say clearly.
     * Only the part of the sentence that names the control counts, so "turn on Wi-Fi and turn off Bluetooth" is read per control.
     */
    fun wanted(words: String, label: String): Boolean? {
        if (words.isBlank() || label.isBlank()) return null
        val found = HashSet<Boolean>()
        for (clause in words.lowercase().split(CLAUSES)) {
            if (clause.isBlank() || !overlaps(clause, label)) continue
            polarity(clause)?.let { found += it }
        }
        return if (found.size == 1) found.first() else null
    }

    /** Before the tap: a note when the control is already as asked (then nothing is tapped), else null. */
    fun skipNote(before: Reading, want: Boolean?): String? =
        if (want != null && before.on == want)
            "VERIFIED: ${before.label} is already ${before.word} (read from the screen). Nothing was tapped. Tell the user it was already ${before.word}."
        else null

    /** After the tap: what the screen really shows now. Starts with UNCONFIRMED when the change is not proven. */
    fun afterNote(before: Reading, now: Reading?, want: Boolean?): String = when {
        now == null -> "UNCONFIRMED: ${before.label} was ${before.word} and its state could not be read after the tap, so the result is unknown."
        now.on == before.on -> "UNCONFIRMED: ${before.label} is still ${now.word} after the tap, so it did NOT change. Do not tell the user it did."
        want != null && now.on != want -> "UNCONFIRMED: ${before.label} was ${before.word} and is now ${now.word}, not the ${if (want) "ON" else "OFF"} that was asked."
        else -> "${before.label} was ${before.word}, now ${now.word} (read from the screen)"
    }

    // ---------------------------------------------------------------- WORD controls ("Lock" / "Unlock")

    private class Opp(val a: String, val b: String, val aDone: String, val bDone: String)
    private val OPPS = listOf(
        Opp("lock", "unlock", "locked", "unlocked"),
        Opp("mute", "unmute", "muted", "unmuted"),
        Opp("pin", "unpin", "pinned", "unpinned"),
        Opp("follow", "unfollow", "followed", "unfollowed"),
        Opp("subscribe", "unsubscribe", "subscribed", "unsubscribed"),
        Opp("like", "unlike", "liked", "unliked"),
        Opp("show", "hide", "shown", "hidden"),
        Opp("enable", "disable", "enabled", "disabled"),
        Opp("expand", "collapse", "expanded", "collapsed"),
        Opp("play", "pause", "playing", "paused"),
        Opp("turn on", "turn off", "on", "off"),
    )

    /** What the screen offers for a button that names its own action. [asked]/[done]: the action asked and the state it leads to. */
    class WordState(val asked: String, val opposite: String, val done: String, val undone: String,
                    val offersAsked: Boolean, val offersOppositeSame: String?, val offersOppositeLoose: String?)

    private fun labels(root: UiNode, size: Pair<Int, Int>): List<String> {
        val (w, h) = size
        val out = ArrayList<String>()
        var visited = 0
        fun scan(n: UiNode, underClick: Boolean, depth: Int) {
            if (depth > 40 || visited++ > 3000 || !onScreen(n, w, h) || n.editable) return
            val click = underClick || n.clickable || n.longClickable || n.checked != null
            if (click) for (s in listOf(n.text, n.contentDesc)) { val x = norm(s); if (x.isNotEmpty() && x.length <= 60) out += x }
            for (c in n.children) scan(c, click, depth + 1)
        }
        scan(root, false, 0)
        return out
    }

    /** Which of the two words the query asks for, and what the screen offers. Null when the query is not that kind of button. */
    fun wordState(root: UiNode?, query: String, size: Pair<Int, Int>): WordState? {
        if (root == null) return null
        val q = norm(query)
        if (q.isEmpty() || q.length > 60) return null
        for (o in OPPS) {
            val asksA = word(q, o.a) && !word(q, o.b)
            val asksB = word(q, o.b) && !word(q, o.a)
            if (!asksA && !asksB) continue
            val asked = if (asksA) o.a else o.b; val opp = if (asksA) o.b else o.a
            val done = if (asksA) o.aDone else o.bDone; val undone = if (asksA) o.bDone else o.aDone
            val qRest = rest(q, asked)
            val all = labels(root, size)
            val offersAsked = all.any { word(it, asked) && rest(it, asked) == qRest }
            val same = all.firstOrNull { word(it, opp) && rest(it, opp) == qRest }
            val loose = if (qRest.isEmpty()) all.firstOrNull { word(it, opp) } else null
            return WordState(asked, opp, done, undone, offersAsked, same, loose)
        }
        return null
    }

    /** Before the tap: a note when the screen already shows the finished state (then nothing is tapped), else null. */
    fun skipNote(s: WordState): String? = when {
        s.offersAsked -> null
        s.offersOppositeSame != null ->
            "ALREADY: the screen offers \"${s.offersOppositeSame}\" and not \"${s.asked}\", so it is already ${s.done}. Nothing was tapped. Tell the user it was already ${s.done}."
        s.offersOppositeLoose != null ->
            "UNCONFIRMED: the screen offers \"${s.offersOppositeLoose}\" and not \"${s.asked}\", so it may already be ${s.done}. Nothing was tapped. Read the screen and check before saying so."
        else -> null
    }

    /** After the tap: the control must now offer the opposite word. */
    fun afterNote(before: WordState, now: WordState?): String = when {
        now == null -> "UNCONFIRMED: the screen could not be read after the tap, so it is not known whether it is now ${before.done}."
        !now.offersAsked && now.offersOppositeSame != null -> "now it offers \"${now.offersOppositeSame}\", so it is ${before.done} (read from the screen)"
        now.offersAsked && now.offersOppositeSame == null -> "UNCONFIRMED: the screen still offers \"${before.asked}\", so it did NOT become ${before.done}. Do not tell the user it did."
        else -> "UNCONFIRMED: the screen does not clearly show whether it is now ${before.done}. Read the screen before saying so."
    }

    /** Joins the executor's own note with the state note; an UNCONFIRMED state note goes first so it cannot be skimmed past. */
    fun join(note: String, state: String): String =
        if (state.startsWith("UNCONFIRMED") && !note.startsWith("UNCONFIRMED") && !note.startsWith("FAILED")) "$state ($note)" else "$note; $state"
}
