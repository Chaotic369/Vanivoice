package com.vani.app.executor

/** Counts back-to-back scroll calls in one direction, so a model that keeps scrolling gets told to stop. Resets after 20 s of no scrolling or a change of direction. */
object ScrollGuard {
    private var dir = ""; private var at = 0L; private var moves = 0; private var stuck = 0

    /** Returns how many scrolls in a row: moved scrolls when [moved], failed (end of list) attempts otherwise. */
    @Synchronized fun note(direction: String, moved: Boolean, now: Long): Int {
        if (direction != dir || now - at > 20_000L) { moves = 0; stuck = 0 }
        dir = direction; at = now
        if (moved) { stuck = 0; moves++; return moves }
        moves = 0; stuck++; return stuck
    }
}
