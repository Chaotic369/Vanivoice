package com.vani.app.executor

/**
 * A very small grey picture (16x16) of the area around a tap, kept as hex text. It is the expected result of a web step:
 * web pages often do not update the accessibility tree, but what is on screen does change. Too small to read text from.
 */
object RegionThumb {
    const val SIDE = 16
    private const val CELL_DIFF = 24
    private const val CHANGED_CELLS = 0.12

    /** The square around (x, y), 40% of the screen width, kept inside the screen. */
    fun region(x: Int, y: Int, w: Int, h: Int): Bounds {
        val side = (w * 2 / 5).coerceIn(1, minOf(w, h).coerceAtLeast(1))
        val l = (x - side / 2).coerceIn(0, (w - side).coerceAtLeast(0))
        val t = (y - side / 2).coerceIn(0, (h - side).coerceAtLeast(0))
        return Bounds(l, t, l + side, t + side)
    }

    /** [pixels] are ARGB, row by row, already scaled to SIDE x SIDE. */
    fun encode(pixels: IntArray): String? {
        if (pixels.size != SIDE * SIDE) return null
        return pixels.joinToString("") { p ->
            val grey = (((p shr 16) and 255) * 3 + ((p shr 8) and 255) * 6 + (p and 255)) / 10
            "%02x".format(grey)
        }
    }

    private fun decode(s: String): IntArray? =
        if (s.length != SIDE * SIDE * 2) null else runCatching { IntArray(SIDE * SIDE) { s.substring(it * 2, it * 2 + 2).toInt(16) } }.getOrNull()

    /** Same picture, allowing for a cursor, a small spinner or a little noise. Unreadable input is "not the same". */
    fun same(a: String, b: String): Boolean {
        val x = decode(a) ?: return false
        val y = decode(b) ?: return false
        return x.indices.count { kotlin.math.abs(x[it] - y[it]) > CELL_DIFF } <= x.size * CHANGED_CELLS
    }
}
