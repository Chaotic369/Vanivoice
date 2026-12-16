package com.vani.app.assistant

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import com.vani.app.data.ActionDef
import com.vani.app.data.AppJson
import com.vani.app.data.StepType
import com.vani.app.executor.IndexedNode
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.put
import java.io.File

/** One screen element Vani has seen or used in an app. Any of the three finders may be empty. */
@Serializable
data class NodeRec(val viewId: String = "", val text: String = "", val desc: String = "", val editable: Boolean = false, val clickable: Boolean = false, val seen: Long = 0L)

/**
 * What the task editor can search while you build a task: the app's intents (screens it lets other apps open, plus its
 * shortcuts) and its nodes (buttons, fields and labels Vani has seen on its screens or already used in your tasks).
 * Nodes are learned by themselves every time Vani reads that app's screen.
 */
object AppCatalog {
    private const val MAX_PER_APP = 400
    private const val MAX_APPS = 60
    private val lock = Any()
    private val lastLearn = HashMap<String, Long>()

    private fun file(c: Context) = File(c.filesDir, "node_book.json")
    private val ser = MapSerializer(String.serializer(), ListSerializer(NodeRec.serializer()))

    private fun load(c: Context): Map<String, List<NodeRec>> =
        runCatching { AppJson.decodeFromString(ser, file(c).readText()) }.getOrDefault(emptyMap())

    private fun key(n: NodeRec) = (n.viewId + "|" + n.text.lowercase() + "|" + n.desc.lowercase())

    /** Pure: merge [seen] into [old], newest first, no duplicates, capped. */
    fun merge(old: List<NodeRec>, seen: List<NodeRec>, cap: Int = MAX_PER_APP): List<NodeRec> {
        val m = LinkedHashMap<String, NodeRec>()
        (seen + old).forEach { n -> if (n.viewId.isNotBlank() || n.text.isNotBlank() || n.desc.isNotBlank()) m.putIfAbsent(key(n), n) }
        return m.values.take(cap)
    }

    /** Pure: the entries of [items] (label, extra) that contain every word of [query]. An empty query keeps everything. */
    fun filter(items: List<Pair<String, String>>, query: String): List<Pair<String, String>> {
        val words = query.lowercase().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.isEmpty()) return items
        return items.filter { (a, b) -> val h = (a + " " + b).lowercase(); words.all { it in h } }
    }

    /** Called by the screen reader after every read of an app's screen. */
    fun learn(c: Context, pkg: String, nodes: List<IndexedNode>) {
        if (pkg.isBlank() || pkg == "?" || pkg == c.packageName || pkg == "android" || pkg.contains("systemui")) return
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (now - (lastLearn[pkg] ?: 0L) < 1500L) return
            lastLearn[pkg] = now
            val seen = nodes.mapNotNull { n ->
                val t = n.target
                if (t.viewId.isNullOrBlank() && t.text.isNullOrBlank() && t.contentDesc.isNullOrBlank()) null
                else NodeRec(t.viewId.orEmpty(), t.text.orEmpty().take(80), t.contentDesc.orEmpty().take(80), n.editable, n.clickable, now)
            }
            if (seen.isEmpty()) return
            val all = load(c).toMutableMap()
            all[pkg] = merge(all[pkg].orEmpty(), seen)
            val keep = all.entries.sortedByDescending { e -> e.value.maxOfOrNull { it.seen } ?: 0L }.take(MAX_APPS).associate { it.key to it.value }
            runCatching { file(c).writeText(AppJson.encodeToString(ser, keep)) }
        }
    }

    /** Every element learned for [pkg], as targets (used by self-heal). */
    fun known(c: Context, pkg: String): List<com.vani.app.data.Target> =
        load(c)[pkg].orEmpty().map { com.vani.app.data.Target(viewId = it.viewId.ifBlank { null }, text = it.text.ifBlank { null }, contentDesc = it.desc.ifBlank { null }) }

    /** Intents of [pkg]: screens it lets other apps open (labelled by their class) and its own shortcuts. [uri] is ready for a Launch step. */
    fun intents(c: Context, pkg: String): JsonArray {
        val pm = c.packageManager
        val seen = HashSet<String>()
        return buildJsonArray {
            runCatching { AppShortcuts.list(c, pkg) }.getOrDefault(JsonArray(emptyList())).forEach { e ->
                val o = e as? kotlinx.serialization.json.JsonObject ?: return@forEach
                val uri = (o["uri"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                val label = (o["label"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                if (uri.isNotBlank() && seen.add(uri)) addJsonObject { put("kind", "shortcut"); put("label", label); put("detail", "App shortcut"); put("value", AppShortcuts.PREFIX + uri) }
            }
            @Suppress("DEPRECATION")
            val acts = runCatching { pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES).activities }.getOrNull().orEmpty()
            acts.filter { it.exported && it.enabled && it.permission == null }.forEach { a ->
                val uri = Intent().setComponent(ComponentName(pkg, a.name)).toUri(Intent.URI_INTENT_SCHEME)
                val label = runCatching { a.loadLabel(pm).toString() }.getOrDefault("").ifBlank { a.name.substringAfterLast('.') }
                if (seen.add(uri)) addJsonObject { put("kind", "screen"); put("label", label); put("detail", a.name); put("value", AppShortcuts.PREFIX + uri) }
            }
        }
    }

    /** Nodes of [pkg]: everything learned from its screens plus every target used in saved tasks. */
    fun nodes(c: Context, pkg: String, actions: List<ActionDef>): JsonArray {
        val fromTasks = actions.filter { it.packageName == pkg }.flatMap { it.steps }
            .filter { it.type in setOf(StepType.TAP, StepType.LONG_PRESS, StepType.HOLD, StepType.SET_TEXT) }
            .mapNotNull { s -> s.target?.let { NodeRec(it.viewId.orEmpty(), it.text.orEmpty(), it.contentDesc.orEmpty()) } }
            .filter { !it.text.contains('{') && !it.desc.contains('{') }
        val all = merge(fromTasks, load(c)[pkg].orEmpty().sortedByDescending { it.seen })
        return buildJsonArray {
            all.forEach { n ->
                addJsonObject {
                    put("label", n.text.ifBlank { n.desc.ifBlank { n.viewId.substringAfterLast('/') } })
                    put("detail", listOfNotNull(n.viewId.takeIf { it.isNotBlank() }, n.desc.takeIf { it.isNotBlank() && it != n.text }, if (n.editable) "field" else null).joinToString("  ·  "))
                    put("viewId", n.viewId); put("text", n.text); put("contentDesc", n.desc); put("editable", n.editable)
                }
            }
        }
    }
}
