package com.vani.app.executor

import java.io.File

/**
 * Auto-organizer rules: "when a PDF lands in Downloads, move it to Documents".
 * [from] and [to] are folders relative to the phone storage root (for example "Download", "Documents/PDFs").
 * Pure Kotlin/JVM; the Android side only calls [Organizer.apply] when a watched folder changes.
 */
data class OrgRule(val id: String, val pattern: String, val from: String, val to: String, val action: String = "move", val enabled: Boolean = true) {
    fun describe() = "$id: ${if (action == "copy") "copy" else "move"} $pattern from $from to $to" + if (enabled) "" else " (off)"

    companion object {
        private val GROUPS = mapOf(
            "pdf" to "*.pdf", "pdfs" to "*.pdf", "apk" to "*.apk", "apks" to "*.apk", "zip" to "*.zip,*.rar,*.7z", "zips" to "*.zip,*.rar,*.7z", "archives" to "*.zip,*.rar,*.7z",
            "image" to "*.jpg,*.jpeg,*.png,*.webp,*.heic,*.gif", "images" to "*.jpg,*.jpeg,*.png,*.webp,*.heic,*.gif", "photo" to "*.jpg,*.jpeg,*.png,*.webp,*.heic", "photos" to "*.jpg,*.jpeg,*.png,*.webp,*.heic",
            "picture" to "*.jpg,*.jpeg,*.png,*.webp,*.heic", "pictures" to "*.jpg,*.jpeg,*.png,*.webp,*.heic",
            "video" to "*.mp4,*.mkv,*.webm,*.mov,*.3gp", "videos" to "*.mp4,*.mkv,*.webm,*.mov,*.3gp", "music" to "*.mp3,*.m4a,*.wav,*.flac,*.ogg,*.aac", "audio" to "*.mp3,*.m4a,*.wav,*.flac,*.ogg,*.aac", "songs" to "*.mp3,*.m4a,*.wav,*.flac,*.ogg,*.aac",
            "document" to "*.pdf,*.doc,*.docx,*.xls,*.xlsx,*.ppt,*.pptx,*.txt,*.odt", "documents" to "*.pdf,*.doc,*.docx,*.xls,*.xlsx,*.ppt,*.pptx,*.txt,*.odt", "docs" to "*.pdf,*.doc,*.docx,*.xls,*.xlsx,*.ppt,*.pptx,*.txt,*.odt",
            "word" to "*.doc,*.docx", "excel" to "*.xls,*.xlsx,*.csv", "spreadsheets" to "*.xls,*.xlsx,*.csv", "powerpoint" to "*.ppt,*.pptx", "presentations" to "*.ppt,*.pptx", "text" to "*.txt", "ebooks" to "*.epub,*.mobi")

        /** What the user said ("PDFs", "pdf", "*.pdf", "invoice", "images") -> comma-separated wildcards. */
        fun normalizePattern(spoken: String): String {
            val s = spoken.trim().trim('"', '\'').lowercase()
            if (s.isEmpty()) return ""
            if ('*' in s || '?' in s) return s.replace(" ", "")
            GROUPS[s]?.let { return it }
            val parts = s.split(Regex("\\s*(?:,|/| or | and )\\s*")).filter { it.isNotEmpty() }
            if (parts.size > 1) return parts.joinToString(",") { normalizePattern(it) }
            if (s.startsWith(".") && s.length in 2..6) return "*$s"
            if (Regex("[a-z0-9]{2,5}").matches(s) && s != "bill" && s != "name") return "*.$s"
            return "*$s*"
        }
    }
}

/** The rules, kept in a small tab-separated file (one line per rule) so they survive restarts. */
class OrgRuleStore(private val file: File) {
    private fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()

    fun load(): List<OrgRule> = runCatching {
        if (!file.exists()) emptyList() else file.readLines().mapNotNull { l ->
            val p = l.split('\t'); if (p.size < 6 || p[0].isBlank()) null else OrgRule(p[0], p[1], p[2], p[3], p[4], p[5] == "1")
        }
    }.getOrDefault(emptyList())

    private fun save(l: List<OrgRule>) { file.parentFile?.mkdirs(); file.writeText(l.joinToString("\n") { listOf(it.id, it.pattern, it.from, it.to, it.action, if (it.enabled) "1" else "0").joinToString("\t") { s -> clean(s) } }) }

    /** Adds a rule; an identical one (same pattern, folders and action) is not added twice. */
    fun add(pattern: String, from: String, to: String, action: String = "move"): OrgRule {
        val all = load()
        all.firstOrNull { it.pattern == pattern && it.from == from && it.to == to && it.action == action }?.let { return if (it.enabled) it else it.copy(enabled = true).also { r -> save(all.map { x -> if (x.id == r.id) r else x }) } }
        val id = "R" + ((all.mapNotNull { it.id.removePrefix("R").toIntOrNull() }.maxOrNull() ?: 0) + 1)
        val r = OrgRule(id, clean(pattern), clean(from), clean(to), if (action == "copy") "copy" else "move")
        save(all + r); return r
    }

    /** Removes by rule id ("R2"), or every rule whose pattern, source or destination contains [q]. */
    fun remove(q: String): List<OrgRule> {
        val s = q.trim().lowercase(); if (s.isEmpty()) return emptyList()
        val all = load()
        val gone = all.filter { it.id.lowercase() == s || (s != "all" && (s in it.pattern.lowercase() || s in it.from.lowercase() || s in it.to.lowercase())) || s == "all" }
        if (gone.isNotEmpty()) save(all - gone.toSet())
        return gone
    }

    fun setEnabled(q: String, on: Boolean): Int {
        val s = q.trim().lowercase(); val all = load()
        val hit = all.filter { it.id.lowercase() == s || s == "all" || s in it.pattern.lowercase() }
        if (hit.isNotEmpty()) save(all.map { if (it in hit) it.copy(enabled = on) else it })
        return hit.size
    }
}

class OrganizerRun(val moved: List<String>, val failed: List<String>, val pending: Int)

class Organizer(private val fo: FileOps, private val root: File) {
    companion object {
        private val PARTIAL = listOf(".crdownload", ".part", ".tmp", ".download", ".partial", ".temp", ".opdownload")
        fun matches(rule: OrgRule, f: File): Boolean =
            rule.pattern.split(',').map { it.trim() }.filter { it.isNotEmpty() }.any { FileOps.glob(it).containsMatchIn(f.name) }
        fun isPartial(f: File) = f.name.startsWith(".") || PARTIAL.any { f.name.lowercase().endsWith(it) }
    }

    /**
     * One pass over every enabled rule. Only the top of the source folder is looked at (so a destination inside the source cannot loop),
     * and a file is left alone until it has stopped changing for [settleMs] (a download in progress). [pending] counts files still settling.
     */
    fun apply(rules: List<OrgRule>, now: Long = System.currentTimeMillis(), settleMs: Long = 15_000): OrganizerRun {
        val moved = ArrayList<String>(); val failed = ArrayList<String>(); var pending = 0
        for (r in rules.filter { it.enabled }) {
            val src = File(root, r.from)
            if (!src.isDirectory || r.from == r.to) continue
            val files = (src.listFiles() ?: continue).filter { it.isFile && !isPartial(it) && matches(r, it) }
            if (files.isEmpty()) continue
            val dest = try { fo.dirFor(r.to, create = true) } catch (e: Exception) { failed += "${r.id}: ${e.message}"; continue }
            for (f in files) {
                if (now - f.lastModified() < settleMs) { pending++; continue }
                try {
                    if (r.action == "copy") { if (copyOnce(f, dest)) moved += "${f.name} -> ${r.to}" } else { fo.move(f, dest); moved += "${f.name} -> ${r.to}" }
                } catch (e: Exception) { failed += "${f.name}: ${e.message}" }
            }
        }
        return OrganizerRun(moved, failed, pending)
    }

    // a copy rule must not copy the same file again on every pass
    private fun copyOnce(f: File, dest: File): Boolean {
        val same = File(dest, f.name)
        if (same.exists() && same.length() == f.length()) return false
        fo.copy(f, dest); return true
    }
}
