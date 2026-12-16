package com.vani.app.executor

import com.vani.app.data.Step
import com.vani.app.data.Target

/**
 * F15: the screen facts behind "is this step already done?". Every answer needs positive proof on screen; when in
 * doubt the step runs as before (except a recorded switch or a PIN, where running it blind could undo or leak something).
 */
object AlreadyDone {
    /** A replay treats a note starting with this as "nothing was done, so there is no result to check". */
    const val PREFIX = "ALREADY: "

    private fun parts(url: String): Pair<String, String> {
        val s = url.trim().replace(Regex("(?i)^https?://"), "")
        val cut = s.indexOfFirst { it == '/' || it == '?' || it == '#' }
        val host = (if (cut < 0) s else s.substring(0, cut)).lowercase().removePrefix("www.")
        val rest = (if (cut < 0) "" else s.substring(cut)).removeSuffix("/")
        return host to rest
    }

    /**
     * True when the browser's address bar shows exactly [url]. A bare site address never counts: browsers often show only
     * the site name while a deeper page is open.
     */
    fun urlOpen(root: UiNode?, url: String): Boolean {
        if (root == null) return false
        val want = parts(url)
        if (want.first.isEmpty() || want.second.isEmpty()) return false
        val bar = root.walk().firstOrNull { it.visible && Guards.AddressBar.matches(it) } ?: return false
        if (bar.focused || bar.showingHint) return false   // being typed in: it is not the page's address
        val shown = bar.text?.takeIf { it.isNotBlank() && !it.trim().contains(' ') } ?: return false
        return parts(shown) == want
    }

    /** The state of the switch a learned step points at, or null when it is not clear which switch that is. */
    fun switchState(root: UiNode?, t: Target?, size: Pair<Int, Int>): Boolean? {
        if (root == null || t == null) return null
        ToggleState.read(root, t, "", size)?.let { return it.on }
        if (t.viewId.isNullOrBlank() && t.nth == null) return null
        return NodeFinder.find(root, t, size, allowPosition = false)?.node?.checked
    }

    private val PIN_WORDS = Regex("(?i)\\b(m?pin|passcode|password|passphrase|otp|security code|enter code)\\b|पिन|पासवर्ड")

    fun pinWords(root: UiNode): Boolean =
        root.walk().any { n -> n.visible && listOfNotNull(n.text, n.contentDesc).any { PIN_WORDS.containsMatchIn(it) } }

    fun passwordField(root: UiNode): Boolean = root.walk().any { it.visible && it.editable && it.password }

    private val OK_KEY = Regex("(?i)\\s*(✓|✔|ok|okay|done|submit|confirm|enter|continue|next|verify|proceed|pay|unlock)\\s*")

    /** A digit keypad is showing and [next] is the key that would send what is typed on it. */
    fun keypadWithOk(root: UiNode, next: Target?): Boolean {
        if (listOfNotNull(next?.text, next?.contentDesc).none { OK_KEY.matches(it) }) return false
        val digits = root.walk().filter { it.visible }.flatMap { listOfNotNull(it.text, it.contentDesc).asSequence() }
            .map { it.trim() }.filter { it.length == 1 && it[0].isDigit() }.toSet()
        return digits.size >= 5
    }

    /** The next step's named target is on screen. */
    fun visible(root: UiNode, next: Target?, size: Pair<Int, Int>): Boolean =
        next != null && (!next.viewId.isNullOrBlank() || !next.text.isNullOrBlank() || !next.contentDesc.isNullOrBlank()) &&
            NodeFinder.find(root, next, size, allowPosition = false) != null

    /** The words of a button that names its own action ("Unlock editor"), for [ToggleState.wordState]. */
    fun label(step: Step): String = (step.target?.text?.takeIf { it.isNotBlank() } ?: step.target?.contentDesc).orEmpty()
}
