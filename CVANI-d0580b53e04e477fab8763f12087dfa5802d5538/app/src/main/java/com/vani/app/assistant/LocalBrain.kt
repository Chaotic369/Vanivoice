package com.vani.app.assistant

/**
 * F11: limits of the on-device (local model) brain, fixed in one pure-Kotlin place (no Android classes).
 *  - [compactScreen]: a structured list of the relevant elements (fields first, then buttons and switches, then labelled text)
 *    cut at whole lines. Before this fix the model saw the first 450 characters of the screen text, about 8-10 elements, cut mid-line.
 *  - [compactResult]: a tool result is shortened at a sentence end and always keeps its VERIFIED / UNCONFIRMED / FAILED start.
 *  - [Turn]: step cap 8 (was 4) plus a time budget, and it stops on repeated failure or a repeated tool instead of saying "Done."
 *  - [guardReply] / [finalLine]: what is said afterwards comes from the evidence in the last result, never from the model's wording alone.
 *  - [brainLine]: one log line per request saying which brain handled it.
 */
object LocalBrain {
    const val MAX_STEPS = 8
    const val MAX_TURN_MS = 60_000L
    const val BAD_IN_A_ROW_LIMIT = 2
    const val SCREEN_CHARS = 1400
    const val SCREEN_ELEMENTS = 30
    const val RESULT_CHARS = 400
    const val FAILED_TEXT = "That did not work. I will stop here."

    enum class State { VERIFIED, ALREADY, UNCONFIRMED, FAILED, NONE }

    private val STATE_RX = Regex("^\\s*(VERIFIED|ALREADY|UNCONFIRMED|FAILED)\\b", RegexOption.IGNORE_CASE)
    private val PREFIX_RX = Regex("^\\s*(?:VERIFIED|ALREADY|UNCONFIRMED|FAILED)(?:\\s*\\([^)]*\\))?\\s*[:\\-]?\\s*", RegexOption.IGNORE_CASE)

    /** The proof level a tool result states. A plain result with ok=true is NONE (ran, but nothing was checked); ok=false is always FAILED. */
    fun state(note: String, ok: Boolean): State {
        if (!ok) return State.FAILED
        return when (STATE_RX.find(note)?.groupValues?.get(1)?.uppercase()) {
            "VERIFIED" -> State.VERIFIED
            "ALREADY" -> State.ALREADY
            "UNCONFIRMED" -> State.UNCONFIRMED
            "FAILED" -> State.FAILED
            else -> State.NONE
        }
    }

    /** The word shown to the model: a plain result that was not checked either way reads "OK" (the result text says what happened). */
    fun label(s: State) = if (s == State.NONE) "OK" else s.name

    fun isBad(s: State) = s == State.FAILED || s == State.UNCONFIRMED

    fun spoken(note: String, max: Int = 140): String = note.replace(PREFIX_RX, "").trim().replace(Regex("\\s+"), " ").take(max)

    // ------------------------------------------------------------------ tool results
    /** Shortens a tool result at a sentence end near [max]; the state word at the start is never lost. */
    fun compactResult(note: String, max: Int = RESULT_CHARS): String {
        val t = note.trim().replace(Regex("\\s+"), " ")
        if (t.length <= max) return t
        val cut = t.substring(0, max)
        val end = maxOf(cut.lastIndexOf(". "), cut.lastIndexOf("! "), cut.lastIndexOf("? "))
        return if (end >= max / 2) cut.substring(0, end + 1) else cut.trimEnd() + "…"
    }

    // ------------------------------------------------------------------ screen
    private class El(val order: Int, val prio: Int, val line: String, val key: String)

    private val POS_RX = Regex("\\s@(\\d+(?:\\.\\d+)?),(\\d+(?:\\.\\d+)?)")
    private val SIZE_RX = Regex("^\\d+(?:\\.\\d+)?x\\d+(?:\\.\\d+)?$")

    /** One element line of [com.vani.app.executor.ScreenReader] -> "role "label" flags", or null when it is not worth showing. */
    private fun element(line: String, order: Int): El? {
        if (!line.startsWith("#")) return null
        val rb = line.indexOf("] ")
        val lb = line.indexOf('[')
        if (lb < 0 || rb < 0) return null
        val role = line.substring(lb + 1, rb)
        val pos = POS_RX.findAll(line).lastOrNull() ?: return null
        val head = line.substring(rb + 2, pos.range.first)
        val tail = line.substring(pos.range.last + 1).trim()
        val label = if (head.startsWith("\"")) head.removePrefix("\"").substringBeforeLast("\"").trim() else ""
        val flags = tail.split(' ').filter { it.isNotBlank() && !SIZE_RX.matches(it) }.joinToString(",")
        val interactive = role in setOf("btn", "tap", "switch", "check", "radio", "slider")
        val prio = when {
            role == "edit" || role == "password" || flags.contains("focused") -> 0
            interactive && label.isNotEmpty() -> 1
            role == "list" -> 2
            role == "loading" -> 1
            label.isNotEmpty() && role != "img" -> 3
            label.isNotEmpty() -> 4
            else -> return null           // an unlabelled picture or box cannot be named in a tool call
        }
        val shownLabel = if (role == "password") "" else label.take(40)
        val sb = StringBuilder(role)
        if (shownLabel.isNotEmpty()) sb.append(" \"").append(shownLabel).append('"')
        if (flags.isNotEmpty()) sb.append(' ').append(flags)
        return El(order, prio, sb.toString(), "$role|${shownLabel.lowercase()}")
    }

    /**
     * Compact, structured view of a [com.vani.app.executor.ScreenReader] snapshot for the small local model.
     * Keeps the first (header) line, loading / PIN / no-window notes, then as many elements as fit by priority:
     * fields, buttons and switches, lists, labelled text. Whole lines only, in screen order, with a count of what was left out.
     */
    fun compactScreen(snapshot: String, maxChars: Int = SCREEN_CHARS, maxElements: Int = SCREEN_ELEMENTS): String {
        if (snapshot.isBlank()) return ""
        val lines = snapshot.lines()
        val header = lines.firstOrNull()?.takeIf { it.startsWith("app=") }?.take(110).orEmpty()
        val notes = lines.filter { it.startsWith("(") && (it.contains("STILL LOADING") || it.contains("PIN or password") || it.contains("no readable window", true)) }
            .map { it.take(130) }
        val els = ArrayList<El>()
        var order = 0
        for (l in lines) {
            element(l.trim(), order)?.let { els += it; order++ }
            // text found by OCR on a screen with few accessibility nodes: "label" @x,y
            if (l.startsWith("\"") && POS_RX.containsMatchIn(l)) {
                val label = l.substringBeforeLast("\" @").removePrefix("\"").trim()
                if (label.isNotEmpty()) { els += El(order, 3, "text \"${label.take(40)}\"", "text|${label.lowercase()}"); order++ }
            }
        }
        val seen = HashSet<String>()
        val unique = els.filter { seen.add(it.key) }
        var used = header.length + notes.sumOf { it.length + 1 } + 40
        val chosen = ArrayList<El>()
        for (e in unique.sortedWith(compareBy({ it.prio }, { it.order }))) {
            if (chosen.size >= maxElements) break
            if (used + e.line.length + 1 > maxChars) continue
            chosen += e; used += e.line.length + 1
        }
        val omitted = unique.size - chosen.size
        return buildString {
            if (header.isNotEmpty()) append(header).append('\n')
            notes.forEach { append(it).append('\n') }
            chosen.sortedBy { it.order }.forEach { append(it.line).append('\n') }
            if (omitted > 0) append("(+").append(omitted).append(" more elements not shown; call read_screen for all)\n")
        }.trimEnd()
    }

    // ------------------------------------------------------------------ what is said
    private val SUCCESS_CLAIM_RX = Regex(
        "\\b(done|completed?|finished|successfully|all set|worked|ho gaya|kar diya|i(?:'ve| have)?\\s+(?:opened|sent|tapped|clicked|turned|set|typed|called|saved|enabled|disabled)|it(?:'s| is)\\s+(?:open|on|off|sent|done))\\b",
        RegexOption.IGNORE_CASE)

    fun claimsSuccess(reply: String) = SUCCESS_CLAIM_RX.containsMatchIn(reply)

    /** The one sentence to say from the evidence in the last result alone. */
    fun finalLine(state: State, note: String): String = when (state) {
        State.FAILED -> FAILED_TEXT
        State.UNCONFIRMED -> "I tried it but could not confirm it worked."
        State.VERIFIED, State.ALREADY -> spoken(note).ifBlank { "Done." }
        State.NONE -> spoken(note).ifBlank { "I ran it, but I have no proof it worked." }
    }

    /** The model's own sentence after a tool: a failed result always gets the failure text; an unconfirmed one may not be worded as a success. */
    fun guardReply(reply: String, state: State?, note: String = ""): String = when (state) {
        State.FAILED -> FAILED_TEXT
        State.UNCONFIRMED -> if (claimsSuccess(reply)) finalLine(state, note) else reply
        else -> reply
    }

    /** What to say when the model asks for the same tool call twice in a row: never a bare "Done.". */
    fun repeatLine(state: State?, note: String): String = when (state) {
        null -> FAILED_TEXT
        State.FAILED -> FAILED_TEXT
        else -> "I stopped because I was repeating myself. " + finalLine(state, note)
    }

    fun badStopLine(state: State, note: String): String =
        if (state == State.FAILED) "That did not work twice, so I will stop here." else "I could not confirm that worked twice, so I will stop here."

    fun capLine(steps: Int, state: State?): String =
        "I stopped after $steps steps, so it may not be finished." + if (state != null && isBad(state)) " The last step did not work." else ""

    // ------------------------------------------------------------------ one turn
    sealed class Next {
        object Go : Next()
        class Stop(val say: String) : Next()
    }

    /** Bookkeeping for one request: steps, time, repeated tool, failures in a row. */
    class Turn(private val now: () -> Long = System::currentTimeMillis) {
        private val started = now()
        var steps = 0; private set
        var lastSig = ""; private set
        var lastState: State? = null; private set
        var lastNote = ""; private set
        private var badRun = 0

        /** Call before each model step. Stop when the step cap or the time budget is used up. */
        fun beforeStep(): Next {
            if (steps >= MAX_STEPS || now() - started > MAX_TURN_MS) return Next.Stop(capLine(steps, lastState))
            steps++
            return Next.Go
        }

        /** The model asked for [sig]. Stop when it is exactly the previous call. */
        fun onToolRequest(sig: String): Next {
            if (sig == lastSig) return Next.Stop(repeatLine(lastState, lastNote))
            lastSig = sig
            return Next.Go
        }

        /** The tool answered. Two bad results in a row end the request. */
        fun onToolResult(ok: Boolean, note: String): Next {
            val s = state(note, ok)
            lastState = s; lastNote = note
            badRun = if (isBad(s)) badRun + 1 else 0
            return if (badRun >= BAD_IN_A_ROW_LIMIT) Next.Stop(badStopLine(s, note)) else Next.Go
        }
    }

    // ------------------------------------------------------------------ log
    /** One line per request: which brain handled it and what was heard (the caller redacts and stores it). */
    fun brainLine(brain: String, reason: String, heard: String): String =
        "brain=$brain" + (if (reason.isNotBlank()) " ($reason)" else "") + " heard=\"" + heard.trim().replace(Regex("\\s+"), " ").take(120) + "\""
}
