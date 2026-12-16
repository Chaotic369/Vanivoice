package com.vani.app.git

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Read, create, edit, delete, move and search files and folders inside ONE cloned repo.
 * Every path is relative to the repo; it can never leave it and never touch .git.
 * Big output is paged (offset / cursor) so a long session can walk a whole repo in many small calls.
 */
class RepoFiles(root: File) {
    companion object {
        const val PAGE = 12_000
        private const val MAX_WRITE = 2_000_000
        private const val MAX_SEARCH_FILE = 1_000_000L
        private const val MAX_UNDERSTAND_FILE = 300_000L
        private const val SKIM_CHARS = 6_000
        private val SKIP_DIRS = setOf(".git", "node_modules", "build", ".gradle", ".idea", "dist", "__pycache__", ".next", "target", "venv", ".venv")
        private val BINARY_EXT = setOf("png", "jpg", "jpeg", "gif", "webp", "ico", "bmp", "pdf", "zip", "jar", "aar", "apk", "aab", "so", "dex", "class",
            "mp3", "mp4", "wav", "ogg", "mkv", "ttf", "otf", "woff", "woff2", "keystore", "jks", "p12", "bin", "dat", "db", "sqlite", "7z", "gz", "tar", "exe", "dll")
        private val NOISE = setOf("package-lock.json", "yarn.lock", "pnpm-lock.yaml", "gradlew", "gradlew.bat")
        private val SECRET_NAME = Regex("(?i).*\\.(jks|p12|keystore)$|(^|.*/)\\.env$")
        private val SECRET_TEXT = Regex("ghp_[A-Za-z0-9]{20,}|github_pat_[A-Za-z0-9_]{20,}")
        private val KEY_FILES = setOf("readme.md", "readme", "package.json", "build.gradle.kts", "build.gradle", "settings.gradle.kts", "androidmanifest.xml",
            "cargo.toml", "pyproject.toml", "requirements.txt", "index.html", "main.kt", "mainactivity.kt", "app.js", "main.py", "go.mod", "pom.xml", "makefile", "dockerfile")
    }

    private val base: File = root.canonicalFile

    private fun ok(say: String, details: String = "") = GitResult(true, say, details)
    private fun no(say: String, details: String = "") = GitResult(false, say, details)

    fun resolve(rel: String): File {
        val clean = rel.trim().replace('\\', '/').trimStart('/')
        val f = File(base, clean).canonicalFile
        require(f == base || f.path.startsWith(base.path + File.separator)) { "That path is outside the repository." }
        val inner = f.relativeTo(base).invariantSeparatorsPath
        require(inner.split('/').none { it.equals(".git", true) }) { "The .git folder is off limits." }
        return f
    }

    private fun rel(f: File) = f.relativeTo(base).invariantSeparatorsPath.ifEmpty { "." }

    private fun isText(f: File): Boolean {
        if (f.extension.lowercase() in BINARY_EXT || f.name in NOISE) return false
        return runCatching { f.inputStream().use { s -> val b = ByteArray(4096); val n = s.read(b); (0 until maxOf(n, 0)).none { b[it] == 0.toByte() } } }.getOrDefault(false)
    }

    private fun walk(dir: File): Sequence<File> = dir.walkTopDown().onEnter { it == dir || it.name !in SKIP_DIRS }.filter { it.isFile }

    private fun page(text: String, offset: Int): Pair<String, Int?> {
        val o = offset.coerceIn(0, text.length)
        val end = minOf(text.length, o + PAGE)
        return text.substring(o, end) to (if (end < text.length) end else null)
    }

    private fun size(n: Long) = if (n < 1024) "$n B" else if (n < 1024 * 1024) "${n / 1024} KB" else "${n / (1024 * 1024)} MB"

    fun run(action: String, path: String = "", content: String = "", find: String = "", replace: String = "", to: String = "",
            query: String = "", offset: Int = 0, cursor: String = "", all: Boolean = false, deep: Boolean = false, depth: Int = 0,
            confirmed: Boolean = false): GitResult = try {
        when (action) {
            "list_files" -> list(path, depth)
            "read_file" -> read(path, offset)
            "write_file" -> write(path, content, append = false)
            "append_file" -> write(path, content, append = true)
            "edit_file" -> edit(path, find, replace, all)
            "delete_file" -> delete(path, confirmed)
            "make_folder" -> mkdir(path)
            "move_file" -> move(path, to, confirmed)
            "search_files" -> search(query, path)
            "repo_map" -> map()
            "understand_repo" -> understand(cursor, deep)
            else -> no("I don't know the file action $action.")
        }
    } catch (e: IllegalArgumentException) {
        no(e.message ?: "Invalid path.")
    } catch (e: Exception) {
        no("File action failed: ${(e.message ?: e.javaClass.simpleName).take(160)}")
    }

    // ---- looking ----

    private fun list(path: String, depth: Int): GitResult {
        val d = resolve(path)
        if (!d.isDirectory) return no("${rel(d)} is not a folder.")
        val levels = depth.coerceIn(0, 6).let { if (it == 0) 1 else it }
        val lines = ArrayList<String>()
        var more = false
        fun visit(dir: File, level: Int) {
            val kids = dir.listFiles()?.filter { it.name != ".git" && (it.isFile || it.name !in SKIP_DIRS || level == 1) }
                ?.sortedWith(compareBy({ it.isFile }, { it.name.lowercase() })).orEmpty()
            for (k in kids) {
                if (lines.size >= 300) { more = true; return }
                val pad = "  ".repeat(level - 1)
                if (k.isDirectory) { lines.add("$pad${k.name}/"); if (level < levels && k.name !in SKIP_DIRS) visit(k, level + 1) }
                else lines.add("$pad${k.name} (${size(k.length())})")
            }
        }
        visit(d, 1)
        return ok("${rel(d)}: ${lines.size}${if (more) "+" else ""} entries.", lines.joinToString("\n") + if (more) "\n... more, list a subfolder." else "")
    }

    private fun read(path: String, offset: Int): GitResult {
        if (path.isBlank()) return no("Which file?")
        val f = resolve(path)
        if (!f.isFile) return no("${rel(f)} is not a file.")
        if (!isText(f)) return no("${rel(f)} is not a text file (${size(f.length())}).")
        val text = f.readText()
        val (chunk, next) = page(text, offset)
        val lines = text.count { it == '\n' } + 1
        val head = "${rel(f)}: $lines lines, ${text.length} chars, showing ${offset.coerceAtLeast(0)} to ${(offset.coerceAtLeast(0)) + chunk.length}."
        return if (next == null) ok(head, chunk) else ok("$head MORE: call read_file again with offset=$next.", chunk)
    }

    private fun search(query: String, path: String): GitResult {
        if (query.isBlank()) return no("What should I search for?")
        val dir = resolve(path)
        val q = query.lowercase()
        val hits = ArrayList<String>()
        var files = 0
        for (f in (if (dir.isFile) sequenceOf(dir) else walk(dir))) {
            if (f.length() > MAX_SEARCH_FILE || !isText(f)) continue
            files++
            f.useLines { ls -> ls.forEachIndexed { i, l -> if (hits.size < 40 && l.lowercase().contains(q)) hits.add("${rel(f)}:${i + 1}: ${l.trim().take(160)}") } }
            if (hits.size >= 40) break
        }
        return if (hits.isEmpty()) ok("No match for \"$query\" in $files files.")
        else ok("${hits.size}${if (hits.size >= 40) "+" else ""} matches for \"$query\".", hits.joinToString("\n"))
    }

    // ---- changing ----

    private fun guard(f: File, text: String): GitResult? {
        if (SECRET_NAME.matches(rel(f))) return no("Refused: ${f.name} looks like a secret file.")
        if (SECRET_TEXT.containsMatchIn(text)) return no("Refused: that text contains a GitHub token.")
        if (text.length > MAX_WRITE) return no("That is too big to write in one go. Send it in parts with append_file.")
        return null
    }

    private fun write(path: String, content: String, append: Boolean): GitResult {
        if (path.isBlank()) return no("Which file?")
        val f = resolve(path)
        if (f == base || f.isDirectory) return no("${rel(f)} is a folder.")
        guard(f, content)?.let { return it }
        val existed = f.exists()
        f.parentFile?.mkdirs()
        if (append) f.appendText(content) else f.writeText(content)
        val lines = f.readText().count { it == '\n' } + 1
        val verb = if (append) (if (existed) "Appended to" else "Created") else (if (existed) "Overwrote" else "Created")
        return ok("$verb ${rel(f)} ($lines lines, ${size(f.length())}). Say commit when ready.")
    }

    private fun edit(path: String, find: String, replace: String, all: Boolean): GitResult {
        if (path.isBlank()) return no("Which file?")
        if (find.isEmpty()) return no("What text should I replace?")
        val f = resolve(path)
        if (!f.isFile) return no("${rel(f)} does not exist.")
        if (!isText(f)) return no("${rel(f)} is not a text file.")
        val text = f.readText()
        val crlf = text.contains("\r\n")
        var from = find
        var into = replace
        var count = countOf(text, from)
        if (count == 0 && crlf && !find.contains("\r\n")) {
            from = find.replace("\n", "\r\n"); into = replace.replace("\n", "\r\n")
            count = countOf(text, from)
        }
        if (count == 0) return no("I can't find that text in ${rel(f)}. Read the file again and copy the exact lines.")
        if (count > 1 && !all) return no("That text appears $count times in ${rel(f)}. Add more surrounding lines to make it unique, or set all=true.")
        val out = if (all) text.replace(from, into) else text.replaceFirst(from, into)
        guard(f, out)?.let { return it }
        f.writeText(out)
        return ok("Edited ${rel(f)}: $count replacement${if (count == 1) "" else "s"}. Say commit when ready.")
    }

    private fun countOf(text: String, sub: String): Int {
        var c = 0
        var i = text.indexOf(sub)
        while (i >= 0) { c++; i = text.indexOf(sub, i + sub.length) }
        return c
    }

    private fun delete(path: String, confirmed: Boolean): GitResult {
        if (path.isBlank()) return no("Which file or folder?")
        val f = resolve(path)
        if (f == base) return no("I won't delete the whole repository folder. Use delete_repo.")
        if (!f.exists()) return no("${rel(f)} does not exist.")
        if (f.isDirectory) {
            val n = walk(f).count()
            if (n > 0 && !confirmed) return no("CONFIRM: this deletes folder ${rel(f)} with $n files. Say yes to go ahead.")
            f.deleteRecursively()
            return ok("Deleted folder ${rel(f)} ($n files). Say commit when ready.")
        }
        f.delete()
        return ok("Deleted ${rel(f)}. Say commit when ready.")
    }

    private fun mkdir(path: String): GitResult {
        if (path.isBlank()) return no("Which folder?")
        val d = resolve(path)
        if (d.isFile) return no("${rel(d)} is a file.")
        if (d.isDirectory) return ok("${rel(d)} already exists.")
        d.mkdirs()
        File(d, ".gitkeep").writeText("")   // git does not keep empty folders
        return ok("Created folder ${rel(d)} with a .gitkeep so git keeps it.")
    }

    private fun move(from: String, to: String, confirmed: Boolean): GitResult {
        if (from.isBlank() || to.isBlank()) return no("Move which file, and where to?")
        val a = resolve(from)
        val b = resolve(to)
        if (!a.exists()) return no("${rel(a)} does not exist.")
        if (a == base) return no("I can't move the repository folder.")
        if (b.exists() && !confirmed) return no("CONFIRM: ${rel(b)} already exists and would be replaced. Say yes to go ahead.")
        if (b.canonicalPath.startsWith(a.canonicalPath + File.separator)) return no("I can't move a folder into itself.")
        b.parentFile?.mkdirs()
        if (a.isDirectory && b.exists()) b.deleteRecursively()
        Files.move(a.toPath(), b.toPath(), StandardCopyOption.REPLACE_EXISTING)
        return ok("Moved ${rel(a)} to ${rel(b)}. Say commit when ready.")
    }

    // ---- understanding the whole repo ----

    private fun priority(f: File): Int {
        val n = f.name.lowercase()
        val p = rel(f).lowercase()
        return when {
            n.startsWith("readme") -> 0
            n in KEY_FILES -> 1
            n.endsWith(".md") || p.startsWith("docs/") -> 2
            "/test/" in "/$p" || "tests/" in p -> 5
            else -> 3
        }
    }

    private fun readable(): List<File> = walk(base).filter { it.length() in 1..MAX_UNDERSTAND_FILE && isText(it) }
        .sortedWith(compareBy({ priority(it) }, { rel(it) })).toList()

    /** One call: size, languages, top folders, key files, a depth-3 tree and the start of the README. */
    private fun map(): GitResult {
        val files = walk(base).toList()
        if (files.isEmpty()) return ok("The repository is empty.")
        val total = files.sumOf { it.length() }
        val langs = files.groupBy { it.extension.lowercase().ifEmpty { it.name } }.mapValues { it.value.size }.entries.sortedByDescending { it.value }.take(8)
            .joinToString { "${it.key} ${it.value}" }
        val key = files.filter { it.name.lowercase() in KEY_FILES }.map { rel(it) }.take(12)
        val tree = list("", 3).details.lines().take(120).joinToString("\n")
        val readme = files.firstOrNull { it.parentFile == base && it.name.lowercase().startsWith("readme") && isText(it) }?.readText()?.take(1500).orEmpty()
        val text = buildString {
            append("Files by type: $langs\n")
            if (key.isNotEmpty()) append("Key files: ${key.joinToString()}\n")
            append("\nTree (3 levels):\n$tree\n")
            if (readme.isNotBlank()) append("\nREADME start:\n$readme\n")
            append("\nNext: understand_repo to read the code in order, or read_file / search_files for one thing.")
        }
        return ok("${files.size} files, ${size(total)}.", text.take(PAGE))
    }

    /**
     * Walks every readable file in a fixed order, one page per call. cursor is "fileIndex:charOffset".
     * Skim mode (default) gives the first 6000 chars of each file; deep=true gives all of it.
     */
    private fun understand(cursor: String, deep: Boolean): GitResult {
        val files = readable()
        if (files.isEmpty()) return ok("There are no readable text files in this repository.")
        var i = cursor.substringBefore(':').toIntOrNull()?.coerceAtLeast(0) ?: 0
        var off = cursor.substringAfter(':', "0").toIntOrNull()?.coerceAtLeast(0) ?: 0
        val sb = StringBuilder()
        var budget = PAGE
        val first = i
        while (i < files.size && budget > 300) {
            val f = files[i]
            val text = f.readText()
            val limit = if (deep) text.length else minOf(text.length, SKIM_CHARS)
            if (off >= limit) { i++; off = 0; continue }
            if (off == 0) { val h = "\n=== ${rel(f)} (${text.length} chars) ===\n"; sb.append(h); budget -= h.length }
            val end = minOf(limit, off + budget)
            sb.append(text, off, end)
            budget -= end - off
            if (end >= limit) {
                if (!deep && limit < text.length) sb.append("\n... [skimmed, ${text.length - limit} more chars: read_file ${rel(f)} offset=$limit]")
                i++; off = 0
            } else off = end
        }
        return if (i >= files.size) ok("Finished: read ${files.size - first} more files, that is the whole repository (${files.size} files).", sb.toString())
        else ok("Files ${first + 1} to ${i + 1} of ${files.size}. MORE: call understand_repo with cursor=$i:$off${if (deep) " deep=true" else ""}.", sb.toString())
    }
}
