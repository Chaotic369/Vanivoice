package com.vani.app.git

/** What the model is told about the user's repositories. Pure, so it is unit tested. */
object RepoSummary {
    data class Info(val full: String, val private: Boolean, val pushed: String, val kb: Long)

    private fun size(kb: Long) = if (kb < 1024) "$kb KB" else "${kb / 1024} MB"
    private fun line(r: Info) = "${r.full} | ${if (r.private) "private" else "public"} | last push ${r.pushed.ifBlank { "never" }} | ${size(r.kb)}"

    fun of(all: List<Info>): String {
        if (all.isEmpty()) return ""
        val recent = all.sortedByDescending { it.pushed }
        val public = all.filter { !it.private }
        return buildString {
            append("${public.size} public, ${all.size - public.size} private.\n")
            append("Most recently pushed first:\n")
            recent.take(30).forEach { append(line(it)).append('\n') }
            append("Biggest:\n")
            all.sortedByDescending { it.kb }.take(5).forEach { append(line(it)).append('\n') }
            append("Public (newest first): ")
            append(recent.filter { !it.private }.take(30).joinToString { it.full }.ifEmpty { "none" })
        }
    }
}
