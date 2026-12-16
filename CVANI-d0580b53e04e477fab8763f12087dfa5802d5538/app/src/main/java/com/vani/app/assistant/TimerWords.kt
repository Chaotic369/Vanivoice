package com.vani.app.assistant

/** Spoken timer maths: how long was said, and whether it means "add to / take from the running timer" or "start a new one". Pure text, no phone calls. */
object TimerWords {
    private val HALF_AFTER = Regex("""(\d+) and a half (hours?|hrs?|minutes?|mins?)\b""")
    private val HALF_BEFORE = Regex("""\ban? (hour|minute|min) and a half\b""")
    private val HALF_OF = Regex("""\bhalf an? (hour|minute|min)\b|\bhalf (hour|minute|min)\b""")
    private val QUARTER = Regex("""\ba quarter of an hour\b|\bquarter of an hour\b|\bquarter hour\b""")
    private val ONE_UNIT = Regex("""\b(?:an?|one) (hour|minute|min|second|sec)\b""")
    private val FILLER = Regex("""(\d+(?:\.\d+)?)\s+(?:more|extra|additional)\s+""")
    private val HOURS = Regex("""(\d+(?:\.\d+)?)\s*(?:hours?|hrs?|h)\b""")
    private val MINUTES = Regex("""(\d+(?:\.\d+)?)\s*(?:minutes?|mins?|m)\b""")
    private val SECONDS = Regex("""(\d+(?:\.\d+)?)\s*(?:seconds?|secs?|s)\b""")

    private val MENTIONS_TIMER = Regex("""\b(timer|countdown|existing|current|running)\b""")
    private val NEW_TIMER = Regex("""\b(?:add|set|start|create|make|begin)\s+(?:a\s+|another\s+|new\s+|one\s+more\s+)+(?:new\s+)?(?:timer|countdown)\b""")
    private val SET_FOR = Regex("""\b(?:set|start|create|begin)\b.*\b(?:timer|countdown)\b.*\bfor\b""")
    private val EXTENDS = Regex("""\b(existing|current|running|more|another|extra|longer|extend|add|increase|lengthen|prolong|bump|push)\b""")
    private val SUB = Regex("""\b(subtract|reduce|decrease|deduct|shorten|shorter|trim|minus|less|take off|take away|knock off|cut)\b|\bremove\b.*\bfrom\b""")
    private val ADD = Regex("""\b(add|extend|increase|extra|more|another|longer|plus|push|bump|lengthen|prolong)\b""")

    private fun spoken(raw: String): String {
        var s = LocalControls.digitize(raw.lowercase())
        s = HALF_AFTER.replace(s) { "${it.groupValues[1]}.5 ${it.groupValues[2]}" }
        s = HALF_BEFORE.replace(s) { "1.5 ${it.groupValues[1]}" }
        s = QUARTER.replace(s, "15 minutes")
        s = HALF_OF.replace(s) { "0.5 " + it.groupValues[1].ifBlank { it.groupValues[2] } }
        s = ONE_UNIT.replace(s) { "1 ${it.groupValues[1]}" }
        s = FILLER.replace(s) { "${it.groupValues[1]} " }   // "30 more seconds" -> "30 seconds"
        return s
    }

    /** Total seconds said in [raw]: "2 minutes 30 seconds", "a minute", "half a minute", "one and a half hours", "thirty seconds". 0 when none. */
    fun durationSec(raw: String): Long {
        val s = spoken(raw)
        var total = 0.0
        HOURS.findAll(s).forEach { total += it.groupValues[1].toDouble() * 3600.0 }
        MINUTES.findAll(s).forEach { total += it.groupValues[1].toDouble() * 60.0 }
        SECONDS.findAll(s).forEach { total += it.groupValues[1].toDouble() }
        return Math.round(total)
    }

    /** ("add_time" | "subtract_time", seconds) when the sentence changes the running timer; null when it is not that (a new timer, or no time said). */
    fun adjust(raw: String, activeTimer: Boolean): Pair<String, Long>? {
        val s = raw.lowercase()   // the words are matched on what was said; only the length uses the number clean-up
        val sec = durationSec(raw)
        if (sec <= 0L) return null
        val about = MENTIONS_TIMER.containsMatchIn(s) || activeTimer
        if (!about) return null
        if (NEW_TIMER.containsMatchIn(s)) return null
        if (SET_FOR.containsMatchIn(s) && !EXTENDS.containsMatchIn(s)) return null   // "set a timer for 5 minutes plus 30 seconds" is one new timer
        if (SUB.containsMatchIn(s)) return "subtract_time" to sec
        if (ADD.containsMatchIn(s) || s.startsWith("add ")) return "add_time" to sec
        return null
    }

    /** "2 minutes 30 seconds", "45 seconds", "1 hour". */
    fun say(totalSec: Long): String {
        val t = totalSec.coerceAtLeast(0L)
        val h = t / 3600; val m = (t % 3600) / 60; val s = t % 60
        val parts = ArrayList<String>()
        if (h > 0) parts += "$h ${if (h == 1L) "hour" else "hours"}"
        if (m > 0) parts += "$m ${if (m == 1L) "minute" else "minutes"}"
        if (s > 0 || parts.isEmpty()) parts += "$s ${if (s == 1L) "second" else "seconds"}"
        return parts.joinToString(" ")
    }
}
