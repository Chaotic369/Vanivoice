package com.vani.app.assistant

/**
 * Local, model-free media commands in English, Hindi (Devanagari) and Hinglish.
 * Matches only a COMPLETE short sentence made of known words, so "play sway" or "stop the timer" never match.
 * Returns "play", "pause", "next" or "previous" (stop is pause: it can be resumed), or null.
 */
object MediaFast {
    private val FILLER = setOf("vani", "वाणी", "please", "plz", "ok", "okay", "hey", "the", "a", "now", "abhi", "अभी", "जरा", "ज़रा", "यार", "भाई",
        "song", "songs", "music", "track", "video", "audio", "gana", "gaana", "gane", "गाना", "गाने", "गीत", "म्यूजिक", "म्यूज़िक", "सॉन्ग", "ये", "यह", "इसको", "इसे",
        "it", "this", "that", "to", "तो")
    private val PLAY = setOf("play", "resume", "start", "chalu", "chalao", "chala", "chalaao", "bajao", "baja", "प्ले", "प्लै", "प्ले करो", "चालू", "चलाओ", "चला", "बजाओ", "बजा", "शुरू", "शुरु", "करो", "कर", "दो", "karo", "kar", "do")
    private val PAUSE = setOf("pause", "stop", "halt", "ruko", "roko", "rok", "band", "बंद", "बन्द", "स्टॉप", "स्टाप", "पॉज", "पॉज़", "पाउज", "रुको", "रोको", "रोक", "रुक", "ruk")
    private val NEXT = setOf("next", "skip", "agla", "अगला", "नेक्स्ट", "स्किप")
    private val PREV = setOf("previous", "prev", "pichla", "पिछला", "प्रीवियस", "प्रिवियस", "back", "पीछे")
    private val GLUE = setOf("karo", "kar", "do", "करो", "कर", "दो", "ko", "को")

    private fun words(s: String) = s.lowercase()
        .replace(Regex("[\\p{P}\\p{S}]+"), " ").replace(Regex("\\s+"), " ").trim()
        .split(" ").filter { it.isNotEmpty() }

    fun parse(said: String): String? {
        val w = words(said).filterNot { it in FILLER }
        if (w.isEmpty() || w.size > 3) return null
        // every remaining word must be a control word or a glue word ("karo", "दो"), and there must be exactly one verb kind
        val kinds = HashSet<String>()
        for (x in w) when {
            x in NEXT -> kinds += "next"
            x in PREV -> kinds += "previous"
            x in PAUSE -> kinds += "pause"
            x in PLAY && x !in GLUE -> kinds += "play"
            x in GLUE -> {}
            else -> return null
        }
        // "back" alone is the Back button, not "previous song"
        if (kinds == setOf("previous") && w.all { it == "back" || it == "पीछे" }) return null
        return kinds.singleOrNull()
    }
}
