package com.vani.app.assistant

import com.vani.app.executor.FileNames

/**
 * What the user says while the file manager sheet is open (or right after "open file manager"), turned into steps.
 * Pure Kotlin with no Android, so it is unit-tested. The steps are run by LocalLive.runFileVoice, which resolves every name
 * against the folder the sheet is showing and never against the storage root by accident.
 *
 * "open file manager open download create folder bca create sem 1 create notes.txt" becomes
 * open_manager, go Download, create folder bca, create folder sem 1 (inside bca), create file notes.txt (inside sem 1).
 */
object FileVoice {
    /** op: open_manager, close_manager, up, root, go, create, rename, copy, move, delete, undo, zip, unzip, find, read, list, share.
     *  [soft]: could be about something else on the phone ("open chrome"), so when its name matches nothing the sentence is left to the normal handlers. */
    data class Cmd(val op: String, val args: Map<String, String> = emptyMap(), val soft: Boolean = false)
    class Parsed(val cmds: List<Cmd>, val leftover: String?)

    private val I = RegexOption.IGNORE_CASE
    private val LEAD = Regex("^(?:(?:ok|okay|now|and|also|then|please|can you|could you|vani|ab|phir)\\s+)+", I)
    private val VERBS = "open|go|create|make|new|add|copy|move|cut|delete|remove|trash|rename|zip|unzip|extract|find|search|list|show|undo|close|read|share|back"
    /** Voice has no punctuation, so steps are cut before a verb. "and" only cuts when a verb follows it, so "photos and videos" stays one name. */
    private val SPLIT = Regex(
        "\\s*(?:,|;|\\.(?=\\s))\\s*|\\s+(?:and then|then|after that|phir)\\s+|\\s+and\\s+(?=(?:$VERBS)\\b)|\\s+(?=(?:open|create|make|copy|move|delete|remove|rename|zip|unzip|extract|find|undo|close)\\s)",
        I
    )

    private val UP = Regex("^(?:go |move )?(?:back|up|parent|one level up|go up|previous folder|upar)(?: a folder| one level| one folder)?$", I)
    private val ROOT = Regex("^(?:go )?(?:to )?(?:home|root|top|main|storage|internal storage|phone storage|the top)$", I)
    private val CLOSE = Regex("^(?:close|hide|dismiss|exit)(?: the| my)?(?: file manager| file explorer| files| sheet| pop ?up| overlay| window| panel)?(?: please)?$|^(?:file manager|files) (?:band karo|close)$", I)
    private val CREATE = Regex("^(?:create|make|new|add|banao|bana do)(?: a| an| the)?(?: new)?(?: (folder|directory|dir|text file|file|document))?(?: named| called| name)? (.+)$", I)
    private val RENAME = Regex("^(?:rename|naam badlo) (.+?) (?:to|as|into) (.+)$", I)
    private val COPYMOVE = Regex("^(copy|move|cut|shift) (.+?) (?:to|into|in|inside) (?:the )?(?:folder )?(.+)$", I)
    private val DELETE = Regex("^(?:delete|remove|trash|erase|hatao) (?:the )?(?:file |folder )?(.+)$", I)
    private val UNDO = Regex("^undo(?: that| it| the last(?: one)?| last(?: one)?)?$", I)
    private val ZIP = Regex("^(?:zip|compress) (?:the )?(?:file |folder )?(.+?)(?: (?:as|to|into) (.+))?$", I)
    private val UNZIP = Regex("^(?:unzip|extract|unpack) (?:the )?(?:file )?(.+?)(?: (?:to|into|in) (?:the )?(?:folder )?(.+))?$", I)
    private val FIND = Regex("^(?:find|search(?: for)?|look for|dhundo) (.+)$", I)
    private val READ = Regex("^read (?:me )?(?:the )?(?:file )?(.+)$", I)
    private val LIST = Regex("^(?:list|show)(?: (?:me|all|the|files|folders|items|contents?|here))*$", I)
    private val SHARE = Regex("^(?:share|send) (?:the )?(?:file )?(.+?)(?: (?:on|to|via|in|with) (whatsapp|telegram|gmail|email|drive|instagram|bluetooth))?$", I)
    private val GO = Regex("^(?:open|go to|go into|goto|enter|show|navigate to|jao|khol) (?:the )?(?:folder |file |directory )?(.+)$", I)
    private val IT = Regex("^(?:it|there|here|this folder|that folder)$", I)
    private val FILE_EXT = Regex("\\.[A-Za-z0-9]{1,5}$")

    fun startsWithManager(line: String): Boolean {
        val first = split(line).firstOrNull() ?: return false
        return FileNames.isManager(first)
    }

    fun split(line: String): List<String> =
        line.trim().trim('.', '!', '?').split(SPLIT).map { it.trim().replace(LEAD, "").trim().trim('.', '!', '?') }.filter { it.isNotEmpty() }

    /**
     * [sheetOpen]: the file manager sheet is on screen. When it is not, only a sentence that starts with "open file manager" is taken.
     * Returns null when nothing in the sentence is a file command, so normal handling carries on.
     */
    fun parse(line: String, sheetOpen: Boolean): Parsed? {
        val steps = split(line)
        if (steps.isEmpty()) return null
        if (!sheetOpen && !FileNames.isManager(steps[0])) return null
        var inSheet = sheetOpen
        var kind = "folder"
        val out = ArrayList<Cmd>()
        for (step in steps) {
            if (FileNames.isManager(step)) { out.add(Cmd("open_manager")); inSheet = true; continue }
            if (!inSheet) return if (out.isEmpty()) null else Parsed(out, step)
            val hit = one(step, kind)
            if (hit == null) return if (out.isEmpty()) null else Parsed(out, step)
            out.add(hit.first); kind = hit.second
            if (hit.first.op == "close_manager") inSheet = false
        }
        return Parsed(out, null)
    }

    /** One spoken step -> its command and the kind (folder or file) that later "create x" steps keep using. */
    private fun one(step: String, kindIn: String): Pair<Cmd, String>? {
        fun c(op: String, vararg kv: Pair<String, String>, soft: Boolean = false) = Pair(Cmd(op, mapOf(*kv), soft), kindIn)
        if (CLOSE.matches(step)) return c("close_manager")
        if (UP.matches(step)) return c("up")
        if (ROOT.matches(step)) return c("root")
        if (UNDO.matches(step)) return c("undo")
        if (LIST.matches(step)) return c("list")
        RENAME.matchEntire(step)?.let { m -> return c("rename", "path" to m.groupValues[1].trim(), "name" to m.groupValues[2].trim()) }
        COPYMOVE.matchEntire(step)?.let { m ->
            val op = if (m.groupValues[1].lowercase() == "copy") "copy" else "move"
            return c(op, "path" to m.groupValues[2].trim(), "to" to m.groupValues[3].trim())
        }
        CREATE.matchEntire(step)?.let { m -> return create(m, kindIn) }
        ZIP.matchEntire(step)?.let { m -> return c("zip", "path" to m.groupValues[1].trim(), "name" to m.groupValues[2].trim()) }
        UNZIP.matchEntire(step)?.let { m -> return c("unzip", "path" to m.groupValues[1].trim(), "to" to m.groupValues[2].trim()) }
        DELETE.matchEntire(step)?.let { m -> return c("delete", "path" to m.groupValues[1].trim()) }
        SHARE.matchEntire(step)?.let { m -> return c("share", "path" to m.groupValues[1].trim(), "app" to m.groupValues[2].trim()) }
        FIND.matchEntire(step)?.let { m -> return c("find", "name" to m.groupValues[1].trim()) }
        READ.matchEntire(step)?.let { m -> return c("read", "path" to m.groupValues[1].trim(), soft = true) }
        GO.matchEntire(step)?.let { m -> return c("go", "path" to m.groupValues[1].trim(), soft = true) }
        return null
    }

    private val PLACE = Regex("^(.+?)\\s+(?:in|inside|under|into|within)\\s+(?:the\\s+)?(?:folder\\s+)?(.+)$", I)

    private fun create(m: MatchResult, kindIn: String): Pair<Cmd, String>? {
        var k = m.groupValues[1].lowercase()
        var rest = m.groupValues[2].trim().replace(Regex("\\s+(?:inside|in) it$", I), "").trim()
        var place = ""
        val p = PLACE.matchEntire(rest)
        if (p != null) {
            val where = p.groupValues[2].trim()
            rest = p.groupValues[1].trim()
            if (!IT.matches(where)) place = where
        }
        if (k.isEmpty() && Regex("\\s(?:folder|directory)$", I).containsMatchIn(rest)) {
            k = "folder"
            rest = rest.replace(Regex("\\s+(?:folder|directory)$", I), "").trim()
        }
        if (rest.isEmpty()) return null
        val kind = if (k.isEmpty()) kindIn else if (k == "folder" || k == "directory" || k == "dir") "folder" else "file"
        val isFile = kind == "file" || FILE_EXT.containsMatchIn(rest)
        return Pair(Cmd("create", mapOf("kind" to (if (isFile) "file" else "folder"), "name" to rest, "in" to place)), kind)
    }

    /** A file renamed to a name without an extension keeps its own ("report.pdf" to "final" gives "final.pdf"). */
    fun keepExtension(oldName: String, newName: String, oldIsFile: Boolean): String {
        if (!oldIsFile || newName.contains('.')) return newName
        val ext = oldName.substringAfterLast('.', "")
        return if (ext.isEmpty() || oldName.startsWith(".") && oldName.count { it == '.' } == 1) newName else "$newName.$ext"
    }
}
