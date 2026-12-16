package com.vani.app.assistant

/** Sound-alike matching is switched off: words are used exactly as heard. */
object Phonetics {
    fun key(@Suppress("UNUSED_PARAMETER") s: String): String = ""
    fun score(@Suppress("UNUSED_PARAMETER") a: String, @Suppress("UNUSED_PARAMETER") b: String): Double = 0.0
    fun fixWords(raw: String): String = raw
    fun fixLeading(raw: String): String = raw
}
