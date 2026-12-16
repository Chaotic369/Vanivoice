package com.vani.app.data

/** Masks secrets before text is logged or saved. Pure Kotlin, so it is unit tested on a JVM. */
object Redact {
    const val MASK = "[hidden]"

    /** GitHub, OpenAI / Anthropic style and Google API keys. */
    private val keys = Regex(
        "(?<![A-Za-z0-9_])(?:gh[pousr]_[A-Za-z0-9]{16,}|github_pat_[A-Za-z0-9_]{20,}|sk-[A-Za-z0-9_-]{16,}|AIza[0-9A-Za-z_-]{30,})"
    )
    /** A long run of base64-like characters. No "/", so file paths are left alone. */
    private val blob = Regex("(?<![A-Za-z0-9+=_-])[A-Za-z0-9+=_-]{40,}(?![A-Za-z0-9+=_-])")
    /** "my pin is 4821", "password: hunter2", "otp 993144". Group 1 is kept. */
    private val spoken = Regex(
        "(?i)(\\b(?:upi pin|mpin|pin|otp|cvv|password|passcode)\\b(?:\\s*(?::|=)\\s*|\\s+is\\s+|\\s+(?=\\d{3})))([^\\s,;\"]+)"
    )

    fun text(s: String): String {
        var out = keys.replace(s, MASK)
        out = blob.replace(out) { m ->
            val v = m.value
            if (v.any { it.isDigit() } && v.any { it.isUpperCase() } && v.any { it.isLowerCase() }) MASK else v
        }
        return spoken.replace(out) { it.groupValues[1] + MASK }
    }

    fun has(s: String?): Boolean = s != null && text(s) != s
}
