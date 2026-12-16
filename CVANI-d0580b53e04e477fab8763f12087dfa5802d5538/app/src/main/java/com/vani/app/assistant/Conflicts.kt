package com.vani.app.assistant

/** One installed app as the conflict check sees it. [hint] tells look-alikes apart ("built-in", "installed later"). */
data class AppRow(val label: String, val packageName: String, val hint: String = "")

/**
 * "Which one do you mean?" for people and apps. Pure (no Android, no I/O), so it is cheap to run before every call / message / app launch.
 *
 * The result is a message for the model: it starts with AMBIGUOUS, says nothing was done, and tells the model to ask the user.
 * Package names and numbers are in the message for the model's use, but it is told to say them only when the user asks.
 */
object Conflicts {
    private val NON_WORD = Regex("[^\\p{L}\\p{N} ]")
    private val SPACES = Regex("\\s+")

    fun norm(s: String) = s.lowercase().replace(NON_WORD, " ").replace(SPACES, " ").trim()
    fun last10(n: String) = n.filter(Char::isDigit).takeLast(10)

    // ------------------------------------------------------------------ people

    /**
     * Every different person the spoken [q] could mean. Exact full-name matches win over partial ones (first name / prefix).
     * Two entries with the same number are one person. A number, or a name too short to mean anything, has no candidates.
     */
    fun contactCandidates(q: String, people: List<DeviceContact>): List<DeviceContact> {
        val key = norm(q)
        if (key.length < 2 || q.count(Char::isDigit) >= 5) return emptyList()
        val rows = people.filter { norm(it.name).isNotEmpty() && last10(it.number).length >= 3 }
        val exact = rows.filter { norm(it.name) == key }
        val pool = if (exact.isNotEmpty()) exact else rows.filter { val n = norm(it.name); n.startsWith(key) || n.split(' ').contains(key) }
        return pool.distinctBy { last10(it.number) }
    }

    /** The label (name the user gave) for this number, if any. */
    private fun labelFor(number: String, labels: List<BookLabel>): BookLabel? = labels.firstOrNull { last10(it.number) == last10(number) }

    /** True when [q] is exactly a name the user gave to one person: nothing to ask then. */
    fun isLabel(q: String, labels: List<BookLabel>): Boolean = norm(q).let { k -> k.isNotEmpty() && labels.any { norm(it.spoken) == k } }

    /** Null when [q] points at one person. Otherwise the AMBIGUOUS message (ask which one, and what to call each). */
    fun contactDoubt(q: String, people: List<DeviceContact>, labels: List<BookLabel>): String? {
        if (isLabel(q, labels)) return null
        val c = contactCandidates(q, people)
        if (c.size < 2) return null
        val sb = StringBuilder("AMBIGUOUS: ${c.size} different people match \"${q.trim()}\": ")
        sb.append(c.take(6).mapIndexed { i, p ->
            val tail = last10(p.number).takeLast(4)
            val lbl = labelFor(p.number, labels)?.let { " (the user calls this one \"${it.spoken}\")" } ?: ""
            "${i + 1}) ${p.name}, number ending $tail$lbl"
        }.joinToString("; "))
        sb.append(". Nothing was done. Ask the user which one they mean. To tell identical names apart say the last two or three digits, ")
        sb.append("and read the full number only if the user asks for it. Also ask what name to use for each of them from now on ")
        sb.append("(for example \"${c[0].name} office\" and \"${c[0].name} home\"). Then call name_contacts with entries like ")
        sb.append(c.take(6).joinToString("; ") { "<name>=${it.number.filter { ch -> ch.isDigit() || ch == '+' }}" })
        sb.append(" and carry on with the one they chose. From then on say those names yourself, never the bare name.")
        return sb.toString()
    }

    // ------------------------------------------------------------------ labels typed or spoken as "name=number"

    /** "Raj office=9876543210; Raj home=9123456780" -> [(Raj office, 9876543210), ...]. Separators: ; | or new line. */
    fun parseLabels(text: String): List<Pair<String, String>> = text.split('|', ';', '\n').mapNotNull { row ->
        val i = row.indexOf('=')
        if (i <= 0) return@mapNotNull null
        val spoken = row.substring(0, i).trim()
        val target = row.substring(i + 1).trim()
        if (spoken.isEmpty() || target.isEmpty()) null else spoken to target
    }

    /** The person the label's right-hand side points at: by number (last 10 digits), else by exact full name when that is unique. */
    fun resolveTarget(target: String, people: List<DeviceContact>): DeviceContact? {
        val digits = target.filter(Char::isDigit)
        if (digits.length >= 6) {
            people.firstOrNull { last10(it.number) == digits.takeLast(10) }?.let { return it }
            return DeviceContact(target.trim(), target.filter { it.isDigit() || it == '+' })   // a number that is not in the contacts is still a number
        }
        val found = contactCandidates(target, people)
        return found.singleOrNull()
    }

    // ------------------------------------------------------------------ apps

    /** Installed apps whose label is exactly [q] (two apps with one name). Different package names only. */
    fun sameLabelApps(q: String, apps: List<AppRow>): List<AppRow> {
        val k = q.trim()
        if (k.isEmpty()) return emptyList()
        return apps.filter { it.label.equals(k, true) }.distinctBy { it.packageName }
    }

    /** Null when there is one app of that name. Otherwise the AMBIGUOUS message. */
    fun appDoubt(q: String, apps: List<AppRow>): String? {
        val same = sameLabelApps(q, apps)
        if (same.size < 2) return null
        val sb = StringBuilder("AMBIGUOUS: ${same.size} installed apps are both called \"${q.trim()}\": ")
        sb.append(same.take(5).mapIndexed { i, a -> "${i + 1}) ${a.label}" + (if (a.hint.isNotBlank()) " (${a.hint})" else "") }.joinToString("; "))
        sb.append(". Nothing was opened. Ask the user which one they mean. ")
        sb.append("Package names, for you only (say them only if the user asks): ")
        sb.append(same.take(5).joinToString("; ") { "${it.label} = ${it.packageName}" })
        sb.append(". When the user chooses, call save_app_name with alias \"${q.trim().lowercase()}\" and that packageName so you never have to ask again, then open it.")
        return sb.toString()
    }

    /** Package names of look-alike apps, for the \"several apps could be this\" message and for find_apps. */
    fun packageList(apps: List<AppRow>): String = apps.joinToString("; ") { "${it.label} = ${it.packageName}" }
}
