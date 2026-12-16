package com.vani.app.assistant

import android.os.Build

/** Devanagari to plain Latin letters. ICU transliteration needs Android 10+; older phones keep the text as it is. */
object Roman {
    private val DEVA = Regex("[\\u0900-\\u097F]")
    private val WORDS = mapOf(
        "प्ले" to "play", "प्लै" to "play", "सॉन्ग" to "song", "सांग" to "song", "गाना" to "gaana",
        "बजाओ" to "bajao", "चलाओ" to "chalao", "करो" to "karo", "यूट्यूब" to "youtube", "ऑन" to "on",
    )

    fun of(s: String): String {
        if (!DEVA.containsMatchIn(s)) return s
        val known = s.split(" ").joinToString(" ") { WORDS[it] ?: it }
        if (Build.VERSION.SDK_INT < 29 || !DEVA.containsMatchIn(known)) return known
        return android.icu.text.Transliterator.getInstance("Devanagari-Latin; Latin-ASCII").transliterate(known)
    }
}
