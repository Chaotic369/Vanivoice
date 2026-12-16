package com.vani.app.assistant

import android.content.Context
import com.vani.app.executor.BlackoutOverlay
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.UUID

/**
 * Shared persistent To-Do store (Everyday, Weekend Plans, Long Term + custom lists).
 * Accessed by Home UI (WebBridge), Blackout HUD (BlackoutOverlay), and voice tools (LocalLive + Gemini Live).
 */
object TodoStore {
    private val lock = Any()
    @Volatile var version: Long = 1L
        private set

    private fun file(ctx: Context) = File(ctx.filesDir, "vani_todos.json")

    private fun defaultData(): JSONObject = JSONObject().apply {
        put("lists", JSONArray().apply {
            put(JSONObject().put("id", "everyday").put("name", "My Everyday").put("builtin", true))
            put(JSONObject().put("id", "weekend").put("name", "Weekend Plans").put("builtin", true))
            put(JSONObject().put("id", "longterm").put("name", "Long Term").put("builtin", true))
        })
        put("tasks", JSONArray())
        put("version", version)
    }

    private fun loadLocked(ctx: Context): JSONObject {
        val f = file(ctx)
        val obj = if (f.exists()) runCatching { JSONObject(f.readText()) }.getOrNull() else null
        val root = obj ?: defaultData()
        val lists = root.optJSONArray("lists") ?: JSONArray().also { root.put("lists", it) }
        val builtIns = listOf("everyday" to "My Everyday", "weekend" to "Weekend Plans", "longterm" to "Long Term")
        val existingIds = HashSet<String>()
        for (i in 0 until lists.length()) lists.optJSONObject(i)?.optString("id")?.let { existingIds.add(it) }
        for ((id, name) in builtIns) {
            if (id !in existingIds) lists.put(JSONObject().put("id", id).put("name", name).put("builtin", true))
        }
        if (root.optJSONArray("tasks") == null) root.put("tasks", JSONArray())
        root.put("version", version)
        return root
    }

    private fun saveLocked(ctx: Context, root: JSONObject) {
        version++
        root.put("version", version)
        runCatching { file(ctx).writeText(root.toString()) }
        BlackoutOverlay.refreshTodos()
    }

    fun jsonString(ctx: Context): String = synchronized(lock) { loadLocked(ctx).toString() }

    fun saveFromUi(ctx: Context, rawJson: String): String = synchronized(lock) {
        val parsed = runCatching { JSONObject(rawJson) }.getOrNull() ?: return@synchronized loadLocked(ctx).toString()
        val cur = loadLocked(ctx)
        if (parsed.optJSONArray("lists") != null) cur.put("lists", parsed.getJSONArray("lists"))
        if (parsed.optJSONArray("tasks") != null) cur.put("tasks", parsed.getJSONArray("tasks"))
        saveLocked(ctx, cur)
        cur.toString()
    }

    fun toggleById(ctx: Context, id: String): String = synchronized(lock) {
        val root = loadLocked(ctx)
        val tasks = root.getJSONArray("tasks")
        for (i in 0 until tasks.length()) {
            val t = tasks.optJSONObject(i) ?: continue
            if (t.optString("id") == id) {
                t.put("done", !t.optBoolean("done", false))
                saveLocked(ctx, root)
                break
            }
        }
        root.toString()
    }

    private fun isoOf(cal: Calendar): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
    private fun fmt12(h24: Int, min: Int): String {
        val ap = if (h24 >= 12) "PM" else "AM"
        val h12 = if (h24 % 12 == 0) 12 else h24 % 12
        return "%d:%02d %s".format(Locale.US, h12, min, ap)
    }

    private fun normalizeSmartTime(raw: String): String {
        val s = raw.trim()
        if (s.isEmpty()) return ""
        val l = s.lowercase(Locale.US)
        when (l) {
            "morning", "in the morning" -> return "9:00 AM"
            "noon", "afternoon", "in the afternoon" -> return "12:00 PM"
            "evening", "in the evening" -> return "6:00 PM"
            "night", "at night", "tonight" -> return "9:00 PM"
            "midnight" -> return "12:00 AM"
        }
        Regex("^(?:in\\s+)?\\+?(\\d+)\\s*(m|min|mins|minute|minutes|h|hr|hrs|hour|hours)$").find(l)?.let { m ->
            val cal = Calendar.getInstance()
            val v = m.groupValues[1].toIntOrNull() ?: return s
            if (m.groupValues[2].startsWith("h")) cal.add(Calendar.HOUR_OF_DAY, v) else cal.add(Calendar.MINUTE, v)
            return fmt12(cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE))
        }
        Regex("^(\\d{1,2})(?::?(\\d{2}))?\\s*(a\\.?m\\.?|p\\.?m\\.?|a|p)?$").find(l)?.let { m ->
            var h = m.groupValues[1].toIntOrNull() ?: return s
            val min = m.groupValues[2].toIntOrNull() ?: 0
            val ap = m.groupValues[3]
            if (h > 23 || min > 59) return s
            if (ap.isNotEmpty()) {
                val pm = ap.startsWith("p")
                h = when {
                    h == 12 -> if (pm) 12 else 0
                    pm && h < 12 -> h + 12
                    else -> h
                }
            } else if (h in 1..6) {
                h += 12
            }
            return fmt12(h, min)
        }
        return s
    }

    private fun nextDow(targetCalDow: Int): Calendar {
        val cal = Calendar.getInstance()
        val diff = (targetCalDow - cal.get(Calendar.DAY_OF_WEEK) + 7) % 7
        cal.add(Calendar.DAY_OF_YEAR, diff)
        return cal
    }

    private fun normalizeSmartDay(raw: String): Triple<String, String, String?> {
        val q = raw.trim().lowercase(Locale.US)
        if (q.isEmpty()) return Triple("", "", null)
        if (q in setOf("today", "tonight")) return Triple("Today", isoOf(Calendar.getInstance()), null)
        if (q in setOf("tomorrow", "tmrw")) {
            val c = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 1) }
            return Triple("Tomorrow", isoOf(c), null)
        }
        if (q in setOf("everyday", "every day", "daily")) return Triple("Everyday", "", "everyday")
        if (q in setOf("weekend", "this weekend")) return Triple("Weekend", isoOf(nextDow(Calendar.SATURDAY)), "weekend")
        if (q == "next week") {
            val c = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, 7) }
            return Triple(SimpleDateFormat("EEE MMM d", Locale.US).format(c.time), isoOf(c), null)
        }
        val dows = mapOf(
            "sunday" to (Calendar.SUNDAY to "Sun"), "sun" to (Calendar.SUNDAY to "Sun"),
            "monday" to (Calendar.MONDAY to "Mon"), "mon" to (Calendar.MONDAY to "Mon"),
            "tuesday" to (Calendar.TUESDAY to "Tue"), "tue" to (Calendar.TUESDAY to "Tue"),
            "wednesday" to (Calendar.WEDNESDAY to "Wed"), "wed" to (Calendar.WEDNESDAY to "Wed"),
            "thursday" to (Calendar.THURSDAY to "Thu"), "thu" to (Calendar.THURSDAY to "Thu"),
            "friday" to (Calendar.FRIDAY to "Fri"), "fri" to (Calendar.FRIDAY to "Fri"),
            "saturday" to (Calendar.SATURDAY to "Sat"), "sat" to (Calendar.SATURDAY to "Sat")
        )
        dows[q.removePrefix("next ").removePrefix("this ").removePrefix("on ").trim()]?.let { (cdow, lbl) ->
            val c = nextDow(cdow)
            if (q.startsWith("next ") && isoOf(c) == isoOf(Calendar.getInstance())) c.add(Calendar.DAY_OF_YEAR, 7)
            val sug = if (cdow == Calendar.SATURDAY || cdow == Calendar.SUNDAY) "weekend" else null
            return Triple(lbl, isoOf(c), sug)
        }
        if (Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(q)) return Triple(q, q, null)
        return Triple(raw.trim().replaceFirstChar { it.uppercaseChar() }.take(20), "", null)
    }

    fun todayJson(ctx: Context): String = synchronized(lock) {
        val root = loadLocked(ctx)
        val tasks = root.getJSONArray("tasks")
        val today = isoOf(Calendar.getInstance())
        val pending = ArrayList<JSONObject>()
        val done = ArrayList<JSONObject>()
        for (i in 0 until tasks.length()) {
            val t = tasks.optJSONObject(i) ?: continue
            val isToday = t.optString("list", "everyday") == "everyday" || t.optString("dueDate") == today
            if (isToday) {
                if (t.optBoolean("done", false)) done.add(t) else pending.add(t)
            }
        }
        JSONArray().apply {
            pending.forEach { put(it) }
            done.forEach { put(it) }
        }.toString()
    }

    private fun slug(name: String): String =
        name.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_").trim('_').ifEmpty { "list_${System.currentTimeMillis() % 10000}" }

    private fun resolveList(root: JSONObject, raw: String, createIfMissing: Boolean): Pair<String, String> {
        val q = raw.trim().lowercase(Locale.US)
            .replace(Regex("\\b(my|the|list|tasks?|plans?|section|tab|to\\s*do)\\b"), " ")
            .replace(Regex("\\s+"), " ").trim()
        if (q.isEmpty() || q in setOf("everyday", "today", "daily", "day", "general", "home", "main")) {
            return "everyday" to "My Everyday"
        }
        if (q in setOf("weekend", "weekends", "saturday", "sunday", "sat", "sun")) {
            return "weekend" to "Weekend Plans"
        }
        if (q in setOf("long term", "longterm", "long", "future", "goals", "goal", "someday", "later")) {
            return "longterm" to "Long Term"
        }
        val lists = root.getJSONArray("lists")
        for (i in 0 until lists.length()) {
            val l = lists.optJSONObject(i) ?: continue
            val id = l.optString("id")
            val nm = l.optString("name")
            if (id.equals(q, true) || nm.equals(q, true) || nm.lowercase(Locale.US).contains(q) || q.contains(nm.lowercase(Locale.US))) {
                return id to nm
            }
        }
        if (createIfMissing) {
            val nice = raw.trim().replace(Regex("(?i)\\b(my|the|list)\\b"), "").replace(Regex("\\s+"), " ").trim()
                .replaceFirstChar { it.uppercaseChar() }.ifEmpty { "Custom" }.take(28)
            val id = slug(nice)
            lists.put(JSONObject().put("id", id).put("name", nice).put("builtin", false))
            return id to nice
        }
        return "everyday" to "My Everyday"
    }

    private fun findTaskIndex(tasks: JSONArray, query: String, listId: String? = null): Int {
        val q = query.trim().lowercase(Locale.US)
        if (q.isEmpty()) return -1
        q.toIntOrNull()?.let { n ->
            val filtered = (0 until tasks.length()).filter { idx ->
                val t = tasks.optJSONObject(idx)
                t != null && (listId == null || t.optString("list") == listId)
            }
            if (n in 1..filtered.size) return filtered[n - 1]
        }
        var partial = -1
        for (i in 0 until tasks.length()) {
            val t = tasks.optJSONObject(i) ?: continue
            if (listId != null && t.optString("list") != listId) continue
            val title = t.optString("title").lowercase(Locale.US)
            if (title == q) return i
            if (partial < 0 && (title.contains(q) || q.contains(title))) partial = i
        }
        if (partial >= 0) return partial
        val words = q.split(' ').filter { it.length >= 2 }
        var bestIdx = -1; var bestHits = 0
        for (i in 0 until tasks.length()) {
            val t = tasks.optJSONObject(i) ?: continue
            if (listId != null && t.optString("list") != listId) continue
            val title = t.optString("title").lowercase(Locale.US)
            val hits = words.count { title.contains(it) }
            if (hits > bestHits) { bestHits = hits; bestIdx = i }
        }
        return if (bestHits > 0) bestIdx else -1
    }

    fun handle(
        ctx: Context,
        op: String,
        title: String = "",
        list: String = "",
        time: String = "",
        target: String = "",
        day: String = "",
    ): String = synchronized(lock) {
        val root = loadLocked(ctx)
        val tasks = root.getJSONArray("tasks")
        val lists = root.getJSONArray("lists")
        when (op.trim().lowercase(Locale.US)) {
            "add", "create" -> {
                val clean = title.trim().take(120)
                if (clean.isEmpty()) return@synchronized "FAILED: tell me what task to add."
                val normTime = normalizeSmartTime(time)
                val (normDay, dueDate, sugList) = normalizeSmartDay(day)
                val effectiveList = list.ifBlank { sugList ?: "everyday" }
                val (listId, listName) = resolveList(root, effectiveList, createIfMissing = true)
                val finalDay = normDay.ifBlank { if (listId == "everyday") "Today" else if (listId == "weekend") "Weekend" else "" }
                val finalDue = dueDate.ifBlank { if (listId == "everyday") isoOf(Calendar.getInstance()) else if (listId == "weekend") isoOf(nextDow(Calendar.SATURDAY)) else "" }
                val item = JSONObject()
                    .put("id", UUID.randomUUID().toString().take(8))
                    .put("title", clean.replaceFirstChar { it.uppercaseChar() })
                    .put("time", normTime.take(40))
                    .put("day", finalDay)
                    .put("dueDate", finalDue)
                    .put("list", listId)
                    .put("done", false)
                    .put("at", System.currentTimeMillis())
                tasks.put(item)
                saveLocked(ctx, root)
                val whenPart = listOfNotNull(normDay.takeIf { it.isNotBlank() }, normTime.takeIf { it.isNotBlank() }).joinToString(" at ")
                val suffix = if (whenPart.isNotBlank()) " ($whenPart)" else ""
                "VERIFIED: Added \"${item.getString("title")}\"$suffix to $listName."
            }
            "done", "complete", "check", "finish" -> {
                val q = title.ifBlank { target }.trim()
                val listId = if (list.isNotBlank()) resolveList(root, list, false).first else null
                val idx = findTaskIndex(tasks, q, listId).takeIf { it >= 0 } ?: findTaskIndex(tasks, q, null)
                if (idx < 0) return@synchronized "FAILED: I couldn't find a task matching \"$q\"."
                val t = tasks.getJSONObject(idx)
                t.put("done", true)
                saveLocked(ctx, root)
                "VERIFIED: Marked \"${t.optString("title")}\" as done."
            }
            "undone", "uncheck", "reopen" -> {
                val q = title.ifBlank { target }.trim()
                val idx = findTaskIndex(tasks, q, null)
                if (idx < 0) return@synchronized "FAILED: I couldn't find a task matching \"$q\"."
                val t = tasks.getJSONObject(idx)
                t.put("done", false)
                saveLocked(ctx, root)
                "VERIFIED: Marked \"${t.optString("title")}\" as not done."
            }
            "toggle" -> {
                val q = title.ifBlank { target }.trim()
                val idx = findTaskIndex(tasks, q, null)
                if (idx < 0) return@synchronized "FAILED: I couldn't find a task matching \"$q\"."
                val t = tasks.getJSONObject(idx)
                val next = !t.optBoolean("done", false)
                t.put("done", next)
                saveLocked(ctx, root)
                "VERIFIED: Marked \"${t.optString("title")}\" as ${if (next) "done" else "pending"}."
            }
            "delete", "remove" -> {
                val q = title.ifBlank { target }.trim()
                val listId = if (list.isNotBlank()) resolveList(root, list, false).first else null
                val idx = findTaskIndex(tasks, q, listId).takeIf { it >= 0 } ?: findTaskIndex(tasks, q, null)
                if (idx < 0) return@synchronized "FAILED: I couldn't find a task matching \"$q\"."
                val removed = tasks.getJSONObject(idx).optString("title")
                tasks.remove(idx)
                saveLocked(ctx, root)
                "VERIFIED: Removed \"$removed\"."
            }
            "move" -> {
                val q = title.trim()
                val destRaw = target.ifBlank { list }.trim()
                if (q.isEmpty() || destRaw.isEmpty()) return@synchronized "FAILED: tell me which task and which list to move it to."
                val idx = findTaskIndex(tasks, q, null)
                if (idx < 0) return@synchronized "FAILED: I couldn't find a task matching \"$q\"."
                val (listId, listName) = resolveList(root, destRaw, createIfMissing = true)
                val t = tasks.getJSONObject(idx)
                t.put("list", listId)
                saveLocked(ctx, root)
                "VERIFIED: Moved \"${t.optString("title")}\" to $listName."
            }
            "clear_done", "clear_completed" -> {
                val filterId = if (list.isNotBlank() && !list.equals("all", true)) resolveList(root, list, false).first else null
                val kept = JSONArray()
                var count = 0
                for (i in 0 until tasks.length()) {
                    val t = tasks.optJSONObject(i) ?: continue
                    val hit = t.optBoolean("done", false) && (filterId == null || t.optString("list") == filterId)
                    if (hit) count++ else kept.put(t)
                }
                root.put("tasks", kept)
                saveLocked(ctx, root)
                if (count == 0) "VERIFIED: No completed tasks to clear." else "VERIFIED: Cleared $count completed task${if (count == 1) "" else "s"}."
            }
            "add_list", "create_list", "new_list" -> {
                val name = list.ifBlank { title }.trim().take(28)
                if (name.isEmpty()) return@synchronized "FAILED: tell me the list name."
                val (_, listName) = resolveList(root, name, createIfMissing = true)
                saveLocked(ctx, root)
                "VERIFIED: List \"$listName\" is ready."
            }
            "delete_list", "remove_list" -> {
                val q = list.ifBlank { title }.trim()
                val (id, name) = resolveList(root, q, createIfMissing = false)
                if (id in setOf("everyday", "weekend", "longterm")) {
                    return@synchronized "FAILED: $name is a built-in list and cannot be deleted."
                }
                val newLists = JSONArray()
                var removed = false
                for (i in 0 until lists.length()) {
                    val l = lists.optJSONObject(i) ?: continue
                    if (l.optString("id") == id) removed = true else newLists.put(l)
                }
                if (!removed) return@synchronized "FAILED: I couldn't find list \"$q\"."
                val newTasks = JSONArray()
                for (i in 0 until tasks.length()) {
                    val t = tasks.optJSONObject(i) ?: continue
                    if (t.optString("list") != id) newTasks.put(t)
                }
                root.put("lists", newLists)
                root.put("tasks", newTasks)
                saveLocked(ctx, root)
                "VERIFIED: Deleted list \"$name\"."
            }
            "list", "read", "show" -> {
                val all = list.equals("all", true)
                val (listId, listName) = if (all) "" to "All Tasks" else resolveList(root, list, false)
                val pending = ArrayList<String>()
                var doneCnt = 0
                for (i in 0 until tasks.length()) {
                    val t = tasks.optJSONObject(i) ?: continue
                    if (!all && t.optString("list", "everyday") != listId) continue
                    if (t.optBoolean("done", false)) doneCnt++
                    else {
                        val tm = t.optString("time")
                        pending.add(if (tm.isNotBlank()) "${t.optString("title")} ($tm)" else t.optString("title"))
                    }
                }
                if (pending.isEmpty() && doneCnt == 0) "VERIFIED: $listName is empty."
                else if (pending.isEmpty()) "VERIFIED: All $doneCnt tasks in $listName are done."
                else "VERIFIED: $listName (${pending.size} pending): ${pending.take(8).joinToString(", ")}."
            }
            else -> "FAILED: unknown to-do action '$op'."
        }
    }
}
