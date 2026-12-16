package com.vani.app.data

import android.content.Context
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import java.io.File

/** One readable JSON copy of rules, saved actions, skills, repeats and to-dos. PINs and API keys are never written. */
object MemoryFile {
    fun build(c: Context, rules: List<String>, actions: List<ActionDef>, aliases: List<ContactAlias> = emptyList()): JsonObject {
        fun part(name: String) = runCatching { AppJson.parseToJsonElement(File(c.filesDir, name).readText()) }.getOrNull()
        val root = buildJsonObject {
            put("aliases", AppJson.parseToJsonElement(AppJson.encodeToString(aliases)))
            put("rules", JsonArray(rules.map { JsonPrimitive(it) }))
            put("actions", AppJson.parseToJsonElement(AppJson.encodeToString(actions)))
            part("live_skills.json")?.let { put("skills", it) }
            part("live_repeats.json")?.let { put("repeats", it) }
            part("vani_todos.json")?.let { put("tasks", it) }
        }
        return root
    }

    fun write(c: Context, rules: List<String>, actions: List<ActionDef>) {
        val root = build(c, rules, actions)
        val dir = c.getExternalFilesDir(null) ?: c.filesDir
        val tmp = File(dir, "vani_memory.json.tmp")
        tmp.writeText(root.toString())
        tmp.renameTo(File(dir, "vani_memory.json"))   // never leaves a half-written file
    }
}
