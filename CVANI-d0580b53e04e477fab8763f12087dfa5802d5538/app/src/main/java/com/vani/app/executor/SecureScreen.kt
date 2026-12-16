package com.vani.app.executor

import com.vani.app.data.Target

/**
 * F24: secure-screen tree-only mode and hand-over. Payment apps block screenshots (FLAG_SECURE), so the picture comes back black or
 * one flat colour. Such a screen is "vision unavailable": no OCR, no remembered positions, only unique labels and ids from the
 * accessibility tree; when that is not enough the user does the step. The screenshot block is never worked around.
 * Pure Kotlin, unit tested on a JVM.
 */
object SecureScreen {
    const val HAND_OVER = "I cannot read this screen. Please do this step yourself."
    /** Share of sampled pixels that must be the same colour for a picture to count as blank. */
    private const val SAME = 0.995
    /** How long a skill waits for the user to do the handed-over step. */
    const val WAIT_MS = 60_000L

    /** [pixels] = ARGB samples of the app area (without status bar, navigation bar and keyboard). Black is one such colour. */
    fun uniform(pixels: IntArray): Boolean {
        if (pixels.isEmpty()) return false
        val counts = HashMap<Int, Int>()
        for (p in pixels) { val k = p and 0x00F0F0F0; counts[k] = (counts[k] ?: 0) + 1 }
        return counts.values.max() >= pixels.size * SAME
    }

    /** The ONE visible element with exactly this id, else exactly this text / description. Null when none or several. */
    fun find(root: UiNode, t: Target, screen: Pair<Int, Int>): UiNode? {
        val (w, h) = screen
        val shown = root.walk().filter { n ->
            n.visible && n.bounds.area > 0 && n.bounds.r > 0 && n.bounds.l < w && n.bounds.b > 0 && n.bounds.t < h
        }.toList()
        fun only(match: (UiNode) -> Boolean) = Occurrence.distinct(shown.filter(match))
        t.viewId?.takeIf { it.isNotBlank() }?.let { id -> only { it.viewId == id }.singleOrNull()?.let { return it } }
        for (q in listOfNotNull(t.text, t.contentDesc).filter { it.isNotBlank() }) {
            val hits = only { it.text.equals(q, true) || it.contentDescription(q) }
            if (hits.isNotEmpty()) return hits.singleOrNull()
        }
        return null
    }

    private fun UiNode.contentDescription(q: String) = contentDesc.equals(q, true)
}

/** Last screenshot verdict per app. It expires quickly, so a screen that became readable again is looked at afresh. */
object VisionState {
    const val TTL_MS = 3000L
    private data class Seen(val pkg: String, val blocked: Boolean, val at: Long)
    @Volatile private var last: Seen? = null

    fun mark(pkg: String, blocked: Boolean, nowMs: Long = System.currentTimeMillis()) { last = Seen(pkg, blocked, nowMs) }

    /** True / false from a fresh look at this app, or null when nothing recent is known. */
    fun known(pkg: String, nowMs: Long = System.currentTimeMillis()): Boolean? =
        last?.takeIf { it.pkg == pkg && nowMs - it.at in 0..TTL_MS }?.blocked
}

/** The user has to do this step. Never retried, never "self-healed", never skipped by "On error: continue". */
class HandOver(why: String, acted: Boolean = false) : StepFailure("FAILED: ${SecureScreen.HAND_OVER} $why".trim(), acted)
