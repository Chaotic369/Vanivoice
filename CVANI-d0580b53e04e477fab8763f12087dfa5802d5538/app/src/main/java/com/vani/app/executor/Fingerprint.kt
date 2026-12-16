package com.vani.app.executor

/**
 * What tells one element from its look-alikes: its class, its size and the labels on the same row
 * (the name beside a "Reply" button or an icon). Built from geometry, so it survives scrolling and reordering.
 */
data class Fingerprint(val cls: String, val w: Int, val h: Int, val near: Set<String>) {
    /** Same kind of element at about the same size. */
    fun sameShape(n: UiNode): Boolean {
        fun close(a: Int, b: Int) = kotlin.math.abs(a - b) <= maxOf(a, b) / 4 + 2
        return cls == shortClass(n) && close(w, n.bounds.r - n.bounds.l) && close(h, n.bounds.b - n.bounds.t)
    }

    /** 0..1: how much of the row text is shared. */
    fun rowScore(other: Fingerprint): Double {
        val all = near union other.near
        return if (all.isEmpty()) 0.0 else (near intersect other.near).size.toDouble() / all.size
    }

    companion object {
        private fun shortClass(n: UiNode) = n.className?.substringAfterLast('.').orEmpty()

        /** [all] is one walk of the tree; [screenH] keeps tall containers from taking the whole screen as their row. */
        fun of(n: UiNode, all: List<UiNode>, screenH: Int): Fingerprint {
            val b = n.bounds
            val near = LinkedHashSet<String>()
            if (b.b - b.t <= screenH / 4) for (o in all) {
                val c = o.bounds
                if (c.cy < b.t || c.cy > b.b) continue
                // Skip the element itself, its own children and the containers around it.
                if (c.cx in b.l..b.r && c.cy in b.t..b.b) continue
                if (b.cx in c.l..c.r && b.cy in c.t..c.b) continue
                val label = Guards.norm(o.text).ifEmpty { Guards.norm(o.contentDesc) }
                if (label.isNotEmpty()) near += label.take(40)
                if (near.size >= 6) break
            }
            return Fingerprint(shortClass(n), b.r - b.l, b.b - b.t, near)
        }
    }
}
