package com.vani.app.data

/** Pure check (no Android). A GitHub token must never sit in the PIN/password slot: type_password would type it into a lock screen or UPI field. */
object GitToken {
    private val RX = Regex("(?<![A-Za-z0-9_])(?:gh[pousr]_[A-Za-z0-9]{16,}|github_pat_[A-Za-z0-9_]{20,})")
    fun find(text: String?): String? = text?.let { RX.find(it)?.value }
}
