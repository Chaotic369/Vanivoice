package com.vani.app.executor

import java.io.File

/** One line of the call log. [type] uses Android's numbers: 1 incoming, 2 outgoing, 3 missed, 5 rejected. */
class CallRow(val number: String, val type: Int, val date: Long, val seconds: Long)

/** "Who called most this week", worked out from call-log rows. Pure Kotlin/JVM. */
object CallStats {
    const val INCOMING = 1; const val OUTGOING = 2; const val MISSED = 3; const val REJECTED = 5
    class Caller(val key: String, val number: String, val count: Int, val seconds: Long, val missed: Int)

    fun last10(n: String) = n.filter(Char::isDigit).takeLast(10)

    private fun typeOk(kind: String, t: Int) = when (kind.lowercase()) {
        "missed" -> t == MISSED
        "incoming", "received" -> t == INCOMING
        "outgoing", "dialed", "made" -> t == OUTGOING
        else -> true
    }

    /** Callers ranked by number of calls (by = "count") or by talk time (by = "duration"), counting only calls at or after [sinceMs]. Hidden numbers are grouped as one "Unknown". */
    fun top(rows: List<CallRow>, sinceMs: Long, kind: String = "all", n: Int = 5, by: String = "count"): List<Caller> {
        val groups = rows.filter { it.date >= sinceMs && typeOk(kind, it.type) }.groupBy { last10(it.number).let { k -> if (k.length < 3) "unknown" else k } }
        val callers = groups.map { (k, v) -> Caller(k, v.firstOrNull { it.number.isNotBlank() }?.number ?: "", v.size, v.sumOf { it.seconds }, v.count { it.type == MISSED }) }
        val sorted = if (by.lowercase().startsWith("dur") || by.lowercase().contains("long") || by.lowercase().contains("time")) callers.sortedWith(compareByDescending<Caller> { it.seconds }.thenByDescending { it.count })
        else callers.sortedWith(compareByDescending<Caller> { it.count }.thenByDescending { it.seconds })
        return sorted.take(n.coerceIn(1, 15))
    }

    fun dur(s: Long): String = when { s >= 3600 -> "${s / 3600} h ${(s % 3600) / 60} min"; s >= 60 -> "${s / 60} min ${s % 60} s"; else -> "$s s" }

    fun describe(l: List<Caller>, name: (String) -> String, days: Int, kind: String): String {
        if (l.isEmpty()) return "VERIFIED: no ${if (kind == "all") "" else "$kind "}calls in the last $days days."
        return "VERIFIED: in the last $days days (${if (kind == "all") "all calls" else "$kind calls"}): " +
            l.withIndex().joinToString("; ") { (i, c) -> "${i + 1}. ${if (c.key == "unknown") "Hidden or unknown number" else name(c.number)}: ${c.count} call${if (c.count == 1) "" else "s"}" + (if (c.seconds > 0) ", ${dur(c.seconds)} talking" else "") + (if (c.missed > 0) ", ${c.missed} missed" else "") }
    }

    /** Oldest time a text may have to be called "old": [olderDays] days before [now]. */
    fun cutoff(olderDays: Int, now: Long): Long = now - olderDays.coerceAtLeast(1) * 86_400_000L
}

/** Numbers Vani turns away when a call comes in. One line per number: "last10<TAB>label<TAB>time". */
class Blocklist(private val file: File) {
    class Entry(val last10: String, val label: String, val at: Long)

    fun all(): List<Entry> = runCatching {
        if (!file.exists()) emptyList() else file.readLines().mapNotNull { l -> val p = l.split('\t'); if (p.size >= 2 && p[0].isNotBlank()) Entry(p[0], p[1], p.getOrNull(2)?.toLongOrNull() ?: 0) else null }
    }.getOrDefault(emptyList())

    private fun save(l: List<Entry>) { file.parentFile?.mkdirs(); file.writeText(l.joinToString("\n") { "${it.last10}\t${it.label.replace('\t', ' ').replace('\n', ' ')}\t${it.at}" }) }

    /** False when the number has fewer than 5 digits (too short to match safely) or was already blocked. */
    fun add(number: String, label: String = "", now: Long = System.currentTimeMillis()): Boolean {
        val k = CallStats.last10(number); if (k.length < 5) return false
        val l = all(); if (l.any { it.last10 == k }) return false
        save(l + Entry(k, label.ifBlank { number }, now)); return true
    }

    fun remove(number: String): Boolean { val k = CallStats.last10(number); val l = all(); val gone = l.filter { it.last10 == k }; if (gone.isEmpty()) return false; save(l - gone.toSet()); return true }

    fun has(number: String?): Boolean { val k = CallStats.last10(number ?: ""); return k.length >= 5 && all().any { it.last10 == k } }
}
