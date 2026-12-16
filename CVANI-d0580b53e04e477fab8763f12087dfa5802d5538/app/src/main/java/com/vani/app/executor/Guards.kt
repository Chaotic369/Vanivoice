package com.vani.app.executor

import com.vani.app.data.Target

/**
 * General (not chat-specific) guards that stop the assistant from acting on a guess.
 *  - IndexGuard      "#7" must still be the same element before it is tapped (the screen may have changed since read_screen).
 *  - AmbiguityGuard  a partial text match that fits several different elements is refused instead of picking one.
 *  - FieldPicker     typing without a named field only goes into a field when there is exactly one to choose.
 *  - Honesty         every result starts with VERIFIED / UNCONFIRMED / FAILED, and only a clean one is ok=true.
 */
object Guards {
    private val WS = Regex("\\s+")
    fun norm(s: String?): String = s.orEmpty().lowercase().replace(WS, " ").trim()

    /** Short human label of a node: its text, else description, else the short view id. */
    fun labelOf(n: UiNode?): String {
        if (n == null) return "(no element)"
        val t = norm(n.text).ifEmpty { norm(n.contentDesc) }
        if (t.isNotEmpty()) return "\"" + t.take(40) + "\""
        val id = n.viewId?.substringAfter(":id/")
        return if (!id.isNullOrBlank()) "id=$id" else "(unlabelled element)"
    }

    /** Label of a text field for messages: its description or hint (never the typed content), else its id. */
    fun fieldLabel(n: UiNode?): String {
        if (n == null) return "(unknown field)"
        val d = norm(n.contentDesc); if (d.isNotEmpty()) return "\"" + d.take(40) + "\""
        if (n.showingHint) { val h = norm(n.text); if (h.isNotEmpty()) return "\"" + h.take(40) + "\"" }
        val id = n.viewId?.substringAfter(":id/")
        return if (!id.isNullOrBlank()) "id=$id" else "(unlabelled field)"
    }

    private fun visibleOnScreen(n: UiNode, w: Int, h: Int) =
        n.visible && n.bounds.r > n.bounds.l && n.bounds.b > n.bounds.t && n.bounds.r > 0 && n.bounds.l < w && n.bounds.b > 0 && n.bounds.t < h

    private fun sameLabel(n: UiNode, label: String): Boolean {
        val a = norm(n.text); val b = norm(n.contentDesc)
        val parts = if (label.contains(" · ")) label.split(" · ").map { it.trim() }.filter { it.length >= 2 } else emptyList()
        fun hit(s: String): Boolean {
            if (s.isEmpty()) return false
            if (s.contains(label) || (s.length >= 2 && label.contains(s))) return true
            return parts.isNotEmpty() && parts.any { p -> s.contains(p) || (s.length >= 2 && p.contains(s)) }
        }
        return hit(a) || hit(b)
    }

    sealed interface IndexCheck {
        /** The element is where it was; tap at its remembered position. */
        data class Same(val note: String = "") : IndexCheck
        /** The element moved; tap it at its new centre. */
        data class Moved(val cx: Int, val cy: Int) : IndexCheck
        /** The element is gone: do not tap anything. */
        data class Gone(val reason: String) : IndexCheck
    }

    object IndexGuard {
        fun check(e: IndexedNode, root: UiNode?, size: Pair<Int, Int>): IndexCheck {
            if (root == null) return IndexCheck.Same("the screen could not be re-read, the remembered position was used")
            val (w, h) = size
            val all = root.walk().filter { visibleOnScreen(it, w, h) }.toList()
            val under = all.filter { it.bounds.l <= e.cx && e.cx <= it.bounds.r && it.bounds.t <= e.cy && e.cy <= it.bounds.b }
            val hasBox = e.bounds.r > e.bounds.l && e.bounds.b > e.bounds.t
            val near = if (hasBox) all.filter {
                (it.bounds.l <= e.cx && e.cx <= it.bounds.r && it.bounds.t <= e.cy && e.cy <= it.bounds.b) ||
                    (it.bounds.cx in e.bounds.l..e.bounds.r && it.bounds.cy in e.bounds.t..e.bounds.b)
            } else under
            val label = norm(e.label)
            val id = e.target.viewId?.takeIf { it.isNotBlank() }
            fun centreOf(n: UiNode): IndexCheck.Moved { val c = n.bounds.clip(w, h); return IndexCheck.Moved(c.cx, c.cy) }
            fun atOldPlace(n: UiNode) = e.cx in n.bounds.l..n.bounds.r && e.cy in n.bounds.t..n.bounds.b
            fun placed(n: UiNode) = if (atOldPlace(n)) IndexCheck.Same() else centreOf(n)
            /** One entry per element: a wrapper and the label inside it count once. */
            fun separate(hits: List<UiNode>): List<UiNode> {
                val distinct = ArrayList<UiNode>()
                for (n in hits.sortedByDescending { it.bounds.area }) {
                    if (distinct.none { k -> n.bounds.cx in k.bounds.l..k.bounds.r && n.bounds.cy in k.bounds.t..k.bounds.b }) distinct += n
                }
                return distinct
            }
            val print = e.print
            /** Several look-alikes: only the one in the same row as before may be tapped. Null = rows cannot tell. */
            fun byRow(hits: List<UiNode>): IndexCheck? {
                if (print == null || print.near.isEmpty() || hits.size < 2) return null
                val scored = hits.map { it to print.rowScore(Fingerprint.of(it, all, h)) }
                val top = scored.maxOf { it.second }
                val best = scored.filter { it.second == top }
                return if (top >= 0.5 && best.size == 1) placed(best.first().first)
                else IndexCheck.Gone("#${e.idx} cannot be told apart from ${hits.size - 1} similar element(s)")
            }
            if (!e.editable) {
                val alike = when {
                    label.isNotEmpty() -> all.filter { norm(it.text) == label || norm(it.contentDesc) == label }
                    id != null -> all.filter { it.viewId == id }
                    else -> emptyList()
                }
                byRow(separate(alike))?.let { return it }
                // No label and no id: the shape and the row are all there is, so both must agree.
                if (label.isEmpty() && id == null && print != null) {
                    val same = all.filter { print.sameShape(it) }
                    val hits = if (print.near.isEmpty()) same.filter { atOldPlace(it) }
                        else same.filter { print.rowScore(Fingerprint.of(it, all, h)) >= 0.5 }
                    val one = separate(hits)
                    return if (one.size == 1) placed(one.first())
                    else IndexCheck.Gone("#${e.idx} has no label and could not be confirmed")
                }
            }
            return when {
                e.editable -> if (under.any { it.editable }) IndexCheck.Same()
                    else all.filter { it.editable }.let { f -> if (f.size == 1) centreOf(f.first()) else IndexCheck.Gone("the text field #${e.idx} is no longer there") }
                label.isNotEmpty() -> when {
                    near.any { sameLabel(it, label) } -> IndexCheck.Same()
                    else -> all.filter { sameLabel(it, label) }.let { hits ->
                        val exact = hits.filter { norm(it.text) == label || norm(it.contentDesc) == label }
                        val pool = exact.ifEmpty { hits }
                        val distinct = ArrayList<UiNode>()
                        for (n in pool.sortedByDescending { it.bounds.area }) {
                            if (distinct.none { k -> n.bounds.cx in k.bounds.l..k.bounds.r && n.bounds.cy in k.bounds.t..k.bounds.b }) distinct += n
                        }
                        // Moved only when it is unambiguous; two look-alikes could be a different row.
                        if (distinct.size == 1) centreOf(distinct.first())
                        else IndexCheck.Gone("#${e.idx} \"${label.take(40)}\" is no longer at that place" + if (distinct.size > 1) " and ${distinct.size} similar elements exist now" else "")
                    }
                }
                id != null -> when {
                    under.any { it.viewId == id } -> IndexCheck.Same()
                    else -> all.filter { it.viewId == id }.let { hits -> if (hits.size == 1) centreOf(hits.first()) else IndexCheck.Gone("#${e.idx} (id=${id.substringAfter(":id/")}) is no longer there") }
                }
                else -> IndexCheck.Same("the element has no label or id, so it could not be re-checked")
            }
        }
    }

    object AmbiguityGuard {
        /**
         * When [t] names text/description and NO element matches it exactly, but several different elements contain it,
         * returns their labels (the caller refuses to guess). Null when the match is clear.
         */
        fun partialCandidates(root: UiNode, t: Target, size: Pair<Int, Int>): List<UiNode>? {
            if (!t.viewId.isNullOrBlank()) return null
            val txt = norm(t.text).ifEmpty { null }; val desc = norm(t.contentDesc).ifEmpty { null }
            if (txt == null && desc == null) return null
            val (w, h) = size
            val all = root.walk().filter { visibleOnScreen(it, w, h) && !it.editable }.toList()
            val exact = all.any { (txt != null && norm(it.text) == txt) || (desc != null && norm(it.contentDesc) == desc) }
            if (exact) return null
            val hits = all.filter { (txt != null && norm(it.text).contains(txt)) || (desc != null && norm(it.contentDesc).contains(desc)) }
            // Nested nodes of the same row/card count once: drop a node whose centre lies inside an already kept one.
            val distinct = mutableListOf<UiNode>()
            for (n in hits.sortedByDescending { it.bounds.area }) {
                if (distinct.none { k -> n.bounds.cx in k.bounds.l..k.bounds.r && n.bounds.cy in k.bounds.t..k.bounds.b }) distinct += n
            }
            return if (distinct.size >= 2) distinct else null
        }
        fun message(q: String, cands: List<UiNode>): String =
            "AMBIGUOUS: ${cands.size} different elements contain \"$q\": " + cands.take(5).joinToString("; ") { labelOf(it) } +
                ". Nothing was tapped. Use tap_node with the number of the right one from the screen list, or a more exact name."
    }

    /** The browser's own URL field. Text goes there only when the step really asked for it. */
    object AddressBar {
        private val ids = listOf("url_bar", "url_field", "location_bar_edit_text", "mozac_browser_toolbar_edit_url_view", "omnibarTextInput")
        private val asked = Regex("(?i)url|address|omnibox|location.?bar")
        const val REFUSAL = "The only field I could use is the browser address bar, so nothing was typed. " +
            "The field you want is not exposed as editable: tap it first. To go to a web page use open_url."

        private val hint = Regex("(?i)search (google|or type)|type (a )?(web )?(address|url)|search or type")
        fun matches(n: UiNode): Boolean = n.viewId?.substringAfterLast('/')?.let { it in ids } == true ||
            ((n.showingHint || n.text.isNullOrBlank()) && listOfNotNull(n.text, n.contentDesc).any { hint.containsMatchIn(it) })   // Chrome's "Search Google or type URL" even when its id is hidden
        fun requested(t: Target?): Boolean =
            t != null && listOfNotNull(t.text, t.contentDesc, t.viewId).any { asked.containsMatchIn(it) }
    }

    object FieldPicker {
        sealed interface Choice {
            data class One(val node: UiNode) : Choice
            data class Many(val message: String) : Choice
            data object None : Choice
        }
        /** No field was named: the focused field wins; otherwise exactly one visible field; otherwise ask. */
        fun pick(root: UiNode, allowAddressBar: Boolean = true): Choice {
            val fields = root.walk().filter { it.editable && !it.password && it.visible && it.bounds.area > 0 &&
                (allowAddressBar || !AddressBar.matches(it)) }.toList()
            if (fields.isEmpty()) return Choice.None
            fields.firstOrNull { it.focused }?.let { return Choice.One(it) }
            if (fields.size == 1) return Choice.One(fields.first())
            return Choice.Many("AMBIGUOUS: ${fields.size} text fields are visible and none is focused (" +
                fields.take(5).joinToString(", ") { fieldLabel(it) } + "). Nothing was typed. Tap the right field first, or pass its number as index.")
        }
    }

    object Honesty {
        /** (ok, text). ok is true only for a clean result. Wording is front-loaded so it cannot be skimmed past. */
        fun finalize(note: String): Pair<Boolean, String> {
            val failed = note.startsWith("FAILED"); val unconfirmed = note.startsWith("UNCONFIRMED")
            val noEffect = note.contains("NOT confirmed")
            val ok = !(failed || unconfirmed || noEffect)
            val text = if (noEffect && !failed && !unconfirmed)
                "UNCONFIRMED: the screen did not visibly change, so this probably did NOT work. Do not tell the user it worked. $note" else note
            return ok to text
        }
        fun failure(message: String?): String {
            val m = message?.takeIf { it.isNotBlank() } ?: "the step failed"
            return if (m.startsWith("FAILED") || m.startsWith("AMBIGUOUS") || m.startsWith("UNCONFIRMED")) m else "FAILED: $m"
        }
    }
}
