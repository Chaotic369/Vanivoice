package com.vani.app.executor

import com.vani.app.data.StepType

/**
 * F1: fail fast when Vani itself is in front or the screen cannot be read at all.
 *
 * Two different situations, one rule: a step that has to read the screen must not wait out its whole timeout
 * (5 s per try for a tap, 4.5 s for the PIN keypad, up to 30 s for "wait until") on a screen it can never read.
 *  - **Vani in front**: the engine never drives Vani's own windows, so nothing else is readable. Decided with one cheap
 *    check and a short grace for an app switch that is still in progress.
 *  - **Unreadable**: no accessibility window at all (an app that blocks screen reading, the screen off or locked).
 *    Decided from a run of consecutive empty reads that also spans real time, so one empty frame during an app
 *    transition does not count. A normal screen costs nothing extra: the reads are the ones the wait already makes.
 *
 * Pure Kotlin, no Android classes.
 */
object ScreenReadiness {
    enum class Why { VANI_IN_FRONT, UNREADABLE }

    /** Empty reads in a row before a screen counts as unreadable ... */
    const val MIN_EMPTY_READS = 5
    /** ... and the time those empty reads must span (wall clock, not poll counting: a read itself can be slow). */
    const val MIN_EMPTY_MS = 1500L
    /** Grace for "Vani is in front" so a launch or app switch that is still in flight is not judged too early. */
    const val GRACE_MS = 300L

    /**
     * Steps that read the accessibility tree (or, for PIN and select-text, depend on it). Everything else works without
     * reading the screen: opening an app, a system action, Back, a fixed Wait, URLs, settings, variables and block markers.
     */
    fun needsScreen(type: StepType): Boolean = when (type) {
        StepType.TAP, StepType.LONG_PRESS, StepType.HOLD, StepType.SET_TEXT, StepType.ENTER_PIN,
        StepType.SCROLL, StepType.SWIPE, StepType.PINCH, StepType.SELECT_TEXT, StepType.SUBMIT,
        StepType.WAIT_UNTIL, StepType.IF_PRESENT, StepType.AI_STEP -> true
        else -> false
    }

    /** An IF condition reads the screen unless it is a variable check ("name=value"). "!text" and "text" both read it. */
    fun conditionReadsScreen(cond: String?): Boolean {
        val c = cond?.trim().orEmpty()
        if (c.isEmpty()) return false
        return !(c.contains('=') && !c.startsWith("!"))
    }

    fun message(why: Why): String = when (why) {
        Why.VANI_IN_FRONT -> "Vani is in front, so I cannot read this screen. Switch to the app you want and try again."
        Why.UNREADABLE -> "I cannot read this screen: the app may block screen reading, or the screen is off or locked. I stopped instead of waiting. Please do this step yourself."
    }

    /**
     * True when Vani is in front and stays in front through a short grace. [ownApp] is the driver's cheap check;
     * the grace is one pause and one more look, and only when the first look says "Vani".
     */
    suspend fun vaniStaysInFront(ownApp: suspend () -> Boolean, pause: suspend (Long) -> Unit, graceMs: Long = GRACE_MS): Boolean {
        if (!ownApp()) return false
        pause(graceMs)
        return ownApp()
    }

    /**
     * Counts consecutive empty screen reads. [seen] returns true once the screen has been empty for at least
     * [minReads] reads in a row AND [minMs] of wall-clock time. Any readable read starts the count again.
     */
    class NullStreak(private val minReads: Int = MIN_EMPTY_READS, private val minMs: Long = MIN_EMPTY_MS) {
        private var reads = 0
        private var since = -1L
        fun seen(readable: Boolean, nowMs: Long): Boolean {
            if (readable) { reads = 0; since = -1L; return false }
            if (since < 0L) since = nowMs
            reads++
            return reads >= minReads && nowMs - since >= minMs
        }
    }
}

/**
 * The step could not run because the screen cannot be read. Never retried and never skipped by "On error: continue":
 * every later step that reads the screen would fail the same way. [acted] is always false: nothing was done.
 */
class ScreenUnreadable(val why: ScreenReadiness.Why) : StepFailure(ScreenReadiness.message(why)) {
    val vaniInFront: Boolean get() = why == ScreenReadiness.Why.VANI_IN_FRONT
}
