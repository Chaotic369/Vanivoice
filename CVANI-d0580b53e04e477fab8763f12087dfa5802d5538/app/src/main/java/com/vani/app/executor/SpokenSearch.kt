package com.vani.app.executor

import android.net.Uri
import android.speech.tts.TextToSpeech
import android.text.Html
import com.vani.app.VaniApp
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject

/** Alexa-style: "who is X", "how tall is X", "search X", "weather in X" are answered out loud, with the answer on the card. */
object SpokenSearch {
    private val SEARCH = Regex("^(?:search(?: for)?)\\s+(.+)$|^(.+?)\\s+search (?:karo|kar do|kar ke batao|karke batao)$")
    private val ASK = Regex("^(?:what(?:'s| is| are| was| were)|whats|who(?:'s| is| was| are)|whos|when (?:is|was|did|does)|where (?:is|was)|how (?:many|much|old|far|tall|long|big|deep|high)|why (?:is|are|do|does|did)|define|meaning of|tell me about|capital of|population of)\\b.+")
    private val WEATHER = Regex("\\b(?:weather|mausam)\\b")
    private val OTHER = Regex("\\b(?:youtube|spotify|whatsapp|amazon|flipkart|play store|files?|pdf|contacts?|phone|gallery|apps?|messages?)\\b")
    /** Questions about the phone itself belong to other handlers. */
    private val OWN = Regex("\\b(?:my|screen|time|date|battery|notifications?|calendar|reminders?|alarms?|timer|volume|brightness)\\b")
    private val TOPIC = Regex("^(?:what(?:'s| is| are| was| were)|whats|who(?:'s| is| was| are)|whos|define|meaning of|tell me about|capital of|population of)\\s+(?:a |an |the )?")
    private val http = OkHttpClient.Builder().callTimeout(4000, TimeUnit.MILLISECONDS).build()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var tts: TextToSpeech? = null
    private var job: Job? = null

    /** The last thing asked, so "show results" can open it in the browser. */
    @Volatile var last: String? = null

    fun query(t: String): String? {
        if (t.startsWith("google ") || t.startsWith("browse ") || t.startsWith("open ")) return null
        SEARCH.matchEntire(t)?.let { m ->
            val q = m.groupValues.drop(1).firstOrNull { it.isNotBlank() }?.trim() ?: return null
            return q.takeIf { !OTHER.containsMatchIn(it) }
        }
        if (OWN.containsMatchIn(t)) return null
        return t.takeIf { ASK.matches(it) || WEATHER.containsMatchIn(it) }
    }

    fun stop() { job?.cancel(); tts?.stop() }

    private fun get(url: String): String? = runCatching {
        http.newCall(Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Android)").build()).execute()
            .use { if (it.code == 200) it.body?.string() else null }
    }.getOrNull()

    private fun weather(q: String): String? {
        if (!Regex("\\b(?:weather|mausam)\\b").containsMatchIn(q)) return null
        // Tomorrow and forecasts go to web search: this source gives only current conditions.
        if (Regex("\\b(?:tomorrow|kal|week|forecast)\\b").containsMatchIn(q)) return null
        val place = q.replace(Regex("\\b(?:what|whats|what's|is|the|weather|mausam|in|of|at|today|now|aaj|ka|ki|kaisa|hai|batao|tell|me|like)\\b"), " ")
            .replace(Regex("\\s+"), " ").trim()
        return get("https://wttr.in/" + Uri.encode(place) + "?m&format=" + Uri.encode("%l: %C, %t, feels like %f"))
    }

    private fun web(q: String): String? {
        val page = get("https://html.duckduckgo.com/html/?q=" + Uri.encode(q)) ?: return null
        val hit = Regex("class=\"result__snippet\"[^>]*>(.*?)</a>", RegexOption.DOT_MATCHES_ALL).find(page) ?: return null
        return Html.fromHtml(hit.groupValues[1], Html.FROM_HTML_MODE_LEGACY).toString().trim().take(300).ifBlank { null }
    }

    private fun wiki(q: String): String? = runCatching {
        val body = get("https://en.wikipedia.org/w/api.php?action=query&format=json&generator=search&gsrlimit=1&prop=extracts&exintro=1&explaintext=1&exsentences=2&gsrsearch=" + Uri.encode(q))!!
        val pages = JSONObject(body).getJSONObject("query").getJSONObject("pages")
        pages.getJSONObject(pages.keys().next()).getString("extract").trim().ifBlank { null }
    }.getOrNull()

    private fun speak(app: VaniApp, text: String) {
        fun say() { tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "answer") }
        if (tts != null) say()
        else tts = TextToSpeech(app) { if (it == TextToSpeech.SUCCESS) say() else tts = null }
    }
}
