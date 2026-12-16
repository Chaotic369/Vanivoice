package com.vani.app.assistant

import java.io.File

/**
 * The last copies the user made, newest first, searchable. Kept in the app's private storage only.
 * Things that look like one-time codes are never kept, and callers must not feed it text from password fields.
 */
class ClipHistory(private val file: File?, val max: Int = 10, private val clock: () -> Long = { System.currentTimeMillis() }) {
    class Clip(val text: String, val at: Long)

    private val items = ArrayList<Clip>()
    private val lock = Any()

    init { load() }

    companion object {
        const val MAX_CHARS = 4000
        private val OTP = Regex("""^\s*\d{4,8}\s*$""")
        /** False for blank text and for one-time codes. */
        fun worthKeeping(t: String) = t.isNotBlank() && !OTP.matches(t)

        private fun esc(s: String) = s.replace("\\", "\\\\").replace("\t", "\\t").replace("\n", "\\n").replace("\r", "")
        private fun unesc(s: String): String {
            val sb = StringBuilder(); var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) { when (s[i + 1]) { 't' -> sb.append('\t'); 'n' -> sb.append('\n'); '\\' -> sb.append('\\'); else -> sb.append(s[i + 1]) }; i += 2 } else { sb.append(c); i++ }
            }
            return sb.toString()
        }
    }

    /** Remembers one copy. Returns false when it was ignored (blank, one-time code) or was already the newest. */
    fun add(text: String): Boolean = synchronized(items) {
        val t = text.take(MAX_CHARS)
        if (!worthKeeping(t)) return false
        if (items.firstOrNull()?.text == t) return false
        items.removeAll { it.text == t }
        items.add(0, Clip(t, clock()))
        while (items.size > max) items.removeAt(items.size - 1)
        save(); true
    }

    fun last(n: Int = max): List<Clip> = synchronized(items) { items.take(n.coerceIn(1, max)).toList() }

    /** Copies whose text has every word of [q] (any case), newest first. */
    fun search(q: String): List<Clip> = synchronized(items) {
        val w = q.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() && it !in setOf("the", "a", "an", "that", "i", "me", "my", "one", "thing", "text", "what", "find", "search", "show", "copied", "copy", "clipboard", "has", "with", "had", "where", "about", "containing", "contains", "mentions", "wala", "wali", "jisme") }
        if (w.isEmpty()) emptyList() else items.filter { c -> val low = c.text.lowercase(); w.all { it in low } }
    }

    /** 1 = the newest copy. */
    fun get(index: Int): Clip? = synchronized(items) { items.getOrNull(index - 1) }

    fun clear() = synchronized(items) { items.clear(); save() }

    fun speak(l: List<Clip>, now: Long = clock()): String =
        if (l.isEmpty()) "The clipboard history is empty." else l.withIndex().joinToString("\n") { (i, c) -> "${i + 1}. (${ago(now - c.at)}) " + c.text.replace(Regex("\\s+"), " ").take(120) + if (c.text.length > 120) "..." else "" }

    private fun ago(ms: Long): String { val m = (ms / 60_000).coerceAtLeast(0); return when { m < 1 -> "just now"; m < 60 -> "$m min ago"; m < 1440 -> "${m / 60} h ago"; else -> "${m / 1440} d ago" } }

    private fun load() { val f = file ?: return; runCatching { if (f.exists()) f.readLines().forEach { l -> val p = l.split('\t', limit = 2); if (p.size == 2) items.add(Clip(unesc(p[1]), p[0].toLongOrNull() ?: 0)) } } }
    private fun save() { val f = file ?: return; runCatching { f.parentFile?.mkdirs(); f.writeText(items.joinToString("\n") { "${it.at}\t${esc(it.text)}" }) } }
}

/** Decides which text an accessibility event or clipboard change really copied. Android 10+ stops background apps reading the clipboard, so the text the user had selected a moment ago is the fallback. */
object CopyCapture {
    const val SELECTION_WINDOW_MS = 15_000L
    /** [clip] = what the clipboard returned (null/blank when Android refused); [selected] = the text last selected on screen, taken at [selectedAt]. */
    fun pick(clip: String?, selected: String?, selectedAt: Long, now: Long): String? {
        if (!clip.isNullOrBlank()) return clip
        if (!selected.isNullOrBlank() && now - selectedAt in 0..SELECTION_WINDOW_MS) return selected
        return null
    }
}
