package com.vani.app.assistant

import android.content.Context
import android.content.Intent
import com.vani.app.executor.IntentBypass
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** "play X": cache, then YouTube's internal (unofficial) search, then open the video. */
object SongPlay {
    private val PLAY = Regex("\\bplay\\b|\\b(?:bajao|chalao|baja do|chala do|bja do|bjao)\\b")
    // Questions and negations that merely mention "play".
    private val NOT_COMMAND = Regex("^(?:how|what|why|where|when|who|did|do|does|don't|dont|is|are|mat)\\b|\\b(?:don't|dont|mat) (?:play|bajao|chalao)\\b")
    private val FILLER = Regex("\\b(?:vani|hey|ok|okay|please|pls|can you|could you|i want to|i wanna|mujhe|zara|play|karo|kro|kar do|kr do|krdo|kardo|bajao|bjao|chalao|baja do|bja do|chala do|the song|song|gaana|gana|(?:in|on) (?:my )?(?:brave|youtube|browser))\\b")
    private val JUNK = listOf("reaction", "cover", "remix", "slowed", "reverb", "karaoke", "live", "status", "shorts", "8d")
    private const val BRAVE = "com.brave.browser"
    @Volatile private var askedPlayer: String? = null

    fun player(ctx: Context) = ctx.getSharedPreferences("song_player", Context.MODE_PRIVATE).getString("p", "youtube") ?: "youtube"
    fun setPlayer(ctx: Context, p: String) = ctx.getSharedPreferences("song_player", Context.MODE_PRIVATE).edit().putString("p", p).apply()
    // Not a song name: media controls, other apps, multi-step requests.
    private val SKIP = Regex(
        "^(?:it|this|that|music|song|a song|video|the video|next|previous|again|pause|game|recording)$" +
            "|\\b(?:spotify|gaana app|wynk|jiosaavn|youtube music|gallery|recording|then)\\b" +
            "|\\band (?:open|send|share|turn|set|call)\\b",
        RegexOption.IGNORE_CASE,
    )

    private val http = OkHttpClient.Builder().callTimeout(2, TimeUnit.SECONDS).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var pendingKey = ""
    private var pending: Deferred<String?>? = null

    /** "play X", "X play", "play X in brave", "X bajao": returns X, in whatever order it was said. */
    fun query(said: String): String? {
        val t = Roman.of(said).lowercase().trim().trimEnd('.', '!', '?', ',', '\u0964')
        if (!PLAY.containsMatchIn(t) || NOT_COMMAND.containsMatchIn(t)) return null
        askedPlayer = when {
            Regex("\\b(?:in|on) (?:my )?(?:brave|browser)\\b").containsMatchIn(t) -> "brave"
            Regex("\\b(?:in|on) (?:my )?youtube\\b").containsMatchIn(t) -> "youtube"
            else -> null
        }
        val q = t.replace(FILLER, " ").replace(Regex("[,\\s]+"), " ").trim()
        return q.takeIf { it.isNotEmpty() && !SKIP.containsMatchIn(it) }
    }

    /** The spoken words with the verb and filler removed: "kesariya arijit bajao" -> "kesariya arijit". */
    fun clean(q: String) = Roman.of(q).lowercase().replace(FILLER, " ").replace(Regex("[,\\s]+"), " ").trim()

    /** Opens the TLS connection early, so the real search skips the handshake. */
    fun warm() {
        scope.launch {
            runCatching { http.newCall(Request.Builder().url("https://www.youtube.com/generate_204").build()).execute().close() }
        }
    }

    /** Call with partial speech: searches in the background but never plays. */
    @Synchronized
    fun prefetch(ctx: Context, said: String) {
        val q = query(said) ?: return
        if (q.length < 4 || cached(ctx, q) != null) return
        lookup(ctx, q)
    }

    /** Call with the final speech result. */
    suspend fun play(ctx: Context, q: String): Boolean {
        // Cache, then the quick lookup, then one slower retry (second source) so a slow network still finds the video.
        val id = cached(ctx, q) ?: lookup(ctx, q).await() ?: retry(ctx, q)
        val brave = (askedPlayer ?: player(ctx)) == "brave"
        val apps = if (brave) listOf(BRAVE) else listOf("app.morphe.android.youtube", "com.google.android.youtube")
        val pkg = apps.firstOrNull { ctx.packageManager.getLaunchIntentForPackage(it) != null }
        if (id == null && pkg != null && !brave) {
            // Still no id: ask the YouTube app itself to play the top match, which does not show a results page.
            val asked = withContext(Dispatchers.Main) {
                runCatching {
                    ctx.startActivity(Intent(android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(pkg)
                        .putExtra(android.app.SearchManager.QUERY, q).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }.isSuccess
            }
            if (asked) return true
        }
        val url = if (id != null) "https://www.youtube.com/watch?v=$id"
        else "https://www.youtube.com/results?search_query=" + android.net.Uri.encode(q)
        return withContext(Dispatchers.Main) {
            // Start the chosen app directly, so a saved link rule cannot override the choice.
            pkg != null && runCatching {
                ctx.startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)).setPackage(pkg).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }.isSuccess || IntentBypass.openUrl(ctx, url, pkg)
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("song_ids_v2", Context.MODE_PRIVATE)
    private fun cached(ctx: Context, q: String) = prefs(ctx).getString(q, null)

    @Synchronized
    private fun lookup(ctx: Context, q: String): Deferred<String?> {
        pending?.let { if (pendingKey == q && !(it.isCompleted && cached(ctx, q) == null)) return it }
        pendingKey = q
        return scope.async {
            runCatching { search(q) }.getOrNull()?.also { prefs(ctx).edit().putString(q, it).apply() }
        }.also { pending = it }
    }

    private val slow = http.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()

    private fun search(q: String, client: OkHttpClient = http): String? {
        val who = JSONObject().put("clientName", "WEB").put("clientVersion", "2.20261201.00.00")
            .put("hl", "en").put("gl", "IN")
        val body = JSONObject().put("context", JSONObject().put("client", who))
            .put("query", q).put("params", "EgIQAQ==") // videos only
        val req = Request.Builder().url("https://www.youtube.com/youtubei/v1/search?prettyPrint=false")
            .post(body.toString().toRequestBody("application/json".toMediaType())).build()
        return client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) null else best(q, JSONObject(r.body?.string().orEmpty()))
        }
    }

    /** Second source: the first video in YouTube's own results page, read from its HTML. */
    private fun searchHtml(q: String): String? {
        val req = Request.Builder().url("https://www.youtube.com/results?sp=EgIQAQ%3D%3D&search_query=" + android.net.Uri.encode(q))
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/124.0 Mobile Safari/537.36")
            .header("Accept-Language", "en-IN,en;q=0.8").build()
        val html = slow.newCall(req).execute().use { if (it.isSuccessful) it.body?.string() else null } ?: return null
        return Regex("\"videoRenderer\":\\{\"videoId\":\"([\\w-]{11})\"").find(html)?.groupValues?.get(1)
    }

    private suspend fun retry(ctx: Context, q: String): String? = withContext(Dispatchers.IO) {
        (runCatching { search(q, slow) }.getOrNull() ?: runCatching { searchHtml(q) }.getOrNull())
            ?.also { prefs(ctx).edit().putString(q, it).apply() }
    }

    /** Among the first 8 videos, the one whose title and channel carry most of the spoken words. Ties keep YouTube's order. */
    private fun best(q: String, root: JSONObject): String? {
        val found = mutableListOf<JSONObject>()
        fun walk(n: Any?) {
            if (found.size >= 8) return
            if (n is JSONObject) {
                n.optJSONObject("videoRenderer")?.let { found.add(it) }
                n.keys().forEach { walk(n.opt(it)) }
            } else if (n is JSONArray) for (i in 0 until n.length()) walk(n.opt(i))
        }
        walk(root.opt("contents"))
        // Titles in Hindi script are matched too: both sides go through the same Roman spelling.
        fun text(v: JSONObject, k: String) = Roman.of(v.optJSONObject(k)?.optJSONArray("runs")?.optJSONObject(0)?.optString("text").orEmpty())
        val words = q.split(" ").filter { it.length > 1 }
        return found.maxByOrNull { v ->
            val title = text(v, "title").lowercase()
            val all = (title + " " + text(v, "ownerText").lowercase()).replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            words.count { it in all } * 10 - JUNK.count { it in title && it !in q } * 6
        }?.optString("videoId")?.ifBlank { null }
    }
}
