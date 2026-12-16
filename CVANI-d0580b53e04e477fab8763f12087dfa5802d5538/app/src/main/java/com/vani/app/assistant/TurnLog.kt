package com.vani.app.assistant

import kotlinx.serialization.Serializable

/**
 * F12: one request seen side by side: what was HEARD, what Vani took it to mean (UNDERSTOOD) and what it DID, plus the
 * "that was wrong" record built from it. Pure Kotlin (only an annotation from kotlinx.serialization), so it is tested on a JVM.
 *
 * A request starts at a "you" entry (consecutive "you" entries are one request: the recogniser may deliver a sentence in pieces)
 * and runs until the next one. The hidden "info" entries written by F11 (`brain=...`) and by the skill runner (`skill=<id> <name>`) say who handled it.
 */
@Serializable data class LiveEntry(val at: Long, val kind: String, val text: String, val ok: Boolean = true)

object TurnLog {
    @Serializable data class Did(val at: Long, val text: String, val ok: Boolean)

    @Serializable data class Turn(
        /** Time of the first entry of the request; also its id. */
        val startAt: Long,
        val endAt: Long,
        val heard: String,
        val brain: String,
        val reason: String,
        val understood: String,
        val did: List<Did>,
        val said: String,
        val ok: Boolean,
        val skillId: Long = 0,
        val skillName: String = "",
    )

    /** A request the user marked as wrong. Stored on the phone (flagged_wrong.json); the screen is the last one Vani read, not one taken at flag time. */
    @Serializable data class WrongFlag(
        val id: Long,                 // = Turn.startAt: flagging the same request again replaces, never duplicates
        val flaggedAt: Long,
        val heard: String,
        val understood: String,
        val did: List<String>,
        val said: String,
        val brain: String,
        val screen: String,
        val screenPkg: String,
        val skillId: Long = 0,
        val skillName: String = "",
        val note: String = "",
    )

    private val BRAIN_RX = Regex("^brain=(\\S+)(?:\\s+\\(([^)]*)\\))?")
    private val SKILL_RX = Regex("^skill=(\\d+)\\s+(.*)$")

    fun turns(entries: List<LiveEntry>): List<Turn> {
        val out = ArrayList<Turn>()
        var group = ArrayList<LiveEntry>()
        fun flush() { if (group.isNotEmpty()) { out += build(group); group = ArrayList() } }
        var prevKind = ""
        for (e in entries) {
            if (e.kind == "you" && prevKind != "you") flush()
            group += e
            if (e.kind != "info") prevKind = e.kind   // hidden log lines do not split a spoken request
        }
        flush()
        return out
    }

    private fun build(g: List<LiveEntry>): Turn {
        val heard = g.filter { it.kind == "you" }.joinToString(" ") { it.text.trim() }.replace(Regex("\\s+"), " ").trim()
        var brain = ""; var reason = ""; var skillId = 0L; var skillName = ""
        for (e in g.filter { it.kind == "info" }) {
            BRAIN_RX.find(e.text)?.let { m -> if (brain.isEmpty()) { brain = m.groupValues[1]; reason = m.groupValues[2] } }
            SKILL_RX.find(e.text)?.let { m -> skillId = m.groupValues[1].toLongOrNull() ?: 0L; skillName = m.groupValues[2].trim() }
        }
        val did = g.filter { it.kind == "action" }.map { Did(it.at, it.text, it.ok) }
        val said = g.filter { it.kind == "vani" }.joinToString(" ") { it.text.trim() }.replace(Regex("\\s+"), " ").trim()
        val t = Turn(g.first().at, g.last().at, heard, brain, reason, "", did, said, did.all { it.ok }, skillId, skillName)
        return t.copy(understood = understood(t))
    }

    /** Vani's reading of the request: which brain took it and which tools it chose. */
    fun understood(t: Turn): String {
        val who = when (t.brain) { "" -> "unknown brain"; else -> t.brain } + if (t.reason.isNotBlank()) " (${t.reason})" else ""
        val tools = t.did.map { it.text.substringBefore(" · ").trim() }.filter { it.isNotEmpty() }
        return if (tools.isEmpty()) "$who: answered in words, no action" else "$who: " + tools.joinToString("; ")
    }

    /** The request that contains an entry with this time (or that starts at it). */
    fun turnAt(entries: List<LiveEntry>, at: Long): Turn? {
        val all = turns(entries)
        return all.firstOrNull { it.startAt == at } ?: all.firstOrNull { at >= it.startAt && at <= it.endAt }
    }

    /** A screen read belongs to a request when it was taken from its start up to 30 s after its last entry. */
    fun screenFits(t: Turn, screenAt: Long): Boolean = screenAt > 0 && screenAt >= t.startAt && screenAt <= t.endAt + 30_000L

    fun flagFor(t: Turn, now: Long, screen: String, screenPkg: String, note: String = ""): WrongFlag =
        WrongFlag(t.startAt, now, t.heard, t.understood, t.did.map { it.text }, t.said, t.brain, screen, screenPkg, t.skillId, t.skillName, note)

    /** For the weekly review: which brain and which skill the flagged requests have in common, most frequent first. */
    fun patterns(flags: List<WrongFlag>): List<Pair<String, Int>> {
        val c = LinkedHashMap<String, Int>()
        for (f in flags) {
            if (f.brain.isNotBlank()) c.merge("brain: ${f.brain}", 1, Int::plus)
            if (f.skillName.isNotBlank()) c.merge("skill: ${f.skillName}", 1, Int::plus)
            if (f.did.isEmpty()) c.merge("answered in words, no action", 1, Int::plus)
        }
        return c.entries.sortedByDescending { it.value }.map { it.key to it.value }
    }

    /** Plain-text report of the flagged requests (newest first) for reading or pasting somewhere. */
    fun report(flags: List<WrongFlag>): String = buildString {
        flags.sortedByDescending { it.flaggedAt }.forEach { f ->
            append("Heard: ").append(f.heard.ifBlank { "(nothing)" }).append('\n')
            append("Understood: ").append(f.understood).append('\n')
            append("Did: ").append(if (f.did.isEmpty()) "(no action)" else f.did.joinToString(" | ")).append('\n')
            if (f.said.isNotBlank()) append("Said: ").append(f.said).append('\n')
            if (f.skillName.isNotBlank()) append("Skill: ").append(f.skillName).append('\n')
            if (f.screen.isNotBlank()) append("Screen (").append(f.screenPkg.ifBlank { "?" }).append("):\n").append(f.screen).append('\n')
            append("---\n")
        }
    }.trimEnd()
}
