package com.vani.app.executor

/**
 * F17: when a screenshot is taken after an action. Before, every browser / WebView step paid for a screenshot, an annotation and a
 * JPEG encode. Now a screenshot is taken only on demand:
 *  - the accessibility tree is sparse (little to read),
 *  - the last tool failed, or the model asked ([forceShot]),
 *  - the screen did not change twice in a row (the model needs to see why).
 * Never on a PIN / secure screen, and never when the model already asked for its own look ([hasLook]).
 * The F7 region check takes its own small thumbnail and is not affected. Pure Kotlin, unit tested on a JVM.
 */
object ShotPolicy {
    const val UNCHANGED_LIMIT = 2

    /** [isWeb] is accepted so callers read the same way, but a web page no longer gets a screenshot just for being web. */
    @Suppress("UNUSED_PARAMETER")
    fun wanted(sparse: Boolean, forceShot: Boolean, unchangedStreak: Int, hasLook: Boolean, pinScreen: Boolean, isWeb: Boolean): Boolean =
        !hasLook && !pinScreen && (sparse || forceShot || unchangedStreak >= UNCHANGED_LIMIT)
}
