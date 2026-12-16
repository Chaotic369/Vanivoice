package com.vani.app.executor

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * Bigger file jobs built on [FileOps]: one-command cleanup, "last 3 photos", rename screenshots by date.
 * Pure Kotlin/JVM so it is unit-tested on a computer. Nothing here deletes for good: files go to the Vani trash.
 */
class CleanupPlan(val apks: List<File>, val dupePhotos: List<File>, val bigWhatsApp: List<File>, val emptyFolders: List<File>) {
    /** Every file the cleanup would put in the trash (one file is never counted twice). */
    val files: List<File> get() = (apks + dupePhotos + bigWhatsApp).distinctBy { it.path }
    val bytes: Long get() = files.sumOf { it.length() }
    val isEmpty: Boolean get() = files.isEmpty() && emptyFolders.isEmpty()
}

class SmartFiles(private val fo: FileOps, private val root: File) {
    companion object {
        val IMAGE_EXT = setOf("jpg", "jpeg", "png", "webp", "heic", "heif", "gif", "bmp")
        private val PHOTO_DIRS = listOf("DCIM/Camera", "DCIM", "Pictures")
        private val SHOT_DIRS = listOf("Pictures/Screenshots", "DCIM/Screenshots", "Screenshots", "Pictures/Screenshot")
        private val PHOTO_SCAN_DIRS = listOf("DCIM", "Pictures", "Download", "Android/media/com.whatsapp/WhatsApp/Media", "WhatsApp/Media")
        private val WHATSAPP_DIRS = listOf("Android/media/com.whatsapp/WhatsApp/Media", "Android/media/com.whatsapp.w4b/WhatsApp Business/Media", "WhatsApp/Media")
        private val SHOT_NAME = Regex("""(\d{4})[-_]?(\d{2})[-_]?(\d{2})[-_ T]?(\d{2})[-_:.]?(\d{2})[-_:.]?(\d{2})""")
        fun isImage(f: File) = f.extension.lowercase() in IMAGE_EXT

        /** "Screenshot 2025-12-10 14.22.33.png" for a file taken at [ms]. */
        fun dateName(ext: String, ms: Long, tz: TimeZone = TimeZone.getDefault()): String =
            "Screenshot " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).apply { timeZone = tz }.format(Date(ms)) + if (ext.isEmpty()) "" else ".$ext"

        /** When the shot was taken: the stamp in its name when it has one (Screenshot_20251210-142233.png), else the file's own time. */
        fun takenAt(f: File, tz: TimeZone = TimeZone.getDefault()): Long {
            val m = SHOT_NAME.find(f.nameWithoutExtension) ?: return f.lastModified()
            val g = m.groupValues.drop(1).map { it.toInt() }
            if (g[0] !in 2000..2100 || g[1] !in 1..12 || g[2] !in 1..31 || g[3] > 23 || g[4] > 59 || g[5] > 59) return f.lastModified()
            return java.util.Calendar.getInstance(tz).apply { clear(); set(g[0], g[1] - 1, g[2], g[3], g[4], g[5]) }.timeInMillis
        }
    }

    private fun dirs(list: List<String>) = list.map { File(root, it) }.filter { it.isDirectory }

    // ------------------------------------------------------------------ 2. smart cleanup
    fun plan(apkDays: Int = 7, bigMB: Double = 100.0): CleanupPlan {
        val apks = fo.select(root, "*.apk", olderDays = apkDays)
        val images = PHOTO_SCAN_DIRS.let { dirs(it) }.flatMap { d -> fo.select(d, "") }.filter { isImage(it) && !it.name.startsWith(".") }.distinctBy { it.canonicalPath }
        // keep the oldest copy of every identical photo, the rest are the duplicates
        val dupes = fo.duplicatesOf(images).flatMap { it.drop(1) }
        val big = dirs(WHATSAPP_DIRS).flatMap { d -> fo.select(d, "", minMB = bigMB) }.filter { !it.name.startsWith(".") }
        val empties = fo.emptyFolders(root)
        return CleanupPlan(apks, dupes, big, empties)
    }

    fun describe(p: CleanupPlan, bigMB: Double = 100.0): String {
        if (p.isEmpty) return "Nothing to clean: no old APKs, no duplicate photos, no empty folders and no WhatsApp media over ${bigMB.toInt()} MB."
        fun part(name: String, l: List<File>) = if (l.isEmpty()) null else "$name ${l.size} (${FileOps.human(l.sumOf { it.length() })})"
        return listOfNotNull(part("old APKs", p.apks), part("duplicate photos", p.dupePhotos), part("WhatsApp media over ${bigMB.toInt()} MB", p.bigWhatsApp),
            if (p.emptyFolders.isEmpty()) null else "empty folders ${p.emptyFolders.size}").joinToString(", ") + ". Total ${FileOps.human(p.bytes)} in ${p.files.size} files."
    }

    /** Moves every planned file to the trash, then removes folders that are empty by now. Reports what was verified. */
    fun run(p: CleanupPlan): String {
        var done = 0; var bytes = 0L; var failed = 0
        for (f in p.files) {
            val size = f.length()
            val ok = runCatching { fo.delete(f, quiet = true) }.isSuccess && !f.exists()
            if (ok) { done++; bytes += size } else failed++
        }
        var folders = 0
        // new empty folders can appear once their files are gone, so look again
        for (d in fo.emptyFolders(root)) if (fo.removeEmptyFolder(d)) folders++
        val tail = " Deleted files are in the Vani trash (say \"restore\" to bring one back); the space is freed when the trash is emptied."
        return "VERIFIED: moved $done files (${FileOps.human(bytes)}) to the trash and removed $folders empty folders." + (if (failed > 0) " $failed files could not be moved." else "") + tail
    }

    // ------------------------------------------------------------------ 5. photo and screenshot helpers
    /** Newest [n] photos (kind "photo") or screenshots (kind "screenshot"), newest first. */
    fun latest(kind: String, n: Int): List<File> {
        val isShot = kind.lowercase().startsWith("screen")
        val where = dirs(if (isShot) SHOT_DIRS else PHOTO_DIRS)
        val seen = HashSet<String>()
        return where.flatMap { d -> fo.select(d, "") }
            .filter { isImage(it) && !it.name.startsWith(".") && (isShot || !it.path.contains("Screenshot", true)) && seen.add(it.canonicalPath) }
            .sortedByDescending { it.lastModified() }.take(n.coerceIn(1, 20))
    }

    /** The folders where screenshots live on this phone. */
    fun screenshotFolders(): List<File> = dirs(SHOT_DIRS)

    /** Gives every screenshot in [dir] a dated name. Files that are already named that way are left alone; same-second clashes get _2, _3. */
    fun renameByDate(dir: File, tz: TimeZone = TimeZone.getDefault()): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        val shots = (dir.listFiles() ?: return out).filter { it.isFile && isImage(it) && !it.name.startsWith(".") }.sortedBy { takenAt(it, tz) }
        for (f in shots) {
            val want = dateName(f.extension.lowercase(), takenAt(f, tz), tz)
            if (f.name == want) continue
            var name = want; var i = 2
            while (File(dir, name).exists() && !File(dir, name).canonicalFile.equals(f.canonicalFile)) {
                name = want.substringBeforeLast('.', want).let { stem -> if (f.extension.isEmpty()) "${stem}_$i" else "${stem}_$i.${f.extension.lowercase()}" }; i++
            }
            runCatching { fo.rename(f, name) }.onSuccess { out += f.name to name }
        }
        return out
    }
}
