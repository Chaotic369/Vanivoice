package com.vani.app.executor

/** How well a name (file, folder, app) matches what the user said. Shared so files and apps are matched the same forgiving way. */
object NameMatch {
    private val NON_ALNUM = Regex("[^\\p{L}\\p{N}]+")
    private val SPOKEN = mapOf("zero" to "0", "one" to "1", "two" to "2", "three" to "3", "four" to "4", "five" to "5", "six" to "6", "seven" to "7", "eight" to "8", "nine" to "9", "ten" to "10")
    private fun words(s: String) = s.lowercase().split(NON_ALNUM).filter { it.isNotEmpty() }.map { SPOKEN[it] ?: it }
    private fun squash(s: String) = words(s).joinToString("")
    private fun stemOf(n: String) = if (n.lastIndexOf('.') > 0) n.substringBeforeLast('.') else n
    private fun lev(a: String, b: String): Int {
        if (a == b) return 0
        var prev = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            val cur = IntArray(b.length + 1); cur[0] = i
            for (j in 1..b.length) cur[j] = minOf(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + if (a[i - 1] == b[j - 1]) 0 else 1)
            prev = cur
        }
        return prev[b.length]
    }

    /** How well [name] matches what was said (0 = not at all, 100 = exactly). Case, spaces, dashes, underscores, a missing extension and spoken digits do not matter; one typo is forgiven in longer names. */
    fun score(name: String, said: String): Int {
        val q = said.trim().trim('"', '\'').lowercase()
        if (q.isEmpty()) return 0
        if (name.equals(q, true)) return 100
        val qs = squash(q); if (qs.isEmpty()) return 0
        val ns = squash(name)
        if (squash(stemOf(name)) == qs) return 90
        if (ns == qs) return 85
        val qw = words(q); val nw = words(name)
        if (qw.all { it in nw }) return 75
        if (ns.startsWith(qs)) return 70
        if (qw.all { ns.contains(it) }) return 55
        if (ns.contains(qs)) return 50
        if (qs.length >= 4) { val d = lev(squash(stemOf(name)), qs); if (d <= (if (qs.length >= 8) 2 else 1)) return 30 - d }
        return 0
    }
}
