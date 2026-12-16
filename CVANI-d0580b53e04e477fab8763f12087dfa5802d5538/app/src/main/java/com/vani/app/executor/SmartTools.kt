package com.vani.app.executor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.CallLog
import android.provider.Settings
import com.vani.app.VaniApp
import com.vani.app.assistant.ClipHistory
import com.vani.app.assistant.ContactBook
import com.vani.app.assistant.ContactMatch
import com.vani.app.assistant.GroupStore
import com.vani.app.assistant.Member
import com.vani.app.assistant.Messaging
import com.vani.app.assistant.Names
import com.vani.app.assistant.NoteStore
import kotlinx.coroutines.delay
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Small private files for the smart tools (groups, notes, rules, blocklist, clipboard history). */
object SmartStores {
    private fun dir(c: Context) = File(c.applicationContext.filesDir, "smart").also { it.mkdirs() }
    fun groups(c: Context) = GroupStore(File(dir(c), "groups.tsv"))
    fun notes(c: Context) = NoteStore(File(dir(c), "contact_notes.tsv"))
    fun rules(c: Context) = OrgRuleStore(File(dir(c), "organizer_rules.tsv"))
    fun blocklist(c: Context) = Blocklist(File(dir(c), "blocklist.tsv"))
    @Volatile private var clip: ClipHistory? = null
    fun clips(c: Context): ClipHistory = clip ?: synchronized(this) { clip ?: ClipHistory(File(dir(c), "clip_history.tsv")).also { clip = it } }
}

/**
 * Voice tools 2-10: smart_cleanup, photos, file_search, organizer, contact_groups, contact_notes, clipboard_history,
 * app_control, call_stats, block_number, delete_texts. Triggers.kt hands every one of them to [run].
 * Results start VERIFIED / UNCONFIRMED / NOT DONE YET / FAILED, like the other phone tools.
 */
object SmartTools {
    val NAMES = setOf("smart_cleanup", "photos", "file_search", "organizer", "contact_groups", "contact_notes", "clipboard_history", "app_control", "call_stats", "block_number", "delete_texts")

    suspend fun run(app: VaniApp, tool: String, a: (String) -> String): String = try {
        when (tool) {
            "smart_cleanup" -> cleanup(app, a)
            "photos" -> photos(app, a)
            "file_search" -> fileSearch(app, a)
            "organizer" -> organizer(app, a)
            "contact_groups" -> groups(app, a)
            "contact_notes" -> notes(app, a)
            "clipboard_history" -> clipboard(app, a)
            "app_control" -> appControl(app, a)
            "call_stats" -> callStats(app, a)
            "block_number" -> blockNumber(app, a)
            "delete_texts" -> deleteTexts(app, a)
            else -> throw StepFailure("FAILED: unknown tool $tool.")
        }
    } catch (e: FileFailure) { throw StepFailure(e.message ?: "FAILED") }

    private fun conf(a: (String) -> String) = a("confirmed").equals("true", true)
    private fun int(s: String, d: Int) = s.trim().toIntOrNull() ?: d
    private fun op(a: (String) -> String, d: String) = a("op").lowercase().trim().ifBlank { d }
    private fun fmt(ms: Long) = SimpleDateFormat("EEE d MMM, h:mm a", Locale.getDefault()).format(Date(ms))

    /** A saved contact's name and number: Vani's own contact book first, then the phone's contacts. */
    private suspend fun lookup(app: VaniApp, name: String): Pair<String, String>? {
        if (name.isBlank()) return null
        ContactBook.findContact(app, name)?.let { b -> if (b.number.isNotBlank()) return b.name to b.number }
        ContactMatch.find(name, app.repo.peopleNow())?.let { h -> return h.name to h.number }
        return null
    }

    // ------------------------------------------------------------------ 2. smart cleanup
    private fun cleanup(app: VaniApp, a: (String) -> String): String {
        val fo = FileTools.ops(app); val sm = SmartFiles(fo, fo.root)
        val mb = a("big_mb").trim().toDoubleOrNull() ?: 100.0
        val plan = sm.plan(int(a("apk_days"), 7), mb)
        val o = op(a, "scan")
        if (o == "run" || o == "clean" || o == "do") {
            if (plan.isEmpty) return sm.describe(plan, mb)
            if (!conf(a)) return "NOT DONE YET. CONFIRM first: " + sm.describe(plan, mb) + " Tell the user exactly this, and only after they say yes call again with op=run and confirmed=true. Everything goes to the Vani trash and can be restored."
            return sm.run(plan)
        }
        return "SCAN ONLY, nothing was deleted. " + sm.describe(plan, mb) + (if (plan.isEmpty) "" else " Ask the user whether to clean it up.")
    }

    // ------------------------------------------------------------------ 5. photos and screenshots
    private suspend fun photos(app: VaniApp, a: (String) -> String): String {
        val fo = FileTools.ops(app); val sm = SmartFiles(fo, fo.root)
        val kind = a("kind").ifBlank { "photo" }
        val n = int(a("count"), 3)
        return when (val o = op(a, "latest")) {
            "latest", "list", "recent" -> {
                val l = sm.latest(kind, n)
                if (l.isEmpty()) "No ${kind}s found." else "VERIFIED: newest ${kind}s: " + l.joinToString("; ") { fo.displayPath(it) + " (" + FileOps.human(it.length()) + ")" }
            }
            "send", "share" -> {
                val l = sm.latest(kind, n); if (l.isEmpty()) throw StepFailure("FAILED: no ${kind}s found.")
                val who = a("contact").trim(); val appName = a("app").lowercase().trim().ifBlank { if (who.isNotBlank()) "whatsapp" else "" }
                if (who.isNotBlank() && appName == "whatsapp" && l.size == 1) {
                    val wa = Messaging.whatsappPkg(app); val r = Messaging.resolve(app, who)
                    if (wa != null && r != null) {
                        Messaging.launchFile(app, wa, FileTools.uri(app, l[0]), FileTools.mime(l[0]), r.second, "")
                        return "UNCONFIRMED: opened WhatsApp with ${l[0].name} for ${r.first}. Now tap send, then check the screen."
                    }
                }
                FileTools.shareFiles(app, l, appName) + (if (who.isNotBlank() && l.size > 1) " Pick $who in the list." else "")
            }
            "rename_screenshots", "rename" -> renameShots(sm)
            "move_screenshots", "move" -> moveShots(fo, sm, a("to"))
            "organize_screenshots", "tidy" -> renameShots(sm) + "\n" + moveShots(fo, sm, a("to"))
            else -> throw StepFailure("FAILED: photos op must be latest, send, rename_screenshots, move_screenshots or organize_screenshots (got $o).")
        }
    }

    private fun renameShots(sm: SmartFiles): String {
        val dirs = sm.screenshotFolders(); if (dirs.isEmpty()) throw StepFailure("FAILED: I found no screenshot folder on this phone.")
        val done = dirs.flatMap { sm.renameByDate(it) }
        return if (done.isEmpty()) "VERIFIED: every screenshot already has a date name." else "VERIFIED: renamed ${done.size} screenshots by date, for example ${done.first().first} to ${done.first().second}."
    }

    private fun moveShots(fo: FileOps, sm: SmartFiles, to: String): String {
        if (to.isBlank()) throw StepFailure("FAILED: move the screenshots to which folder? Ask the user.")
        val dirs = sm.screenshotFolders(); if (dirs.isEmpty()) throw StepFailure("FAILED: I found no screenshot folder on this phone.")
        val dest = fo.dirFor(to, true)
        var moved = 0; var failed = 0
        for (d in dirs) {
            if (d.canonicalFile == dest.canonicalFile) continue
            for (f in (d.listFiles() ?: emptyArray()).filter { it.isFile && SmartFiles.isImage(it) && !it.name.startsWith(".") }) {
                if (runCatching { fo.move(f, dest) }.isSuccess) moved++ else failed++
            }
        }
        return "VERIFIED: moved $moved screenshots to ${fo.displayPath(dest)}." + (if (failed > 0) " $failed could not be moved." else "") + " Say undo to put them back."
    }

    // ------------------------------------------------------------------ 6. search inside files
    private fun fileSearch(app: VaniApp, a: (String) -> String): String {
        val fo = FileTools.ops(app)
        val q = a("query").ifBlank { a("pattern") }.trim(); if (q.isBlank()) throw StepFailure("FAILED: search for which words? Ask the user.")
        val base = if (a("path").isBlank()) fo.root else fo.resolve(a("path")).let { if (it.isDirectory) it else it.parentFile!! }
        val toks = ContentSearch.tokens(q)
        val cands = fo.select(base, "").filter { f ->
            val p = f.path
            !p.contains("/Android/") && !p.contains("/.") && f.length() < 50_000_000 && (TextExtract.supports(f) || (toks.isNotEmpty() && toks.all { it in f.name.lowercase() }))
        }
        val r = ContentSearch().search(cands, q)
        if (r.hits.isEmpty()) return "VERIFIED: no file contains \"$q\" (looked inside ${r.scanned} files" + (if (r.complete) "" else ", stopped at the time limit so the oldest files were not checked") + ")."
        val top = r.hits.first().file
        val opened = if (a("open").equals("true", true)) "\n" + FileTools.run(app, "open") { k -> if (k == "path") fo.displayPath(top) else "" } else ""
        return "VERIFIED: ${r.hits.size} file${if (r.hits.size == 1) "" else "s"} mention it, best first:\n" +
            r.hits.joinToString("\n") { "${fo.displayPath(it.file)} (${FileOps.human(it.file.length())}): ${it.snippet}" } +
            (if (r.complete) "" else "\n(Stopped at the time limit; older files were not checked.)") + opened
    }

    // ------------------------------------------------------------------ 10. auto-organizer rules
    private fun organizer(app: VaniApp, a: (String) -> String): String {
        val st = SmartStores.rules(app)
        return when (val o = op(a, "list")) {
            "add", "create" -> {
                val pat = OrgRule.normalizePattern(a("pattern")); if (pat.isBlank()) throw StepFailure("FAILED: which files? Say PDFs, images, APKs or part of a name.")
                if (a("to").isBlank()) throw StepFailure("FAILED: move them to which folder? Ask the user.")
                val fo = FileTools.ops(app)
                val src = fo.dirFor(a("from").ifBlank { "Downloads" }, false)
                val dst = fo.dirFor(a("to"), true)
                val rule = st.add(pat, fo.displayPath(src), fo.displayPath(dst), if (a("action").lowercase().startsWith("copy")) "copy" else "move")
                val waiting = (src.listFiles() ?: emptyArray()).count { it.isFile && Organizer.matches(rule, it) && !Organizer.isPartial(it) }
                OrganizerWatcher.refresh(app)
                "VERIFIED: rule saved: ${rule.describe()}. It runs by itself while Vani is running." +
                    (if (waiting > 0) " $waiting matching files are already in ${rule.from}; they move on the next pass, or say run organizer to do it now." else "")
            }
            "list", "status" -> {
                val l = st.load()
                if (l.isEmpty()) "No organizer rules yet." else "VERIFIED: " + l.joinToString("\n") { it.describe() } + "\nLast pass: " + OrganizerWatcher.lastRun
            }
            "remove", "delete" -> {
                val q = a("id").ifBlank { a("pattern") }.trim(); if (q.isBlank()) throw StepFailure("FAILED: which rule? Say its id or its file type.")
                val gone = st.remove(q); OrganizerWatcher.refresh(app)
                if (gone.isEmpty()) "FAILED: no rule matches \"$q\"." else "VERIFIED: removed " + gone.joinToString("; ") { it.describe() }
            }
            "enable", "disable", "on", "off" -> {
                val q = a("id").ifBlank { a("pattern") }.trim(); if (q.isBlank()) throw StepFailure("FAILED: which rule? Say its id or its file type.")
                val on = o == "enable" || o == "on"
                val n = st.setEnabled(q, on); OrganizerWatcher.refresh(app)
                if (n == 0) "FAILED: no rule matches \"$q\"." else "VERIFIED: $n rule${if (n == 1) "" else "s"} turned ${if (on) "on" else "off"}."
            }
            "run", "now" -> {
                val r = OrganizerWatcher.runNow(app) ?: throw StepFailure("FAILED: Vani needs All files access to organize files.")
                if (r.moved.isEmpty() && r.failed.isEmpty()) "VERIFIED: nothing to organize right now." + (if (r.pending > 0) " ${r.pending} files are still downloading or just arrived; they move shortly." else "")
                else "VERIFIED: moved ${r.moved.size}: " + r.moved.take(8).joinToString("; ") + (if (r.failed.isEmpty()) "" else ". Failed: " + r.failed.take(4).joinToString("; "))
            }
            else -> throw StepFailure("FAILED: organizer op must be add, list, remove, enable, disable or run (got $o).")
        }
    }

    // ------------------------------------------------------------------ 3. groups
    private suspend fun groups(app: VaniApp, a: (String) -> String): String {
        val st = SmartStores.groups(app)
        val g = a("group").trim()
        fun needGroup() { if (g.isBlank()) throw StepFailure("FAILED: which group or label? Ask the user.") }
        return when (val o = op(a, "list")) {
            "add", "tag", "label" -> {
                needGroup()
                val names = Names.split(a("names")); if (names.isEmpty()) throw StepFailure("FAILED: who should be added to $g? Ask the user.")
                val people = names.map { n -> lookup(app, n).let { h -> Member(h?.first ?: n, h?.second ?: "") } }
                val added = st.add(g, people)
                val unknown = people.filter { it.number.isBlank() }.map { it.name }
                "VERIFIED: ${if (added.isEmpty()) "nobody new" else added.joinToString()} added to $g." + (if (unknown.isEmpty()) "" else " No saved number found for ${unknown.joinToString()}; they are in the group but cannot be texted until saved.")
            }
            "remove" -> { needGroup(); val gone = st.remove(g, Names.split(a("names"))); if (gone.isEmpty()) "FAILED: none of them are in $g." else "VERIFIED: removed ${gone.joinToString()} from $g." }
            "delete" -> { needGroup(); val n = st.delete(g); if (n == 0) "FAILED: there is no group $g." else "VERIFIED: group $g deleted ($n members)." }
            "list" -> st.groups().let { l -> if (l.isEmpty()) "No groups yet." else "VERIFIED: " + l.joinToString("; ") { "${it.first} (${it.second})" } }
            "members" -> { needGroup(); st.members(g).let { m -> if (m.isEmpty()) "FAILED: there is no group $g." else "VERIFIED: $g: " + m.joinToString { it.name } } }
            "of" -> st.groupsOf(a("names").ifBlank { a("name") }).let { l -> if (l.isEmpty()) "That person is in no group." else "VERIFIED: in " + l.joinToString() }
            "message", "send", "text" -> {
                needGroup()
                if (a("via").lowercase().let { it.contains("whats") || it.contains("telegram") }) throw StepFailure("FAILED: group messages go out as normal SMS only; WhatsApp and Telegram cannot be sent to many people safely. Offer SMS, or message each person one by one.")
                val text = a("text").trim(); if (text.isBlank()) throw StepFailure("FAILED: what should the message say? Ask the user.")
                val members = st.members(g); if (members.isEmpty()) throw StepFailure("FAILED: there is no group $g or it is empty.")
                val ready = ArrayList<Pair<String, String>>(); val missing = ArrayList<String>()
                for (m in members) { val num = m.number.ifBlank { lookup(app, m.name)?.second.orEmpty() }; if (num.isBlank()) missing += m.name else ready += m.name to num }
                if (ready.isEmpty()) throw StepFailure("FAILED: none of the members of $g have a saved number.")
                if (!conf(a)) return "NOT DONE YET. CONFIRM first: send the text \"$text\" by SMS to ${ready.size} people in $g (${ready.joinToString { it.first }})" +
                    (if (missing.isEmpty()) "" else "; no number for ${missing.joinToString()}") + ". Tell the user exactly this, and only after they say yes call again with confirmed=true."
                var ok = 0; var unsure = 0; val bad = ArrayList<String>()
                for ((name, num) in ready) {
                    try { if (PhoneOps.sendSms(app, num, text, name).startsWith("VERIFIED")) ok++ else unsure++ } catch (e: StepFailure) { bad += name }
                }
                (if (unsure == 0 && bad.isEmpty()) "VERIFIED" else "UNCONFIRMED") + ": texted $ok of ${ready.size} people in $g." +
                    (if (unsure > 0) " $unsure were handed to the phone with no result back; do not resend." else "") +
                    (if (bad.isEmpty()) "" else " Failed: ${bad.joinToString()}.") + (if (missing.isEmpty()) "" else " No number for ${missing.joinToString()}.")
            }
            else -> throw StepFailure("FAILED: contact_groups op must be add, remove, delete, list, members, of or message (got $o).")
        }
    }

    // ------------------------------------------------------------------ 4. notes and reminders on a contact
    private suspend fun notes(app: VaniApp, a: (String) -> String): String {
        val st = SmartStores.notes(app)
        val raw = a("name").trim()
        val who = lookup(app, raw)?.first ?: raw
        return when (val o = op(a, "list")) {
            "add", "create", "remind" -> {
                if (who.isBlank()) throw StepFailure("FAILED: a note about whom? Ask the user.")
                val text = a("text").trim(); if (text.isBlank()) throw StepFailure("FAILED: what should the note say? Ask the user.")
                val phrase = a("when").trim()
                val at = if (phrase.isBlank()) 0L else WhenParser.parse(phrase, System.currentTimeMillis()) ?: throw StepFailure("FAILED: I could not understand the time \"$phrase\". Ask for something like friday at 5 pm.")
                st.add(who, text, at)
                val rem = if (at > 0) try { " " + Planner.remind(app, st.reminderText(who, text), at) } catch (e: StepFailure) { " The note is saved but the reminder failed: ${e.message}" } else ""
                "VERIFIED: note saved for $who: \"$text\"." + rem
            }
            "list", "show" -> {
                if (who.isBlank()) throw StepFailure("FAILED: notes about whom? Ask the user.")
                st.forContact(who).let { l -> if (l.isEmpty()) "No notes about $who." else "VERIFIED: notes about $who: " + l.joinToString("; ") { it.text + (if (it.remindAt > 0) " (reminder ${fmt(it.remindAt)})" else "") } }
            }
            "upcoming" -> st.upcoming().let { l -> if (l.isEmpty()) "No contact reminders coming up." else "VERIFIED: " + l.take(10).joinToString("; ") { "${fmt(it.remindAt)}: ${it.text} (${it.name})" } }
            "remove", "delete" -> {
                if (who.isBlank()) throw StepFailure("FAILED: whose note? Ask the user.")
                val n = st.remove(who, a("text").trim()); if (n == 0) "FAILED: no matching note for $who." else "VERIFIED: removed $n note${if (n == 1) "" else "s"} about $who."
            }
            else -> throw StepFailure("FAILED: contact_notes op must be add, list, upcoming or remove (got $o).")
        }
    }

    // ------------------------------------------------------------------ 7. clipboard history
    private fun clipboard(app: VaniApp, a: (String) -> String): String {
        val h = SmartStores.clips(app)
        return when (val o = op(a, "last")) {
            "last", "list", "history", "recent" -> h.last(int(a("count"), 10)).let { l -> if (l.isEmpty()) "The clipboard history is empty. Vani only records copies made while it is running." else "VERIFIED: " + h.speak(l) }
            "search", "find" -> {
                val q = a("query").trim(); if (q.isBlank()) throw StepFailure("FAILED: search the copies for which words? Ask the user.")
                h.search(q).let { l -> if (l.isEmpty()) "Nothing copied recently contains \"$q\"." else "VERIFIED: " + h.speak(l) }
            }
            "copy", "paste", "get" -> {
                val idx = int(a("index"), 0)
                val c = (if (idx > 0) h.get(idx) else a("query").trim().takeIf { it.isNotBlank() }?.let { h.search(it).firstOrNull() }) ?: throw StepFailure("FAILED: which copy? Give its number from the list, or words from it.")
                val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                if (runCatching { cm.setPrimaryClip(ClipData.newPlainText("vani_clip", c.text)) }.isFailure) throw StepFailure("FAILED: Android would not let Vani set the clipboard right now.")
                "VERIFIED: that copy is on the clipboard again: " + c.text.replace(Regex("\\s+"), " ").take(60) + ". Paste it where needed."
            }
            "clear" -> { h.clear(); "VERIFIED: clipboard history cleared." }
            else -> throw StepFailure("FAILED: clipboard_history op must be last, search, copy or clear (got $o).")
        }
    }

    // ------------------------------------------------------------------ 8. app control
    private suspend fun appControl(app: VaniApp, a: (String) -> String): String {
        val own = app.packageName; val now = System.currentTimeMillis()
        val inv = AppInventory.load(app)
        val rows = inv.rows
        val note = if (inv.statsOk) "" else " (Sizes are only the app file, not its data, because Usage access is off for Vani.)"
        return when (val o = op(a, "biggest")) {
            "biggest", "largest" -> "VERIFIED: biggest apps: " + AppRules.describe(AppRules.biggest(rows, int(a("count"), 5), own), now) + note
            "unused", "old" -> {
                if (!inv.statsOk) { AppInventory.openUsageAccess(app); throw StepFailure("FAILED: to know which apps are unused, Vani needs Usage access. I opened that setting; ask the user to switch it on for Vani, then ask again.") }
                val days = int(a("days"), 30)
                val l = AppRules.unused(rows, days, now, own)
                if (l.isEmpty()) "VERIFIED: no apps unused for $days days." else "VERIFIED: ${l.size} apps not opened for $days days: " + AppRules.describe(l.take(int(a("count"), 10)), now) + ". Ask which ones to uninstall."
            }
            "cache", "cache_biggest" -> "VERIFIED: most cache: " + rows.filter { it.cacheBytes > 0 }.sortedByDescending { it.cacheBytes }.take(int(a("count"), 5)).joinToString("; ") { "${it.label} (${AppRules.human(it.cacheBytes)} cache)" } + note
            "info" -> AppRules.find(rows, a("name")).let { l -> if (l.isEmpty()) "FAILED: no installed app matches \"${a("name")}\"." else "VERIFIED: " + AppRules.describe(l.take(3), now) + note }
            "clear_cache" -> {
                val q = a("name").trim()
                if (q.isBlank() || q.equals("vani", true)) { val n = app.cacheDir.listFiles()?.size ?: 0; app.cacheDir.listFiles()?.forEach { it.deleteRecursively() }; return "VERIFIED: cleared Vani's own cache ($n items)." }
                val l = AppRules.find(rows, q).filter { !AppRules.isProtected(it.pkg, own) || !it.system }
                val r = l.singleOrNull() ?: return if (l.isEmpty()) "FAILED: no installed app matches \"$q\"." else "Which one? " + l.take(5).joinToString("; ") { "${it.label} (${it.pkg})" }
                runCatching { app.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${r.pkg}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { throw StepFailure("FAILED: could not open the settings of ${r.label}.") }
                "UNCONFIRMED: Android does not let any app clear another app's cache, so I opened ${r.label}'s app info (cache now ${AppRules.human(r.cacheBytes)}). Call read_screen, tap Storage, then Clear cache, and check the screen."
            }
            "uninstall", "remove", "delete" -> {
                val q = a("name").trim(); if (q.isBlank()) throw StepFailure("FAILED: uninstall which app? Ask the user.")
                val user = AppRules.userApps(rows, own)
                val l = AppRules.find(user, q)
                if (l.isEmpty()) return if (AppRules.find(rows, q).isNotEmpty()) "FAILED: ${AppRules.find(rows, q).first().label} is a system or protected app (or Vani itself); I will not uninstall it." else "FAILED: no installed app matches \"$q\"."
                if (l.size > 1) return "Which one? " + l.take(5).joinToString("; ") { "${it.label} (${it.pkg})" } + ". Ask the user, then call again with the exact name."
                val r = l[0]
                if (!conf(a)) return "NOT DONE YET. CONFIRM first: uninstall ${r.label} (${AppRules.human(r.bytes)}, ${if (r.lastUsed > 0) "last opened ${((now - r.lastUsed) / 86_400_000L).coerceAtLeast(0)} days ago" else "no record of use"}). Its data is lost. Tell the user, and only after they say yes call again with confirmed=true."
                runCatching { app.startActivity(Intent(Intent.ACTION_DELETE, Uri.parse("package:${r.pkg}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { throw StepFailure("FAILED: could not open the uninstall screen for ${r.label}.") }
                repeat(8) { delay(1000); if (!AppInventory.installed(app, r.pkg)) return "VERIFIED: ${r.label} was uninstalled." }
                "UNCONFIRMED: the Android uninstall prompt for ${r.label} is open. Call read_screen and tap OK, then check with app_control op=info."
            }
            else -> throw StepFailure("FAILED: app_control op must be biggest, unused, cache, info, clear_cache or uninstall (got $o).")
        }
    }

    // ------------------------------------------------------------------ 9. calls and texts
    private suspend fun callStats(app: VaniApp, a: (String) -> String): String {
        PhoneOps.need(app, android.Manifest.permission.READ_CALL_LOG, "Reading the call log")
        val days = int(a("days"), 7).coerceIn(1, 365); val now = System.currentTimeMillis()
        val kind = a("kind").lowercase().trim().ifBlank { "all" }
        val rows = ArrayList<CallRow>()
        app.contentResolver.query(CallLog.Calls.CONTENT_URI, arrayOf(CallLog.Calls.NUMBER, CallLog.Calls.TYPE, CallLog.Calls.DATE, CallLog.Calls.DURATION),
            "${CallLog.Calls.DATE}>=?", arrayOf((now - days * 86_400_000L).toString()), "${CallLog.Calls.DATE} DESC")?.use { c ->
            while (c.moveToNext() && rows.size < 5000) rows += CallRow(c.getString(0) ?: "", c.getInt(1), c.getLong(2), c.getLong(3))
        }
        val top = CallStats.top(rows, now - days * 86_400_000L, kind, int(a("count"), 5), a("by").ifBlank { "count" })
        val names = HashMap<String, String>()
        return CallStats.describe(top, { n -> names.getOrPut(n) { PhoneOps.nameFor(app, n) } }, days, kind)
    }

    private suspend fun blockNumber(app: VaniApp, a: (String) -> String): String {
        val bl = SmartStores.blocklist(app)
        return when (val o = op(a, "add")) {
            "list" -> bl.all().let { l -> if (l.isEmpty()) "The block list is empty." else "VERIFIED: blocked: " + l.joinToString("; ") { it.label } }
            "add", "block", "remove", "unblock" -> {
                val raw = a("number").ifBlank { a("name") }.trim(); if (raw.isBlank()) throw StepFailure("FAILED: block which number or contact? Ask the user.")
                val hit = if (raw.count(Char::isDigit) >= 5 && raw.none { it.isLetter() }) null else lookup(app, raw)
                val number = hit?.second ?: raw
                val label = hit?.first ?: raw
                if (number.count(Char::isDigit) < 5) throw StepFailure("FAILED: I have no number for \"$raw\". Ask the user for the number.")
                if (o == "remove" || o == "unblock") return if (bl.remove(number)) "VERIFIED: $label is unblocked." else "FAILED: $label was not on the block list."
                val added = bl.add(number, label)
                val msg = if (added) "$label is on the block list" else "$label is already on the block list"
                if (ScreenerRole.held(app)) "VERIFIED: $msg. Calls from that number are rejected automatically."
                else if (ScreenerRole.request(app)) "UNCONFIRMED: $msg, but blocking only works once Vani is the call screening app. I opened Android's prompt; ask the user to tap Allow/Set as default, then check the screen."
                else "UNCONFIRMED: $msg, but this phone would not offer Vani the call screening role (needs Android 10 or newer), so calls are not blocked yet."
            }
            else -> throw StepFailure("FAILED: block_number op must be add, remove or list (got $o).")
        }
    }

    private suspend fun deleteTexts(app: VaniApp, a: (String) -> String): String {
        PhoneOps.need(app, android.Manifest.permission.READ_SMS, "Reading texts")
        val days = int(a("older_days"), 30); val cut = CallStats.cutoff(days, System.currentTimeMillis())
        val from = a("from").trim()
        val nums = if (from.isBlank()) emptyList() else listOfNotNull(lookup(app, from)?.second ?: from.takeIf { it.count(Char::isDigit) >= 5 })
        if (from.isNotBlank() && nums.isEmpty()) throw StepFailure("FAILED: I found no number for \"$from\".")
        val where = "date<?" + if (nums.isEmpty()) "" else " AND (" + nums.joinToString(" OR ") { "address LIKE ?" } + ")"
        val args = arrayOf(cut.toString()) + nums.map { "%" + it.filter(Char::isDigit).takeLast(9) }
        val sms = Uri.parse("content://sms")
        fun count() = app.contentResolver.query(sms, arrayOf("_id"), where, args, null)?.use { it.count } ?: 0
        val n = count()
        if (n == 0) return "VERIFIED: no texts older than $days days" + (if (from.isBlank()) "" else " from $from") + "."
        if (!conf(a)) return "NOT DONE YET. CONFIRM first: delete $n texts older than $days days" + (if (from.isBlank()) "" else " from $from") + ". This cannot be undone. Tell the user, and only after they say yes call again with confirmed=true."
        try { app.contentResolver.delete(sms, where, args) } catch (e: SecurityException) {
            runCatching { app.startActivity(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MESSAGING).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            throw StepFailure("FAILED: Android only lets the default messaging app delete texts, and Vani is not it. Nothing was deleted. I opened the messages app; the user can delete them there.")
        }
        val left = count()
        return if (left == 0) "VERIFIED: deleted $n old texts." else "UNCONFIRMED: deleted ${n - left} of $n texts; $left are still there."
    }
}
