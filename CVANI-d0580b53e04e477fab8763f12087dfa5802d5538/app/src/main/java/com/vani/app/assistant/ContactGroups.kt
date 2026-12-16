package com.vani.app.assistant

import java.io.File

/** Pure helpers for Vani's contact labels ("family") and per-contact notes. Stored in small tab-separated files; no Android classes. */
object Names {
    fun key(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
    fun clean(s: String) = s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim()
    fun last10(n: String) = n.filter(Char::isDigit).takeLast(10)

    /** "Mom, Dad and Rahul" -> [Mom, Dad, Rahul] */
    fun split(spoken: String): List<String> =
        spoken.split(Regex("\\s*(?:,|;|\\n|&|\\band\\b|\\baur\\b)\\s*", RegexOption.IGNORE_CASE)).map { it.trim() }.filter { it.isNotEmpty() }

    /** "the family group" / "Families" / "family list" -> "family" */
    fun groupKey(spoken: String): String {
        val w = key(spoken).split(' ').filter { it !in setOf("the", "group", "list", "tag", "tagged", "label", "labelled", "labeled", "everyone", "all", "my") && it.isNotEmpty() }
        return w.joinToString(" ").let { when { it.length > 4 && it.endsWith("ies") -> it.dropLast(3) + "y"; it.length > 3 && it.endsWith("s") && !it.endsWith("ss") -> it.dropLast(1); else -> it } }
    }
}

class Member(val name: String, val number: String)

/** Labels or groups for contacts: one line per member, "group<TAB>name<TAB>number". The number is optional (the phone book is used when it is empty). */
class GroupStore(private val file: File) {
    private class Row(val group: String, val label: String, val name: String, val number: String)

    private fun rows(): List<Row> = runCatching {
        if (!file.exists()) emptyList() else file.readLines().mapNotNull { l ->
            val p = l.split('\t'); if (p.size < 3 || p[1].isBlank()) null else Row(Names.groupKey(p[0]), p[0], p[1], p[2])
        }
    }.getOrDefault(emptyList())

    private fun save(r: List<Row>) { file.parentFile?.mkdirs(); file.writeText(r.joinToString("\n") { "${Names.clean(it.label)}\t${Names.clean(it.name)}\t${Names.clean(it.number)}" }) }

    /** Adds the people to the group (a new group is created). Someone already in it is not added twice. Returns the names newly added. */
    fun add(group: String, people: List<Member>): List<String> {
        val g = Names.groupKey(group); if (g.isEmpty()) return emptyList()
        val all = rows().toMutableList(); val added = ArrayList<String>()
        val label = all.firstOrNull { it.group == g }?.label ?: Names.clean(group).replaceFirstChar { it.uppercase() }
        for (p in people) {
            val nm = Names.clean(p.name); if (nm.isEmpty()) continue
            if (all.any { it.group == g && Names.key(it.name) == Names.key(nm) }) continue
            all += Row(g, label, nm, Names.clean(p.number)); added += nm
        }
        if (added.isNotEmpty()) save(all)
        return added
    }

    /** Takes people out of the group. Returns the names removed. */
    fun remove(group: String, names: List<String>): List<String> {
        val g = Names.groupKey(group); val all = rows(); val keys = names.map { Names.key(it) }
        val gone = all.filter { it.group == g && Names.key(it.name) in keys }
        if (gone.isNotEmpty()) save(all - gone.toSet())
        return gone.map { it.name }
    }

    fun delete(group: String): Int { val g = Names.groupKey(group); val all = rows(); val gone = all.filter { it.group == g }; if (gone.isNotEmpty()) save(all - gone.toSet()); return gone.size }

    fun members(group: String): List<Member> = Names.groupKey(group).let { g -> rows().filter { it.group == g }.map { Member(it.name, it.number) } }

    /** Group label -> member count, in the order the groups were made. */
    fun groups(): List<Pair<String, Int>> = rows().groupBy { it.group }.map { (_, v) -> v.first().label to v.size }

    /** Groups this person is in. */
    fun groupsOf(name: String): List<String> = rows().filter { Names.key(it.name) == Names.key(name) }.map { it.label }
}

class Note(val id: String, val key: String, val name: String, val createdAt: Long, val remindAt: Long, val text: String)

/** Notes and reminders attached to a person: "id<TAB>key<TAB>name<TAB>created<TAB>remindAt<TAB>text". remindAt 0 = just a note. */
class NoteStore(private val file: File, private val clock: () -> Long = { System.currentTimeMillis() }) {
    fun all(): List<Note> = runCatching {
        if (!file.exists()) emptyList() else file.readLines().mapNotNull { l ->
            val p = l.split('\t'); if (p.size < 6) null else Note(p[0], p[1], p[2], p[3].toLongOrNull() ?: 0, p[4].toLongOrNull() ?: 0, p.drop(5).joinToString(" "))
        }
    }.getOrDefault(emptyList())

    private fun save(l: List<Note>) { file.parentFile?.mkdirs(); file.writeText(l.joinToString("\n") { "${it.id}\t${it.key}\t${Names.clean(it.name)}\t${it.createdAt}\t${it.remindAt}\t${Names.clean(it.text)}" }) }

    fun add(name: String, text: String, remindAt: Long = 0): Note {
        val l = all(); val k = Names.key(name)
        val id = "N" + ((l.mapNotNull { it.id.removePrefix("N").toIntOrNull() }.maxOrNull() ?: 0) + 1)
        val n = Note(id, k, Names.clean(name), clock(), remindAt, Names.clean(text))
        save(l + n); return n
    }

    fun forContact(name: String): List<Note> { val k = Names.key(name); return all().filter { it.key == k }.sortedBy { it.createdAt } }

    /** Deletes notes of this person that contain [match]; an empty or "all" [match] deletes every note of theirs. Returns how many went. */
    fun remove(name: String, match: String = ""): Int {
        val k = Names.key(name); val m = match.trim().lowercase(); val l = all()
        val gone = l.filter { it.key == k && (m.isEmpty() || m == "all" || m in it.text.lowercase() || it.id.lowercase() == m) }
        if (gone.isNotEmpty()) save(l - gone.toSet())
        return gone.size
    }

    /** Reminders still to come, soonest first. */
    fun upcoming(): List<Note> = all().filter { it.remindAt > clock() }.sortedBy { it.remindAt }

    /** "remind me to call Rahul Friday" -> "Call Rahul" style text for the reminder itself. */
    fun reminderText(name: String, text: String): String {
        val t = Names.clean(text).ifEmpty { "Call" }
        return if (Names.key(t).contains(Names.key(name))) t.replaceFirstChar { it.uppercase() } else "${t.replaceFirstChar { it.uppercase() }} - $name"
    }
}
