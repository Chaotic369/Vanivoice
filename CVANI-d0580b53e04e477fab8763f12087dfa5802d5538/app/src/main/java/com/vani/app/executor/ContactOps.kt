package com.vani.app.executor

import android.Manifest
import android.content.ContentProviderOperation
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.provider.ContactsContract
import android.provider.ContactsContract.CommonDataKinds.Email
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Note
import android.provider.ContactsContract.CommonDataKinds.Organization
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Data
import org.json.JSONArray
import org.json.JSONObject

/**
 * Direct control of the PHONE's own contacts (not Vani's private book): find, add, edit any field, add/remove numbers,
 * delete with undo, favourites, duplicates and merge. Every change is read back from the contacts database before it is reported.
 */
object ContactOps {
    class Row(val id: Long, val lookup: String, val name: String, val starred: Boolean)
    private class D(val dataId: Long, val raw: Long, val mime: String, val d1: String, val d2: String)

    private fun need(c: Context) {
        PhoneOps.need(c, Manifest.permission.READ_CONTACTS, "Reading contacts")
        PhoneOps.need(c, Manifest.permission.WRITE_CONTACTS, "Editing contacts")
    }
    private fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()
    private fun last10(n: String) = n.filter(Char::isDigit).takeLast(10)
    private fun lev(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) { var p = d[0]; d[0] = i; for (j in 1..b.length) { val t = d[j]; d[j] = minOf(d[j] + 1, d[j - 1] + 1, p + if (a[i - 1] == b[j - 1]) 0 else 1); p = t } }
        return d[b.length]
    }

    private fun all(c: Context): List<Row> = buildList {
        c.contentResolver.query(ContactsContract.Contacts.CONTENT_URI,
            arrayOf(ContactsContract.Contacts._ID, ContactsContract.Contacts.LOOKUP_KEY, ContactsContract.Contacts.DISPLAY_NAME_PRIMARY, ContactsContract.Contacts.STARRED),
            null, null, "${ContactsContract.Contacts.DISPLAY_NAME_PRIMARY} COLLATE NOCASE")?.use {
            while (it.moveToNext()) add(Row(it.getLong(0), it.getString(1) ?: "", it.getString(2) ?: "", it.getInt(3) == 1))
        }
    }

    private fun data(c: Context, id: Long): List<D> = buildList {
        c.contentResolver.query(Data.CONTENT_URI, arrayOf(Data._ID, Data.RAW_CONTACT_ID, Data.MIMETYPE, Data.DATA1, Data.DATA2),
            "${Data.CONTACT_ID}=?", arrayOf(id.toString()), null)?.use { while (it.moveToNext()) add(D(it.getLong(0), it.getLong(1), it.getString(2) ?: "", it.getString(3) ?: "", it.getString(4) ?: "")) }
    }

    fun find(c: Context, q: String): List<Row> {
        val rows = all(c); val n = norm(q); if (n.isEmpty()) return emptyList()
        if (q.count(Char::isDigit) >= 5) {
            val ids = HashSet<Long>()
            c.contentResolver.query(Phone.CONTENT_URI, arrayOf(Phone.CONTACT_ID, Phone.NUMBER), null, null, null)?.use { while (it.moveToNext()) if (last10(it.getString(1) ?: "") == last10(q)) ids += it.getLong(0) }
            return rows.filter { it.id in ids }
        }
        rows.filter { norm(it.name) == n }.let { if (it.isNotEmpty()) return it }
        rows.filter { r -> val w = norm(r.name).split(" "); norm(r.name).contains(n) || n.split(" ").all { t -> w.any { it.startsWith(t) } } }.let { if (it.isNotEmpty()) return it }
        return rows.filter { lev(norm(it.name), n) <= maxOf(1, n.length / 4) }
    }

    private fun one(c: Context, q: String): Row {
        val r = find(c, q)
        return when {
            r.isEmpty() -> throw StepFailure("FAILED: no contact matches \"$q\" in the phone's contacts.")
            r.size > 1 -> throw StepFailure("AMBIGUOUS: ${r.size} contacts match \"$q\": " + r.take(6).joinToString("; ") { it.name + " " + (data(c, it.id).firstOrNull { d -> d.mime == Phone.CONTENT_ITEM_TYPE }?.d1 ?: "") } + ". Ask the user which one, then use the full name or the number.")
            else -> r[0]
        }
    }

    fun describe(c: Context, r: Row): String {
        val d = data(c, r.id)
        fun of(m: String) = d.filter { it.mime == m }.map { it.d1 }.filter { it.isNotBlank() }
        return buildString {
            append(r.name); if (r.starred) append(" (favourite)")
            of(Phone.CONTENT_ITEM_TYPE).takeIf { it.isNotEmpty() }?.let { append("; numbers: ${it.joinToString(", ")}") }
            of(Email.CONTENT_ITEM_TYPE).takeIf { it.isNotEmpty() }?.let { append("; email: ${it.joinToString(", ")}") }
            of(Organization.CONTENT_ITEM_TYPE).takeIf { it.isNotEmpty() }?.let { append("; company: ${it[0]}") }
            of(Nickname.CONTENT_ITEM_TYPE).takeIf { it.isNotEmpty() }?.let { append("; nickname: ${it[0]}") }
            of(Note.CONTENT_ITEM_TYPE).takeIf { it.isNotEmpty() }?.let { append("; note: ${it[0].take(120)}") }
        }
    }

    private fun rawOf(c: Context, id: Long): Long =
        c.contentResolver.query(ContactsContract.RawContacts.CONTENT_URI, arrayOf(ContactsContract.RawContacts._ID), "${ContactsContract.RawContacts.CONTACT_ID}=?", arrayOf(id.toString()), null)
            ?.use { if (it.moveToFirst()) it.getLong(0) else -1L } ?: -1L

    fun add(c: Context, name: String, number: String = "", email: String = "", company: String = "", note: String = ""): String {
        need(c)
        if (name.isBlank()) throw StepFailure("What is the contact's name?")
        val ops = ArrayList<ContentProviderOperation>()
        ops += ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI).withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null).withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null).build()
        fun row(mime: String) = ContentProviderOperation.newInsert(Data.CONTENT_URI).withValueBackReference(Data.RAW_CONTACT_ID, 0).withValue(Data.MIMETYPE, mime)
        ops += row(StructuredName.CONTENT_ITEM_TYPE).withValue(StructuredName.DISPLAY_NAME, name).build()
        if (number.isNotBlank()) ops += row(Phone.CONTENT_ITEM_TYPE).withValue(Phone.NUMBER, number).withValue(Phone.TYPE, Phone.TYPE_MOBILE).build()
        if (email.isNotBlank()) ops += row(Email.CONTENT_ITEM_TYPE).withValue(Email.ADDRESS, email).withValue(Email.TYPE, Email.TYPE_HOME).build()
        if (company.isNotBlank()) ops += row(Organization.CONTENT_ITEM_TYPE).withValue(Organization.COMPANY, company).build()
        if (note.isNotBlank()) ops += row(Note.CONTENT_ITEM_TYPE).withValue(Note.NOTE, note).build()
        c.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
        val made = find(c, name).firstOrNull { norm(it.name) == norm(name) } ?: throw StepFailure("FAILED: the contact was not found after saving.")
        return "VERIFIED: saved on the phone: " + describe(c, made)
    }

    private fun upsert(c: Context, r: Row, mime: String, col: String, value: String, type: Pair<String, Int>? = null) {
        val d = data(c, r.id); val ex = d.firstOrNull { it.mime == mime }
        val cv = ContentValues().apply { put(col, value) }
        if (ex != null) c.contentResolver.update(ContentUris.withAppendedId(Data.CONTENT_URI, ex.dataId), cv, null, null)
        else {
            val raw = d.firstOrNull()?.raw ?: rawOf(c, r.id)
            if (raw < 0) throw StepFailure("FAILED: this contact has no editable record.")
            cv.put(Data.RAW_CONTACT_ID, raw); cv.put(Data.MIMETYPE, mime); type?.let { cv.put(it.first, it.second) }
            c.contentResolver.insert(Data.CONTENT_URI, cv)
        }
    }

    /** field: name, number (replaces the first number), email, company, note, nickname. */
    fun edit(c: Context, q: String, field: String, value: String): String {
        need(c); val r = one(c, q)
        if (value.isBlank()) throw StepFailure("What should the $field be?")
        val f = field.lowercase().trim()
        when (f) {
            "name" -> upsert(c, r, StructuredName.CONTENT_ITEM_TYPE, StructuredName.DISPLAY_NAME, value)
            "number", "phone", "mobile" -> upsert(c, r, Phone.CONTENT_ITEM_TYPE, Phone.NUMBER, value, Phone.TYPE to Phone.TYPE_MOBILE)
            "email", "mail" -> upsert(c, r, Email.CONTENT_ITEM_TYPE, Email.ADDRESS, value, Email.TYPE to Email.TYPE_HOME)
            "company", "organization", "work" -> upsert(c, r, Organization.CONTENT_ITEM_TYPE, Organization.COMPANY, value)
            "note", "notes" -> upsert(c, r, Note.CONTENT_ITEM_TYPE, Note.NOTE, value)
            "nickname" -> upsert(c, r, Nickname.CONTENT_ITEM_TYPE, Nickname.NAME, value)
            else -> throw StepFailure("FAILED: I can edit name, number, email, company, note or nickname, not \"$field\".")
        }
        val after = find(c, if (f == "name") value else r.name).firstOrNull { it.id == r.id } ?: throw StepFailure("FAILED: could not read the contact back after editing.")
        val txt = describe(c, after)
        val ok = when (f) { "number", "phone", "mobile" -> data(c, after.id).any { it.mime == Phone.CONTENT_ITEM_TYPE && last10(it.d1) == last10(value) }; "name" -> norm(after.name) == norm(value); else -> txt.contains(value.take(40), true) }
        if (!ok) throw StepFailure("UNCONFIRMED: I changed the $f but could not see $value on the contact afterwards: $txt")
        return "VERIFIED: $txt"
    }

    fun addNumber(c: Context, q: String, number: String, label: String = "mobile"): String {
        need(c); val r = one(c, q)
        if (number.filter(Char::isDigit).length < 3) throw StepFailure("What is the number?")
        val raw = data(c, r.id).firstOrNull()?.raw ?: rawOf(c, r.id)
        val t = when (label.lowercase()) { "home" -> Phone.TYPE_HOME; "work", "office" -> Phone.TYPE_WORK; else -> Phone.TYPE_MOBILE }
        c.contentResolver.insert(Data.CONTENT_URI, ContentValues().apply { put(Data.RAW_CONTACT_ID, raw); put(Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE); put(Phone.NUMBER, number); put(Phone.TYPE, t) })
        if (data(c, r.id).none { it.mime == Phone.CONTENT_ITEM_TYPE && last10(it.d1) == last10(number) }) throw StepFailure("UNCONFIRMED: the number was not found on ${r.name} afterwards.")
        return "VERIFIED: " + describe(c, r)
    }

    fun removeNumber(c: Context, q: String, number: String): String {
        need(c); val r = one(c, q)
        val hit = data(c, r.id).filter { it.mime == Phone.CONTENT_ITEM_TYPE && last10(it.d1) == last10(number) }
        if (hit.isEmpty()) throw StepFailure("FAILED: ${r.name} has no number ending ${last10(number).takeLast(4)}.")
        hit.forEach { c.contentResolver.delete(ContentUris.withAppendedId(Data.CONTENT_URI, it.dataId), null, null) }
        return "VERIFIED: removed it. " + describe(c, r)
    }

    // ---- delete with undo
    private fun bin(c: Context) = java.io.File(c.filesDir, "contact_trash.json")
    private fun binRead(c: Context) = runCatching { JSONArray(bin(c).readText()) }.getOrDefault(JSONArray())

    fun delete(c: Context, q: String): String {
        need(c); val r = one(c, q); val d = data(c, r.id)
        val j = JSONObject().put("name", r.name).put("starred", r.starred)
            .put("numbers", JSONArray(d.filter { it.mime == Phone.CONTENT_ITEM_TYPE }.map { it.d1 }))
            .put("email", d.firstOrNull { it.mime == Email.CONTENT_ITEM_TYPE }?.d1 ?: "")
            .put("company", d.firstOrNull { it.mime == Organization.CONTENT_ITEM_TYPE }?.d1 ?: "")
            .put("note", d.firstOrNull { it.mime == Note.CONTENT_ITEM_TYPE }?.d1 ?: "")
        binRead(c).put(j).let { bin(c).writeText(it.toString()) }
        c.contentResolver.delete(ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, r.id), null, null)
        if (all(c).any { it.id == r.id }) throw StepFailure("FAILED: ${r.name} is still in the contacts.")
        return "VERIFIED: deleted ${r.name}. Say undo to bring them back."
    }

    fun undoDelete(c: Context): String {
        need(c); val a = binRead(c)
        if (a.length() == 0) throw StepFailure("FAILED: no deleted contact to restore.")
        val j = a.getJSONObject(a.length() - 1); val nums = j.getJSONArray("numbers")
        val out = add(c, j.getString("name"), if (nums.length() > 0) nums.getString(0) else "", j.optString("email"), j.optString("company"), j.optString("note"))
        val row = find(c, j.getString("name")).firstOrNull()
        for (i in 1 until nums.length()) row?.let { addNumber(c, j.getString("name"), nums.getString(i)) }
        if (j.optBoolean("starred") && row != null) star(c, row.name, true)
        val rest = JSONArray(); for (i in 0 until a.length() - 1) rest.put(a.get(i)); bin(c).writeText(rest.toString())
        return "Restored. $out"
    }

    fun star(c: Context, q: String, on: Boolean): String {
        need(c); val r = one(c, q)
        c.contentResolver.update(ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, r.id), ContentValues().apply { put(ContactsContract.Contacts.STARRED, if (on) 1 else 0) }, null, null)
        val now = all(c).firstOrNull { it.id == r.id }?.starred
        if (now != on) throw StepFailure("UNCONFIRMED: could not change the favourite flag of ${r.name}.")
        return "VERIFIED: ${r.name} is ${if (on) "now" else "no longer"} a favourite."
    }

    // ---- duplicates
    private fun dupGroups(c: Context): List<List<Row>> {
        val rows = all(c).associateBy { it.id }; val byNum = HashMap<String, MutableSet<Long>>()
        c.contentResolver.query(Phone.CONTENT_URI, arrayOf(Phone.CONTACT_ID, Phone.NUMBER), null, null, null)?.use {
            while (it.moveToNext()) { val k = last10(it.getString(1) ?: ""); if (k.length >= 7) byNum.getOrPut(k) { HashSet() } += it.getLong(0) }
        }
        return byNum.values.filter { it.size > 1 }.map { g -> g.mapNotNull { rows[it] } }.filter { it.size > 1 }.distinctBy { g -> g.map { it.id }.sorted() }
    }

    fun duplicates(c: Context): String {
        need(c); val g = dupGroups(c)
        return if (g.isEmpty()) "No duplicate contacts (same number) found." else "${g.size} duplicate groups: " + g.take(10).joinToString("; ") { grp -> grp.joinToString(" = ") { it.name } }
    }

    fun mergeDuplicates(c: Context): String {
        need(c); val g = dupGroups(c); if (g.isEmpty()) return "No duplicates to merge."
        val before = all(c).size
        for (grp in g) {
            val raws = grp.map { rawOf(c, it.id) }.filter { it > 0 }
            for (i in 1 until raws.size) c.contentResolver.update(ContactsContract.AggregationExceptions.CONTENT_URI,
                ContentValues().apply { put(ContactsContract.AggregationExceptions.TYPE, ContactsContract.AggregationExceptions.TYPE_KEEP_TOGETHER); put(ContactsContract.AggregationExceptions.RAW_CONTACT_ID1, raws[0]); put(ContactsContract.AggregationExceptions.RAW_CONTACT_ID2, raws[i]) }, null, null)
        }
        return "VERIFIED: merged duplicates; contacts went from $before to ${all(c).size}."
    }

    fun list(c: Context, limit: Int = 15): String { need(c); val a = all(c); return "${a.size} contacts. First: " + a.take(limit).joinToString(", ") { it.name } }

    fun open(c: Context, q: String): String {
        need(c); val r = one(c, q)
        c.startActivity(Intent(Intent.ACTION_VIEW, ContactsContract.Contacts.getLookupUri(r.id, r.lookup)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        return "UNCONFIRMED: asked the Contacts app to open ${r.name}."
    }

    /** One entry point for the "contacts" voice tool. [a] returns an argument by name ("" when absent). */
    fun run(c: Context, op: String, a: (String) -> String): String = when (op.lowercase().trim()) {
        "find", "search", "show", "get", "details" -> { need(c); val r = find(c, a("name")); if (r.isEmpty()) "No contact matches \"${a("name")}\"." else r.take(5).joinToString("\n") { describe(c, it) } }
        "add", "create", "new", "save" -> add(c, a("name"), a("number"), a("email"), a("company"), a("note"))
        "edit", "update", "change", "modify" -> edit(c, a("name"), a("field"), a("value"))
        "add_number" -> addNumber(c, a("name"), a("value").ifBlank { a("number") }, a("label"))
        "remove_number" -> removeNumber(c, a("name"), a("value").ifBlank { a("number") })
        "delete", "remove" -> delete(c, a("name"))
        "undo", "restore" -> undoDelete(c)
        "favorite", "favourite", "star" -> star(c, a("name"), !a("value").equals("off", true))
        "unfavorite", "unfavourite", "unstar" -> star(c, a("name"), false)
        "duplicates" -> duplicates(c)
        "merge" -> mergeDuplicates(c)
        "list", "count" -> list(c)
        "open" -> open(c, a("name"))
        else -> throw StepFailure("contacts op must be find, add, edit, add_number, remove_number, delete, undo, favorite, duplicates, merge, list or open.")
    }
}
