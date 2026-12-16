package com.vani.app.executor

import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.Inflater
import java.util.zip.ZipFile

/**
 * Text out of files, so "find the PDF that mentions electricity bill" can look INSIDE files.
 * Plain text types, Office/OpenDocument files (zip + xml) and PDFs with real text. Scanned PDFs (pictures of text) have no text to read here.
 * Pure Kotlin/JVM, unit-tested on a computer.
 */
object TextExtract {
    val PLAIN = setOf("txt", "md", "csv", "tsv", "json", "xml", "html", "htm", "log", "srt", "vcf", "ics", "yaml", "yml", "ini", "conf", "kt", "java", "py", "js", "ts", "sql", "tex")
    val ZIPPED = setOf("docx", "pptx", "xlsx", "odt", "odp", "ods")
    fun supports(f: File) = f.extension.lowercase().let { it in PLAIN || it in ZIPPED || it == "pdf" }

    private const val MAX_PLAIN_BYTES = 8L * 1024 * 1024
    private const val MAX_PDF_BYTES = 40L * 1024 * 1024

    /** The readable text of [f] (empty when there is none or the type is unknown). Never throws. */
    fun extract(f: File, maxChars: Int = 300_000): String = try {
        val ext = f.extension.lowercase()
        when {
            ext in PLAIN -> if (f.length() > MAX_PLAIN_BYTES) "" else f.bufferedReader(Charsets.UTF_8).use { r -> val b = CharArray(maxChars); val n = r.read(b); if (n <= 0) "" else String(b, 0, n) }
            ext in ZIPPED -> zipped(f, ext, maxChars)
            ext == "pdf" -> if (f.length() > MAX_PDF_BYTES) "" else PdfText.extract(f.readBytes(), maxChars)
            else -> ""
        }
    } catch (e: Throwable) { "" }

    private fun zipped(f: File, ext: String, maxChars: Int): String {
        val want: (String) -> Boolean = when (ext) {
            "docx" -> { n -> n == "word/document.xml" || (n.startsWith("word/header") || n.startsWith("word/footer")) && n.endsWith(".xml") }
            "pptx" -> { n -> (n.startsWith("ppt/slides/slide") || n.startsWith("ppt/notesSlides/")) && n.endsWith(".xml") }
            "xlsx" -> { n -> n == "xl/sharedStrings.xml" || n.startsWith("xl/worksheets/sheet") && n.endsWith(".xml") }
            else -> { n -> n == "content.xml" }
        }
        val sb = StringBuilder()
        ZipFile(f).use { z ->
            for (e in z.entries()) {
                if (sb.length >= maxChars) break
                if (e.isDirectory || !want(e.name)) continue
                val xml = z.getInputStream(e).use { i -> String(i.readNBytes(2 * 1024 * 1024), Charsets.UTF_8) }
                sb.append(stripXml(xml)).append('\n')
            }
        }
        return sb.toString().take(maxChars)
    }

    fun stripXml(xml: String): String {
        val x = xml.replace(Regex("</(w:p|a:p|text:p|text:h|row|si)>"), "\n").replace(Regex("<[^>]*>"), " ")
        val un = x.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
            .replace(Regex("&#(\\d+);")) { m -> m.groupValues[1].toIntOrNull()?.let { String(Character.toChars(it)) } ?: "" }
        return un.replace(Regex("[ \\t]+"), " ").replace(Regex("\\s*\\n\\s*"), "\n").trim()
    }
}

/**
 * A small PDF text reader: inflates the page streams, reads the text operators (Tj, TJ) and turns font codes back into letters with the
 * file's own ToUnicode tables. All fonts of a file share one table, which is right for nearly every real document and good enough for searching.
 */
object PdfText {
    private class Maps { val w1 = HashMap<Int, String>(); val w2 = HashMap<Int, String>() }

    fun extract(bytes: ByteArray, maxChars: Int = 300_000): String {
        val s = String(bytes, Charsets.ISO_8859_1)
        val maps = Maps(); val contents = ArrayList<String>()
        var inflated = 0L
        var from = 0
        while (true) {
            val k = s.indexOf("stream", from); if (k < 0) break
            from = k + 6
            if (k >= 3 && s.startsWith("end", k - 3)) continue
            var ds = k + 6
            if (ds < s.length && s[ds] == '\r') ds++
            if (ds < s.length && s[ds] == '\n') ds++ else if (ds == k + 6) continue
            val de = s.indexOf("endstream", ds); if (de < 0) break
            from = de + 9
            val objStart = s.lastIndexOf("obj", k).let { if (it < 0) maxOf(0, k - 400) else it }
            val dict = s.substring(objStart, k)
            if (dict.contains("/Image") || dict.contains("/Length1") || dict.contains("/FontFile") || dict.contains("/ObjStm") || dict.contains("/XRef")) continue
            var end = de; while (end > ds && (s[end - 1] == '\n' || s[end - 1] == '\r')) end--
            val raw = bytes.copyOfRange(ds, end)
            val text: String = if (dict.contains("/Filter")) {
                if (!dict.contains("FlateDecode") || dict.contains("ASCII85") || dict.contains("LZW") || dict.contains("DCTDecode") || dict.contains("JBIG2")) continue
                val d = inflate(raw, 12 * 1024 * 1024) ?: continue
                inflated += d.size; if (inflated > 64L * 1024 * 1024) break
                String(d, Charsets.ISO_8859_1)
            } else String(raw, Charsets.ISO_8859_1)
            when {
                text.contains("beginbfchar") || text.contains("beginbfrange") -> parseCMap(text, maps)
                BT.containsMatchIn(text) -> contents += text
            }
        }
        val sb = StringBuilder()
        for (c in contents) { if (sb.length >= maxChars) break; sb.append(readContent(c, maps)).append('\n') }
        return sb.toString().replace(Regex("[ \\t]+"), " ").replace(Regex("\\s*\\n\\s*"), "\n").trim().take(maxChars)
    }

    private val BT = Regex("\\bBT\\b")

    private fun inflate(raw: ByteArray, max: Int): ByteArray? {
        val inf = Inflater()
        return try {
            inf.setInput(raw)
            val out = ByteArrayOutputStream(); val buf = ByteArray(16384)
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                out.write(buf, 0, n)
                if (out.size() > max) break
            }
            if (out.size() == 0) null else out.toByteArray()
        } catch (e: Exception) { null } finally { inf.end() }
    }

    // ---- ToUnicode tables
    private val BFCHAR = Regex("beginbfchar(.*?)endbfchar", RegexOption.DOT_MATCHES_ALL)
    private val BFRANGE = Regex("beginbfrange(.*?)endbfrange", RegexOption.DOT_MATCHES_ALL)
    private val PAIR = Regex("<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>")
    private val RANGE = Regex("<([0-9A-Fa-f]+)>\\s*<([0-9A-Fa-f]+)>\\s*(?:<([0-9A-Fa-f]+)>|\\[([^\\]]*)\\])")
    private val HEX = Regex("<([0-9A-Fa-f]+)>")

    private fun utf16(hex: String): String {
        val h = if (hex.length % 4 == 2) "00$hex" else hex
        val sb = StringBuilder(); var i = 0
        while (i + 4 <= h.length) { sb.append(h.substring(i, i + 4).toInt(16).toChar()); i += 4 }
        return sb.toString()
    }
    private fun put(m: Maps, srcHex: String, v: String) {
        val code = srcHex.toLongOrNull(16)?.toInt() ?: return
        if (srcHex.length <= 2) m.w1[code] = v else if (srcHex.length <= 4) m.w2[code] = v
    }
    private fun parseCMap(t: String, m: Maps) {
        for (sec in BFCHAR.findAll(t)) for (p in PAIR.findAll(sec.groupValues[1])) put(m, p.groupValues[1], utf16(p.groupValues[2]))
        for (sec in BFRANGE.findAll(t)) for (r in RANGE.findAll(sec.groupValues[1])) {
            val src = r.groupValues[1]; val lo = src.toLongOrNull(16) ?: continue; val hi = r.groupValues[2].toLongOrNull(16) ?: continue
            if (hi < lo || hi - lo > 65535) continue
            val width = src.length
            if (r.groupValues[3].isNotEmpty()) {
                val base = utf16(r.groupValues[3])
                if (base.isEmpty()) continue
                for (c in lo..hi) put(m, c.toString(16).padStart(width, '0'), base.dropLast(1) + (base.last() + (c - lo).toInt()))
            } else {
                val items = HEX.findAll(r.groupValues[4]).map { utf16(it.groupValues[1]) }.toList()
                for ((i, v) in items.withIndex()) if (lo + i <= hi) put(m, (lo + i).toString(16).padStart(width, '0'), v)
            }
        }
    }

    // ---- page content
    private fun decode(b: ByteArray, m: Maps): String {
        if (m.w2.isNotEmpty() && b.size >= 2 && b.size % 2 == 0) {
            var hits = 0; val sb = StringBuilder(); var i = 0
            while (i + 1 < b.size) { val code = ((b[i].toInt() and 255) shl 8) or (b[i + 1].toInt() and 255); m.w2[code]?.let { sb.append(it); hits++ }; i += 2 }
            if (hits * 2 >= b.size / 2) return sb.toString()
        }
        val sb = StringBuilder()
        for (x in b) { val c = x.toInt() and 255; val v = m.w1[c]; if (v != null) sb.append(v) else if (c >= 32 || c == 10) sb.append(c.toChar()) }
        return sb.toString()
    }

    private fun readContent(t: String, m: Maps): String {
        val sb = StringBuilder(); val n = t.length; var i = 0; var inArray = false
        fun isDelim(c: Char) = c.isWhitespace() || c in "()<>[]{}/%"
        while (i < n) {
            val c = t[i]
            when {
                c == '(' -> {
                    val bytes = ByteArrayOutputStream(); var depth = 1; i++
                    while (i < n && depth > 0) {
                        val d = t[i]
                        when {
                            d == '\\' && i + 1 < n -> {
                                val e = t[i + 1]; i += 2
                                when (e) {
                                    'n' -> bytes.write(10); 'r' -> bytes.write(13); 't' -> bytes.write(9); 'b' -> bytes.write(8); 'f' -> bytes.write(12)
                                    '\n' -> {}
                                    '\r' -> { if (i < n && t[i] == '\n') i++ }
                                    in '0'..'7' -> { var v = e - '0'; var k = 0; while (k < 2 && i < n && t[i] in '0'..'7') { v = v * 8 + (t[i] - '0'); i++; k++ }; bytes.write(v and 255) }
                                    else -> bytes.write(e.code and 255)
                                }
                            }
                            d == '(' -> { depth++; bytes.write(d.code); i++ }
                            d == ')' -> { depth--; if (depth > 0) bytes.write(d.code); i++ }
                            else -> { bytes.write(d.code and 255); i++ }
                        }
                    }
                    sb.append(decode(bytes.toByteArray(), m))
                }
                c == '<' && i + 1 < n && t[i + 1] == '<' -> i += 2
                c == '<' -> {
                    val e = t.indexOf('>', i); if (e < 0) break
                    val hex = t.substring(i + 1, e).filter { !it.isWhitespace() }.let { if (it.length % 2 == 1) it + "0" else it }
                    if (hex.all { it.isLetterOrDigit() }) {
                        val b = ByteArray(hex.length / 2) { k -> (hex.substring(k * 2, k * 2 + 2).toIntOrNull(16) ?: 0).toByte() }
                        sb.append(decode(b, m))
                    }
                    i = e + 1
                }
                c == '[' -> { inArray = true; i++ }
                c == ']' -> { inArray = false; i++ }
                c == '/' -> { i++; while (i < n && !isDelim(t[i])) i++ }
                c == '-' || c == '.' || c in '0'..'9' -> {
                    val st = i; i++
                    while (i < n && (t[i] in '0'..'9' || t[i] == '.')) i++
                    if (inArray && (t.substring(st, i).toDoubleOrNull() ?: 0.0) < -180.0) sb.append(' ')
                }
                c.isLetter() || c == '\'' || c == '"' || c == '*' -> {
                    val st = i; i++
                    while (i < n && !isDelim(t[i])) i++
                    when (t.substring(st, i)) { "Td", "TD", "T*", "Tm", "'", "\"" -> sb.append(' '); "ET" -> sb.append('\n') }
                }
                else -> i++
            }
        }
        return sb.toString()
    }
}

/** Looks for words INSIDE files (and in their names). Newest files are read first, so a time limit costs only the oldest ones. */
class ContentSearch(private val clock: () -> Long = { System.currentTimeMillis() }) {
    class Hit(val file: File, val snippet: String, val score: Int)
    class Result(val hits: List<Hit>, val scanned: Int, val complete: Boolean, val unreadable: Int)

    companion object {
        private val STOP = setOf("find", "search", "look", "the", "a", "an", "that", "which", "who", "mentions", "mention", "mentioning", "mentioned", "containing", "contains", "contain", "with", "has", "have",
            "having", "pdf", "pdfs", "file", "files", "document", "documents", "doc", "docs", "docx", "in", "inside", "of", "for", "my", "me", "text", "word", "words", "about", "says", "saying", "named", "called",
            "kar", "karo", "wali", "wala", "waali", "waala", "mein", "me", "mera", "meri", "ki", "ka", "ko", "dhundo", "dhoondo", "khojo", "likha", "hai", "jisme")
        fun tokens(q: String): List<String> =
            q.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() && it !in STOP }.map { if (it.length > 3 && it.endsWith("s")) it.dropLast(1) else it }.distinct()
    }

    fun search(candidates: List<File>, query: String, limit: Int = 8, budgetMs: Long = 20_000): Result {
        val toks = tokens(query)
        if (toks.isEmpty()) return Result(emptyList(), 0, true, 0)
        val start = clock()
        val hits = ArrayList<Hit>(); var scanned = 0; var unreadable = 0; var complete = true
        for (f in candidates.sortedByDescending { it.lastModified() }) {
            if (clock() - start > budgetMs) { complete = false; break }
            val readable = TextExtract.supports(f)
            val name = f.name.lowercase()
            val text = if (readable) TextExtract.extract(f).also { scanned++; if (it.isEmpty()) unreadable++ } else ""
            val low = text.lowercase()
            if (!toks.all { it in low || it in name }) continue
            val score = toks.sumOf { t -> minOf(20, Regex.escape(t).toRegex().findAll(low).count()) } + toks.count { it in name } * 5
            val firstAt = toks.mapNotNull { t -> low.indexOf(t).takeIf { it >= 0 } }.minOrNull()
            val snippet = if (firstAt == null) "(matches the file name)" else text.substring(maxOf(0, firstAt - 50), minOf(text.length, firstAt + 90)).replace(Regex("\\s+"), " ").trim()
            hits += Hit(f, snippet, score)
        }
        return Result(hits.sortedByDescending { it.score }.take(limit), scanned, complete, unreadable)
    }
}
