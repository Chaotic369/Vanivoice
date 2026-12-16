package com.vani.app.executor

/** Pure check (no Android) for a tap "target" that is really a piece of conversation, like "where I exactly need to". */
object TapTalk {
    private val RX = Regex(
        """^(?:exactly )?(?:where(?:ver)?|when(?:ever)?|how) (?:i|we)\b|^(?:where|what) (?:i|we) .*\b(?:need|want|have) to$""",
        RegexOption.IGNORE_CASE
    )

    fun isTalk(query: String): Boolean = RX.containsMatchIn(query.trim().replace(Regex("\\s+"), " "))
}
