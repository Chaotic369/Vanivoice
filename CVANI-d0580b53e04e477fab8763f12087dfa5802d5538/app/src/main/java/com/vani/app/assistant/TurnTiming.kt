package com.vani.app.assistant

/** When Gemini Live may decide that the user has finished speaking. Pure Kotlin, so it is unit tested. */
object TurnTiming {
    data class Vad(val silenceMs: Int, val endSensitivity: String, val prefixMs: Int)

    fun of(instant: Boolean, silenceSec: Float): Vad =
        if (instant) Vad(50, "END_SENSITIVITY_HIGH", 20)
        // Gaps between words are often 100-300 ms, so a normal turn needs a clearly longer silence and a detector that is slow to say "done".
        else Vad(maxOf(700, (silenceSec * 1000).toInt()), "END_SENSITIVITY_LOW", 40)
}
