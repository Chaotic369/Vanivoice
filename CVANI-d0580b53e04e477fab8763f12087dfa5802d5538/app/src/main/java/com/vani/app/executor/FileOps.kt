package com.vani.app.executor

import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class FileFailure(msg: String) : Exception(msg)

/**
 * Voice-driven file manager. Pure Kotlin/JVM (no Android classes) so it is unit-tested on a computer.
 * Everything stays inside [root] (shared storage). Deleting moves to [trash]; nothing is lost until emptyTrash().
 * Every result says what was VERIFIED on disk afterwards, never what was merely attempted.
 */
class FileOps(val root: File, val trash: File) {
    private val rootC = root.canonicalFile
    private val trashC = trash.canonicalFile
    private val index = File(trash, "index.tsv")
    private val undo = ArrayDeque<Pair<String, () -> String>>()

    companion object {
        private val ALIASES = mapOf(
            "root" to "", "storage" to "", "internal storage" to "", "phone" to "", "home" to "", "sdcard" to "",
            "downloads" to "Download", "download" to "Download", "डाउनलोड" to "Download", "डाउनलोड्स" to "Download", "डाउनलोड फोल्डर" to "Download",
            "dcim" to "DCIM", "camera" to "DCIM/Camera", "कैमरा" to "DCIM/Camera", "photos" to "DCIM/Camera", "फोटो" to "DCIM/Camera",
            "pictures" to "Pictures", "images" to "Pictures", "screenshots" to "Pictures/Screenshots", "screenshot" to "Pictures/Screenshots", "स्क्रीनशॉट" to "Pictures/Screenshots",
            "documents" to "Documents", "docs" to "Documents", "दस्तावेज" to "Documents",
            "music" to "Music", "songs" to "Music", "गाने" to "Music", "movies" to "Movies", "videos" to "Movies", "वीडियो" to "Movies",
            "whatsapp" to "Android/media/com.whatsapp/WhatsApp/Media", "recordings" to "Recordings", "voice recordings" to "Recordings"
        )
        private val SKIP = setOf("Android/data", "Android/obb")
        /** pattern "type:images" etc. picks files by kind instead of by name. */
        private val TYPES = mapOf(
            "images" to setOf("jpg", "jpeg", "png", "gif", "webp", "heic", "bmp"),
            "videos" to setOf("mp4", "mkv", "mov", "avi", "webm", "3gp"),
            "audio" to setOf("mp3", "m4a", "wav", "aac", "ogg", "flac", "opus", "amr"),
            "pdf" to setOf("pdf"),
            "docs" to setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "odt", "rtf"),
            "archives" to setOf("zip", "rar", "7z", "tar", "gz"),
            "apks" to setOf("apk", "xapk", "apks")
        )
        private val TYPE_ALIAS = mapOf("image" to "images", "photo" to "images", "photos" to "images", "video" to "videos", "song" to "audio", "songs" to "audio", "music" to "audio",
            "pdfs" to "pdf", "doc" to "docs", "document" to "docs", "documents" to "docs", "archive" to "archives", "zip" to "archives", "zips" to "archives", "apk" to "apks")
        fun typeExts(pattern: String): Set<String>? {
            val p = pattern.trim().lowercase()
            if (!p.startsWith("type:")) return null
            val k = p.removePrefix("type:").trim()
            return TYPES[TYPE_ALIAS[k] ?: k]
        }
        private const val MAX_UNZIP_ENTRIES = 20000
        fun human(b: Long): String = when {
            b >= 1L shl 30 -> "%.1f GB".format(b / 1073741824.0)
            b >= 1L shl 20 -> "%.1f MB".format(b / 1048576.0)
            b >= 1L shl 10 -> "%.0f KB".format(b / 1024.0)
            else -> "$b B"
        }
        fun glob(p: String): Regex = if ('*' in p || '?' in p)
            Regex("^" + p.split(Regex("(?<=[*?])|(?=[*?])")).joinToString("") { when (it) { "*" -> ".*"; "?" -> "."; else -> Regex.escape(it) } } + "$", RegexOption.IGNORE_CASE)
        else Regex(Regex.escape(p), RegexOption.IGNORE_CASE)
    }

    // ---------- live events (the file overlay listens to these) ----------
    class FileEvent(val kind: String, val path: String, val from: String = "")
    /** Called after every verified change so a screen can show it as it happens. kind: mkdir, create, write, rename, move, copy, delete, restore, zip, unzip, refresh. */
    @Volatile var onChange: ((FileEvent) -> Unit)? = null
    private fun emit(kind: String, f: File, from: String = "") { runCatching { onChange?.invoke(FileEvent(kind, rel(f), from)) } }

    // ---------- name matching that survives speech-to-text ----------
    fun score(name: String, said: String): Int = NameMatch.score(name, said)

    /** Best matches first (score, then shallower, then newest). Files and folders under [dir]. */
    fun search(dir: File, said: String, olderDays: Int = 0, minMB: Double = 0.0, limit: Int = 200, dirsOnly: Boolean = false, filesOnly: Boolean = false): List<File> {
        val base = inside(dir)
        val cutoff = if (olderDays > 0) System.currentTimeMillis() - olderDays * 86_400_000L else Long.MAX_VALUE
        return walk(base).filter { (!dirsOnly || it.isDirectory) && (!filesOnly || it.isFile) && it.lastModified() <= cutoff && (minMB <= 0.0 || it.isDirectory || it.length() >= minMB * 1048576) }
            .map { it to score(it.name, said) }.filter { it.second > 0 }.toList()
            .sortedWith(compareByDescending<Pair<File, Int>> { it.second }.thenBy { it.first.relativeTo(base).path.count { c -> c == File.separatorChar } }.thenByDescending { it.first.lastModified() })
            .take(limit).map { it.first }
    }

    /** A folder or file by its path under the storage root ("" = the root). Never leaves the storage. */
    fun at(relPath: String): File = inside(File(rootC, relPath.trim().trimStart('/')))

    // ---------- paths ----------
    private fun inside(f: File): File {
        val c = f.canonicalFile
        if (c != rootC && !c.path.startsWith(rootC.path + File.separator)) throw FileFailure("FAILED: ${f.path} is outside the phone storage, which is not allowed.")
        return c
    }
    private fun rel(f: File) = f.canonicalFile.path.removePrefix(rootC.path).trimStart('/').ifEmpty { "/" }
    private fun within(child: File, parent: File): Boolean {
        val c = child.canonicalPath; val p = parent.canonicalPath
        return c == p || c.startsWith(p + File.separator)
    }

    /** True when a folder walk hit its limit, so totals and lists may be incomplete. Reset at the start of storage/biggest/recent. */
    @Volatile var truncated = false
    private fun truncNote() = if (truncated) " (Very large: only the first part of the storage was scanned, so this may be incomplete.)" else ""

    private fun skipDir(d: File): Boolean = d.canonicalFile == trashC || SKIP.any { rel(d).startsWith(it) }

    private fun walk(base: File, maxVisit: Int = 40000): Sequence<File> {
        var n = 0
        return base.walkTopDown().onEnter { !skipDir(it) }.takeWhile { if (++n > maxVisit) { truncated = true; false } else true }.filter { it != base }
    }

    fun uniqueTarget(dir: File, name: String): File {
        var f = File(dir, name); if (!f.exists()) return f
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty() || name.startsWith(".") && name.count { c -> c == '.' } == 1) "" else ".$it" }
        val stem = if (ext.isEmpty()) name else name.dropLast(ext.length)
        var i = 1
        while (f.exists()) { f = File(dir, "$stem ($i)$ext"); i++ }
        return f
    }

    /** A spoken place or name or path -> an existing file/folder. Throws with the candidates when it is not exactly one. */
    fun resolve(spec: String, base: File = rootC, dirsOnly: Boolean = false): File {
        return try { resolveExact(spec, base, dirsOnly) } catch (e: FileFailure) {
            // Spoken names often end in the word itself: "open downloads folder". A folder really called "New folder" was tried first.
            val bare = spec.trim().replace(FOLDER_WORD, "")
            if (bare.isBlank() || bare == spec.trim() || e.message.orEmpty().startsWith("AMBIGUOUS")) throw e
            val hit = try { resolveExact(bare, base, true) } catch (e2: FileFailure) { if (e2.message.orEmpty().startsWith("AMBIGUOUS")) throw e2 else throw e }
            if (hit.isDirectory) hit else throw e
        }
    }

    private val FOLDER_WORD = Regex("\\s+(?:folder|directory)$", RegexOption.IGNORE_CASE)

    private fun resolveExact(spec: String, base: File, dirsOnly: Boolean): File {
        val s = spec.trim().trim('"', '\'')
        if (s.isEmpty()) return base
        if (s == "/") return rootC
        val low = s.lowercase().trimEnd('/')
        // inside a folder the user is looking at, a name that is right there wins over a built-in place ("music" inside Download/Trip)
        if (base.canonicalFile != rootC && !s.contains('/'))
            base.listFiles()?.firstOrNull { it.name.equals(s, true) && (!dirsOnly || it.isDirectory) }?.let { return inside(it) }
        ALIASES[low]?.let { return inside(File(rootC, it)).also { f -> if (!f.exists()) throw FileFailure("FAILED: the folder \"$s\" does not exist on this phone.") } }
        // "/Download/bca" is counted from the storage root; a real full path like /storage/emulated/0/Download still works
        val direct = if (s.startsWith("/")) File(s).takeIf { it.exists() } ?: File(rootC, s.trimStart('/')) else File(base, s)
        if (direct.exists() && (!dirsOnly || direct.isDirectory)) return inside(direct)
        if (s.contains('/')) {
            val first = s.substringBefore('/').lowercase()
            ALIASES[first]?.let { a -> File(File(rootC, a), s.substringAfter('/')).takeIf { it.exists() }?.let { return inside(it) } }
        }
        // a path typed or said piece by piece: "downloads/trip photos/day 1"
        if (s.contains('/')) {
            var cur: File? = null
            for ((i, seg) in s.split('/').filter { it.isNotBlank() }.withIndex()) {
                val dir = cur ?: base
                val first = if (i == 0) ALIASES[seg.lowercase()] else null
                cur = if (first != null) File(rootC, first).takeIf { it.exists() }
                else dir.listFiles()?.map { it to score(it.name, seg) }?.filter { it.second > 0 }?.maxByOrNull { it.second }?.first
                if (cur == null) break
            }
            if (cur != null && cur.exists()) return inside(cur)
        }
        fun rank(root: File) = walk(root).filter { !dirsOnly || it.isDirectory }.map { it to score(it.name, s) }.filter { it.second > 0 }.toList()
        var hits = rank(base)
        if (hits.isEmpty() && base != rootC) hits = rank(rootC)
        if (hits.isEmpty()) throw FileFailure("FAILED: nothing named \"$s\" was found.")
        val best = hits.maxOf { it.second }
        var top = hits.filter { it.second == best }.map { it.first }
        if (top.size > 1) {   // same quality: the one nearest the top wins, if it is alone there
            fun depth(f: File) = f.canonicalFile.path.count { it == File.separatorChar }
            val d = top.minOf { depth(it) }; val near = top.filter { depth(it) == d }
            if (near.size == 1) top = near
        }
        return if (top.size == 1) top[0]
        else throw FileFailure("AMBIGUOUS: ${top.size} items match \"$s\": " + top.sortedByDescending { it.lastModified() }.take(6).joinToString("; ") { rel(it) } + ". Ask the user which one, then call again with its full path.")
    }

    /**
     * A folder by what the user said. [base] is the folder the user is looking at (names are looked for there first).
     * Never guesses between several matches (AMBIGUOUS is passed on) and never makes a folder when one already exists.
     * With [create], a folder that really does not exist is made inside the closest folder that does (never loose in the storage root
     * unless the root is where the user is), so "Documents/Projects/new" adds only "new".
     */
    fun dirFor(spec: String, create: Boolean = false, base: File = rootC): File {
        val s = spec.trim().trim('"', '\'')
        val found = try { resolve(s, base, dirsOnly = true) } catch (e: FileFailure) { if (e.message.orEmpty().startsWith("AMBIGUOUS")) throw e else null }
        if (found != null) { if (found.isDirectory) return found else throw FileFailure("FAILED: ${rel(found)} is a file, not a folder.") }
        if (!create) throw FileFailure("FAILED: there is no folder called \"$spec\". Check the name, or create that folder first.")
        val parts = s.split('/').filter { it.isNotBlank() }
        if (parts.isEmpty()) return base
        var cur: File = if (s.startsWith("/")) rootC else base.canonicalFile
        var i = 0
        while (i < parts.size) {
            val hit = cur.listFiles()?.firstOrNull { it.isDirectory && it.name.equals(parts[i], true) }
                ?: (if (i == 0 && cur == rootC) ALIASES[parts[0].lowercase()]?.takeIf { it.isNotEmpty() }?.let { File(rootC, it) }?.takeIf { it.isDirectory } else null)
            if (hit == null) break
            cur = hit.canonicalFile; i++
        }
        var rest = parts.drop(i)
        if (i == 0) ALIASES[parts[0].lowercase()]?.takeIf { it.isNotEmpty() }?.let { cur = rootC; rest = it.split('/') + parts.drop(1) }
        if (rest.isEmpty()) return cur
        val target = File(cur, rest.joinToString("/"))
        inside(target).mkdirs()
        if (!target.isDirectory) throw FileFailure("FAILED: could not create the folder ${spec}.")
        emit("mkdir", target.canonicalFile)
        return target.canonicalFile
    }

    // ---------- selecting many ----------
    fun select(dir: File, pattern: String = "", olderDays: Int = 0, minMB: Double = 0.0, recursive: Boolean = true, filesOnly: Boolean = true): List<File> {
        val exts = typeExts(pattern)
        val rx = if (pattern.isBlank() || exts != null) null else glob(pattern)
        val cutoff = if (olderDays > 0) System.currentTimeMillis() - olderDays * 86_400_000L else Long.MAX_VALUE
        val seq = if (recursive) walk(dir) else (dir.listFiles()?.asSequence() ?: emptySequence())
        return seq.filter { (!filesOnly || it.isFile) && (rx == null || rx.containsMatchIn(it.name)) && (exts == null || (it.isFile && it.extension.lowercase() in exts)) && it.lastModified() <= cutoff && (minMB <= 0.0 || it.length() >= minMB * 1048576) }.toList()
    }

    private fun sizeOf(f: File): Long = if (f.isFile) f.length() else walk(f).filter { it.isFile }.sumOf { it.length() }

    // ---------- looking ----------
    fun list(dir: File, sort: String = "name", limit: Int = 30): String {
        val all = dir.listFiles()?.filterNot { it.name.startsWith(".") && it.isDirectory && it.canonicalFile == trashC } ?: throw FileFailure("FAILED: cannot read ${rel(dir)} (no storage access?).")
        val sorted = when (sort) { "date", "newest", "recent" -> all.sortedByDescending { it.lastModified() }; "size", "biggest" -> all.sortedByDescending { if (it.isFile) it.length() else 0L }
            else -> all.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) }
        return "${rel(dir)}: ${all.size} items (${all.count { it.isDirectory }} folders). " + sorted.take(limit).joinToString("; ") { if (it.isDirectory) it.name + "/" else "${it.name} (${human(it.length())})" } + if (all.size > limit) "; ...and ${all.size - limit} more" else ""
    }

    fun info(f: File): String =
        if (f.isDirectory) "${rel(f)}: folder, ${f.listFiles()?.size ?: 0} items, ${human(sizeOf(f))} in total, changed ${java.util.Date(f.lastModified())}."
        else "${rel(f)}: ${human(f.length())}, changed ${java.util.Date(f.lastModified())}."

    fun storage(): String {
        truncated = false
        val t = rootC.totalSpace; val free = rootC.usableSpace
        val tops = (rootC.listFiles() ?: emptyArray()).filter { it.isDirectory && !skipDir(it) }.map { it.name to sizeOf(it) }.sortedByDescending { it.second }.take(5)
        return "Storage: ${human(t - free)} used of ${human(t)}, ${human(free)} free. Biggest folders: " + tops.joinToString("; ") { "${it.first} ${human(it.second)}" } + "." + truncNote()
    }

    fun biggestFiles(dir: File, n: Int = 8): List<File> { truncated = false; return walk(dir).filter { it.isFile }.sortedByDescending { it.length() }.take(n).toList() }
    fun recentFiles(dir: File, n: Int = 8): List<File> { truncated = false; return walk(dir).filter { it.isFile }.sortedByDescending { it.lastModified() }.take(n).toList() }

    fun biggest(dir: File, n: Int = 8): String {
        val l = biggestFiles(dir, n)
        return if (l.isEmpty()) "No files in ${rel(dir)}." else "Biggest files in ${rel(dir)}: " + l.joinToString("; ") { "${rel(it)} ${human(it.length())}" } + truncNote()
    }

    fun recent(dir: File, n: Int = 8): String {
        val l = recentFiles(dir, n)
        return if (l.isEmpty()) "No files in ${rel(dir)}." else "Newest in ${rel(dir)}: " + l.joinToString("; ") { "${rel(it)} (${human(it.length())})" } + truncNote()
    }

    private fun hash(f: File): String { val md = MessageDigest.getInstance("SHA-1"); f.inputStream().use { i -> val b = ByteArray(65536); while (true) { val r = i.read(b); if (r < 0) break; md.update(b, 0, r) } }; return md.digest().joinToString("") { "%02x".format(it) } }

    /** Groups of identical files (same size, then same content hash). */
    fun duplicates(dir: File): List<List<File>> = duplicatesOf(walk(dir).filter { it.isFile }.toList())

    /** Same as [duplicates] but over a list you already picked (for example only photos). Oldest copy first in each group. */
    fun duplicatesOf(files: List<File>): List<List<File>> =
        files.filter { it.isFile && it.length() > 0 }.distinctBy { it.canonicalPath }.groupBy { it.length() }.values.filter { it.size > 1 }
            .flatMap { g -> g.groupBy { hash(it) }.values.filter { it.size > 1 } }.map { it.sortedBy { f -> f.lastModified() } }

    /** Folders that hold nothing, or only other empty folders. Never the storage root, the top-level folders, Android or hidden folders. Deepest first. */
    fun emptyFolders(dir: File): List<File> {
        val out = ArrayList<File>()
        fun protectedDir(d: File) = d.canonicalFile == rootC || d.canonicalFile.parentFile?.canonicalFile == rootC || rel(d).split('/').any { it.startsWith(".") } || rel(d).startsWith("Android")
        fun visit(d: File): Boolean {   // true when d is empty (or only empty folders)
            if (skipDir(d)) return false
            val kids = d.listFiles() ?: return false
            var empty = true
            for (k in kids) { if (k.isDirectory) { if (!visit(k)) empty = false } else empty = false }
            if (empty && !protectedDir(d)) out += d
            return empty
        }
        visit(inside(dir))
        return out
    }

    /** Removes one folder only if it is still empty (nothing to lose, so no trash). */
    fun removeEmptyFolder(d: File): Boolean {
        val c = inside(d)
        if (c == rootC || c == trashC || c.listFiles()?.isEmpty() != true) return false
        return c.delete() && !c.exists()
    }

    fun readText(f: File, max: Int = 1500): String {
        if (!f.isFile) throw FileFailure("FAILED: ${rel(f)} is not a file.")
        val t = f.bufferedReader().use { r -> val b = CharArray(max + 1); val n = r.read(b); if (n <= 0) "" else String(b, 0, n) }
        if (t.take(512).any { it == '\u0000' }) throw FileFailure("FAILED: ${rel(f)} is not a text file (${human(f.length())}). Use open or share for it.")
        return if (t.length > max) t.take(max) + "... (cut; the file is ${human(f.length())})" else t
    }

    // ---------- changing ----------
    private fun remember(desc: String, inverse: () -> String) { undo.addLast(desc to inverse); while (undo.size > 25) undo.removeFirst() }

    fun mkdir(parent: File, name: String): String {
        if (name.isBlank() || name.contains('/')) throw FileFailure("FAILED: a folder name cannot be empty or contain /.")
        val d = File(parent, name); val existed = d.exists()
        if (!existed) d.mkdirs()
        if (!d.isDirectory) throw FileFailure("FAILED: could not create the folder $name in ${rel(parent)}.")
        if (!existed) emit("mkdir", d)
        if (!existed) remember("create folder $name") { if (d.list().isNullOrEmpty()) { d.delete(); "Removed the empty folder $name." } else "The folder $name is no longer empty, so I left it." }
        return "VERIFIED: ${if (existed) "folder already existed" else "created folder"} ${rel(d)}."
    }

    fun write(f: File, text: String, append: Boolean): String {
        f.parentFile?.mkdirs(); val before = if (f.exists()) f.length() else -1L
        val backup = if (f.exists() && !append) f.readBytes() else null
        if (append) f.appendText(text) else f.writeText(text)
        if (!f.exists()) throw FileFailure("FAILED: ${f.name} was not written.")
        emit(if (before < 0) "create" else "write", f)
        remember("write ${f.name}") { if (backup != null) { f.writeBytes(backup); "Restored the old text of ${f.name}." } else if (before < 0) { f.delete(); "Removed the new file ${f.name}." } else "Cannot undo an append." }
        return "VERIFIED: ${rel(f)} now has ${human(f.length())}."
    }

    fun rename(f: File, newName: String): String {
        if (newName.isBlank() || newName.contains('/')) throw FileFailure("FAILED: the new name cannot be empty or contain /.")
        val to = File(f.parentFile, newName)
        if (to.exists()) throw FileFailure("FAILED: ${rel(to)} already exists. Choose another name.")
        val old = f.name
        if (!f.renameTo(to) || !to.exists() || f.exists()) throw FileFailure("FAILED: could not rename $old.")
        emit("rename", to, "${rel(to.parentFile)}/$old".replace("//", "/"))
        remember("rename $old") { if (to.renameTo(File(to.parentFile, old))) "Renamed it back to $old." else "Could not rename it back." }
        return "VERIFIED: renamed $old to ${rel(to)}."
    }

    private fun moveRaw(src: File, dst: File) {
        if (src.renameTo(dst)) return
        if (src.isDirectory) src.copyRecursively(dst, false) else src.copyTo(dst, false)
        if (!dst.exists()) throw FileFailure("FAILED: could not move ${src.name}.")
        src.deleteRecursively()
    }

    fun move(src: File, dir: File): String {
        if (src.isDirectory && within(dir, src)) throw FileFailure("FAILED: cannot move a folder into itself.")
        if (src.parentFile?.canonicalFile == dir.canonicalFile) return "VERIFIED: ${src.name} is already in ${rel(dir)}."
        val to = uniqueTarget(dir, src.name); val from = src.canonicalFile
        moveRaw(src, to)
        if (!to.exists() || src.exists()) throw FileFailure("FAILED: ${from.name} did not move.")
        emit("move", to, rel(from))
        remember("move ${from.name}") { moveRaw(to, from); "Moved ${from.name} back to ${rel(from.parentFile)}." }
        return "VERIFIED: moved ${from.name} to ${rel(to)} and it is gone from the old place."
    }

    fun copy(src: File, dir: File, newName: String? = null): String {
        if (src.isDirectory && within(dir, src)) throw FileFailure("FAILED: cannot copy a folder into itself.")
        val to = uniqueTarget(dir, newName ?: src.name)
        if (src.isDirectory) src.copyRecursively(to, false) else src.copyTo(to, false)
        if (!to.exists() || sizeOf(to) != sizeOf(src)) throw FileFailure("FAILED: the copy of ${src.name} is incomplete.")
        emit("copy", to, rel(src))
        remember("copy ${src.name}") { delete(to, quiet = true); "Removed the copy ${to.name} (it is in the trash)." }
        return "VERIFIED: copied ${src.name} to ${rel(to)} (${human(sizeOf(to))})."
    }

    // ---------- trash ----------
    fun delete(f: File, quiet: Boolean = false): String {
        if (!quiet) runCatching { purgeOld(30) }
        if (f.canonicalFile == rootC || f.canonicalFile == trashC) throw FileFailure("FAILED: that folder cannot be deleted.")
        trash.mkdirs()
        val id = System.currentTimeMillis().toString() + (trash.list()?.size ?: 0)
        val slot = File(trash, id).also { it.mkdirs() }
        val orig = f.canonicalFile; val dest = File(slot, orig.name); val size = sizeOf(orig)
        moveRaw(orig, dest)
        if (orig.exists() || !dest.exists()) throw FileFailure("FAILED: ${orig.name} was not deleted.")
        index.appendText("$id\t${orig.path}\t${System.currentTimeMillis()}\n")
        emit("delete", orig)
        if (!quiet) remember("delete ${orig.name}") { restore(orig.name) }
        return "VERIFIED: deleted ${orig.name} (${human(size)}); it is in the Vani trash and can be restored."
    }

    /** Permanently removes trash items older than [days] so deleted files cannot fill the phone forever. Returns how many. */
    fun purgeOld(days: Int = 30): Int {
        if (!index.exists()) return 0
        val cutoff = System.currentTimeMillis() - days * 86_400_000L
        val keep = ArrayList<String>(); var gone = 0
        for (l in index.readLines()) {
            val p = l.split('\t'); val ts = p.getOrNull(2)?.toLongOrNull()
            if (p.size == 3 && ts != null && ts < cutoff) { File(trash, p[0]).deleteRecursively(); gone++ } else if (l.isNotBlank()) keep += l
        }
        if (gone > 0) index.writeText(keep.joinToString("\n", postfix = "\n"))
        return gone
    }

    private fun entries() = if (index.exists()) index.readLines().mapNotNull { l -> l.split('\t').takeIf { it.size == 3 && File(trash, it[0]).exists() } } else emptyList()

    fun listTrash(): String = entries().let { e -> if (e.isEmpty()) "The trash is empty." else "In the trash (${e.size}): " + e.takeLast(10).joinToString("; ") { File(it[1]).name } }

    /** Puts back the newest trashed item whose name contains [name] (or the newest one when blank). */
    fun restore(name: String = ""): String {
        val e = entries().lastOrNull { name.isBlank() || File(it[1]).name.contains(name, true) } ?: throw FileFailure("FAILED: nothing in the trash matches \"$name\".")
        val orig = File(e[1]); val slot = File(trash, e[0]); val item = File(slot, orig.name)
        if (!item.exists()) throw FileFailure("FAILED: the trashed item is missing.")
        orig.parentFile?.mkdirs()
        val to = uniqueTarget(orig.parentFile!!, orig.name)
        moveRaw(item, to); slot.deleteRecursively()
        index.writeText(index.readLines().filterNot { it.startsWith(e[0] + "\t") }.joinToString("\n", postfix = "\n"))
        if (!to.exists()) throw FileFailure("FAILED: could not restore ${orig.name}.")
        emit("restore", to)
        return "VERIFIED: restored ${orig.name} to ${rel(to)}."
    }

    fun emptyTrash(): String { val n = entries().size; trash.deleteRecursively(); emit("refresh", rootC); return "VERIFIED: permanently deleted $n items from the trash." }

    fun undoLast(): String {
        val (d, run) = undo.removeLastOrNull() ?: throw FileFailure("FAILED: nothing to undo in this session.")
        return "Undid: $d. " + run().also { emit("refresh", rootC) }
    }

    // ---------- zip ----------
    fun zip(items: List<File>, out: File): String {
        val target = uniqueTarget(out.parentFile ?: rootC, out.name)
        val seen = HashSet<String>()
        ZipOutputStream(target.outputStream().buffered()).use { z ->
            for (it in items) {
                val base = it.canonicalFile.parentFile
                val files = if (it.isDirectory) walk(it).filter { f -> f.isFile }.toList() else listOf(it)
                for (f in files) {
                    if (f.canonicalFile == target.canonicalFile) continue   // zipping a folder that will hold the zip itself
                    var name = f.canonicalFile.relativeTo(base).path
                    if (!seen.add(name)) { var k = 2; while (!seen.add("$k/$name")) k++; name = "$k/$name" }   // two items with the same name
                    z.putNextEntry(ZipEntry(name)); f.inputStream().use { i -> i.copyTo(z) }; z.closeEntry()
                }
            }
        }
        if (!target.exists() || target.length() == 0L) throw FileFailure("FAILED: the zip was not created.")
        emit("zip", target)
        remember("zip ${target.name}") { delete(target, quiet = true); "Removed ${target.name}." }
        return "VERIFIED: created ${rel(target)} (${human(target.length())})."
    }

    fun unzip(zip: File, dir: File): String {
        val out = uniqueTarget(dir, zip.nameWithoutExtension); var n = 0
        out.mkdirs()
        val room = (dir.usableSpace - 100L * 1048576).coerceAtLeast(0L); var total = 0L
        try {
            ZipInputStream(zip.inputStream().buffered()).use { z ->
                while (true) {
                    val e = z.nextEntry ?: break
                    val f = File(out, e.name)
                    if (!f.canonicalPath.startsWith(out.canonicalPath + File.separator)) throw FileFailure("FAILED: the zip contains an unsafe path, so I stopped.")
                    if (e.isDirectory) { f.mkdirs(); continue }
                    if (++n > MAX_UNZIP_ENTRIES) throw FileFailure("FAILED: the zip holds more than $MAX_UNZIP_ENTRIES files, so I stopped.")
                    f.parentFile?.mkdirs()
                    f.outputStream().use { o ->
                        val b = ByteArray(65536)
                        while (true) {
                            val r = z.read(b); if (r < 0) break
                            total += r
                            if (total > room) throw FileFailure("FAILED: unzipping needs more space than the phone has free, so I stopped and removed the partial folder.")
                            o.write(b, 0, r)
                        }
                    }
                }
            }
        } catch (t: Throwable) { out.deleteRecursively(); throw t }
        emit("unzip", out)
        remember("unzip ${zip.name}") { delete(out, quiet = true); "Removed the unzipped folder ${out.name}." }
        return "VERIFIED: unzipped $n files into ${rel(out)}."
    }

    fun displayPath(f: File) = rel(f)
}
