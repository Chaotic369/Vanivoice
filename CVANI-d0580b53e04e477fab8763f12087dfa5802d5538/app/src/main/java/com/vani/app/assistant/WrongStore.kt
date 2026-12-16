package com.vani.app.assistant

import android.content.Context
import com.vani.app.data.AppJson
import com.vani.app.data.Redact
import kotlinx.serialization.encodeToString

/** F12: requests marked "that was wrong", kept in a small JSON file (no database change). Newest first, at most [MAX]. */
object WrongStore {
    private const val MAX = 200
    private val lock = Any()
    private fun file(c: Context) = java.io.File(c.filesDir, "flagged_wrong.json")

    fun load(c: Context): List<TurnLog.WrongFlag> = synchronized(lock) { read(c) }

    private fun read(c: Context): List<TurnLog.WrongFlag> =
        runCatching { AppJson.decodeFromString<List<TurnLog.WrongFlag>>(file(c).readText()) }
            .onFailure { keepBad(file(c)) }.getOrDefault(emptyList())

    private fun write(c: Context, l: List<TurnLog.WrongFlag>) { runCatching { file(c).writeText(AppJson.encodeToString(l)) } }

    fun ids(c: Context): List<Long> = load(c).map { it.id }

    /** Marks the request, or takes the mark back when it was already marked. Returns true when it is marked now. */
    fun toggle(c: Context, t: TurnLog.Turn, now: Long, screen: String, pkg: String, note: String = ""): Boolean = synchronized(lock) {
        val all = read(c)
        if (all.any { it.id == t.startAt }) {
            write(c, all.filter { it.id != t.startAt })
            SkillStore.flagWrong(c, t.skillId, false)
            return@synchronized false
        }
        fun r(s: String) = Redact.text(s)
        val f = TurnLog.flagFor(t, now, r(screen), pkg, r(note)).let {
            it.copy(heard = r(it.heard), understood = r(it.understood), did = it.did.map(::r), said = r(it.said))
        }
        write(c, (listOf(f) + all).take(MAX))
        SkillStore.flagWrong(c, t.skillId, true)
        true
    }

    fun delete(c: Context, id: Long) = synchronized(lock) {
        val all = read(c)
        all.firstOrNull { it.id == id }?.let { SkillStore.flagWrong(c, it.skillId, false) }
        write(c, all.filter { it.id != id })
    }

    /** Takes every mark back (the skills they counted against are restored too). */
    fun clear(c: Context) = synchronized(lock) {
        read(c).forEach { SkillStore.flagWrong(c, it.skillId, false) }
        runCatching { file(c).delete() }; Unit
    }
}
