package com.vani.app.executor

/** One installed app, as numbers. [bytes] = app + data + cache; [lastUsed] = 0 when Android has no record. */
class AppUsage(val pkg: String, val label: String, val bytes: Long, val lastUsed: Long, val system: Boolean, val installedAt: Long = 0, val cacheBytes: Long = 0)

/** Which apps may be offered for removal, how to rank them, how to find one by a spoken name. Pure Kotlin/JVM. */
object AppRules {
    private val PROTECTED_PREFIX = listOf("com.android.", "android", "com.google.android.gms", "com.google.android.gsf", "com.google.android.inputmethod", "com.google.android.dialer", "com.google.android.contacts",
        "com.google.android.apps.messaging", "com.google.android.permissioncontroller", "com.samsung.android.honeyboard", "com.sec.android.app.launcher", "com.miui.home", "com.mi.android.globallauncher", "com.vivo.", "com.oplus.")
    private val PROTECTED_WORDS = listOf("launcher", "dialer", "systemui", "keyboard", "inputmethod", "packageinstaller", "settings")

    /** Never offered for removal: system pieces, the launcher, the phone, messages, the keyboard and Vani itself. */
    fun isProtected(pkg: String, own: String): Boolean =
        pkg == own || pkg.startsWith("$own.") || PROTECTED_PREFIX.any { pkg.startsWith(it) } || PROTECTED_WORDS.any { pkg.contains(it, true) }

    fun userApps(rows: List<AppUsage>, own: String) = rows.filter { !it.system && !isProtected(it.pkg, own) }

    fun biggest(rows: List<AppUsage>, n: Int, own: String): List<AppUsage> = rows.filter { !it.system || it.bytes > 0 && !isProtected(it.pkg, own) }.sortedByDescending { it.bytes }.take(n.coerceIn(1, 20))

    /** Apps not opened for [days] days. Apps Android has no usage record for count only if they were installed longer ago than that. Longest unused first. */
    fun unused(rows: List<AppUsage>, days: Int, now: Long, own: String): List<AppUsage> {
        val cut = now - days.coerceAtLeast(1) * 86_400_000L
        return userApps(rows, own).filter { r -> val seen = if (r.lastUsed > 0) r.lastUsed else r.installedAt; seen in 1 until cut || (seen == 0L && r.lastUsed == 0L && r.installedAt == 0L) }
            .sortedBy { if (it.lastUsed > 0) it.lastUsed else it.installedAt }
    }

    private fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()

    /** Installed apps whose name fits the spoken words: exact name first, then a name that contains them, then a package that contains them. */
    fun find(rows: List<AppUsage>, spoken: String): List<AppUsage> {
        val q = norm(spoken); if (q.isEmpty()) return emptyList()
        rows.filter { norm(it.label) == q }.let { if (it.isNotEmpty()) return it }
        rows.filter { norm(it.label).contains(q) }.let { if (it.isNotEmpty()) return it }
        val qs = q.split(' ')
        rows.filter { r -> val l = norm(r.label); qs.all { it in l } }.let { if (it.isNotEmpty()) return it }
        return rows.filter { it.pkg.lowercase().contains(q.replace(" ", "")) }
    }

    fun human(b: Long): String = FileOps.human(b)

    fun describe(rows: List<AppUsage>, now: Long): String = rows.joinToString("; ") { r ->
        val last = if (r.lastUsed > 0) "${((now - r.lastUsed) / 86_400_000L).coerceAtLeast(0)} days ago" else "no record of use"
        "${r.label} (${human(r.bytes)}, last opened $last)"
    }
}
