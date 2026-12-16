package com.vani.app.assistant

import com.vani.app.data.ActionDef
import com.vani.app.data.AppDef

/*
 * INSTANT STREAM: continuous listening that acts the moment a command is complete and keeps listening.
 *
 * Everything here is pure Kotlin (no Android), so it is unit-tested on a JVM.
 *
 *   StreamEngine    keeps a cursor into the growing transcript. Every time the text grows (a partial result, a transcription
 *                   chunk) it asks the grammar for the first finished command in the words that are not handled yet, runs it,
 *                   moves the cursor past it and looks again. "open youtube search lofi" is two steps from one breath.
 *   InstantGrammar  finds commands inside a sentence: the user's control words, "open <app>", phone controls, "search / play X".
 *   SearchRoute     turns "search X" into an Intent URL for the app that is open (YouTube, Spotify, Maps...), no screen reading.
 *
 * There is no timer anywhere in this file. A command is run when its words are complete. Only two things make it wait:
 *   - a phrase that is the start of a longer one ("youtube" / "youtube music", "play" / "play despacito", a search query that
 *     is still being spoken): it runs on the next word that does not extend it, or when the engine reports the end of speech;
 *   - nothing else.
 */

/** What a grammar found in the words it was shown. */
sealed interface Look<out S> {
    /** Nothing complete yet: wait for more words. */
    data object Wait : Look<Nothing>

    /** The rest of this utterance belongs to the AI (a message to send, text to type): stop scanning until the next utterance. */
    data object Halt : Look<Nothing>

    /**
     * [step] was spoken in words[start until end]. [open]: those words may still grow into something longer, so the step runs
     * on the next word that is not part of it, or when the end of speech is reported.
     */
    data class Found<S>(val step: S, val start: Int, val end: Int, val open: Boolean = false) : Look<S>
}

fun interface Grammar<S> {
    /** [words] are the not-yet-handled words (lowercase, no punctuation). [flushed]: speech has ended, nothing more will come. */
    fun look(words: List<String>, flushed: Boolean): Look<S>
}

object StreamText {
    private val NON_WORD = Regex("[^\\p{L}\\p{M}\\p{N} ]")
    fun words(s: String): List<String> = s.lowercase().replace(NON_WORD, " ").split(' ').filter { it.isNotEmpty() }
    fun squash(s: String): String = s.lowercase().replace(NON_WORD, " ").replace(" ", "")
}

/** How an utterance ended: how many steps ran, and the words no step took (they go to the normal path / the AI). */
data class Ended(val fired: Int, val rest: String)

/**
 * One utterance at a time. [set] takes the whole text so far (speech recognisers revise it), [add] takes a piece to append
 * (Gemini's transcription chunks). Both run every step that became complete, in order, and return how many ran.
 * [end] reports the end of speech: open steps run now, and what is left over is returned.
 *
 * The cursor is counted in letters and digits, not words, so a recogniser that rewrites "you tube" as "youtube" or revises an
 * earlier word does not make a step run twice or swallow the next one.
 */
class StreamEngine<S>(private val grammar: Grammar<S>, private val onStep: (S) -> Unit) {
    private var heard = ""
    private var doneChars = 0
    private var tailAcc = 0
    private var halted = false
    private var fired = 0
    private val skipped = ArrayList<String>()

    @Synchronized fun set(full: String): Int = run(full, false)
    @Synchronized fun add(piece: String): Int = run(heard + piece, false)
    @Synchronized fun firedSoFar(): Int = fired
    @Synchronized fun text(): String = heard

    /** The end of speech: everything open runs, the engine is cleared for the next utterance. */
    @Synchronized fun end(finalText: String? = null): Ended {
        run(finalText ?: heard, true)
        val r = Ended(fired, rest())
        clear()
        return r
    }

    /** Speech ended but the text is still being finalised: open steps run now, nothing is cleared (a later [end] with the final text only runs what is new). */
    @Synchronized fun flush(): Int = run(heard, true)

    @Synchronized fun reset() = clear()

    private fun clear() { heard = ""; doneChars = 0; tailAcc = 0; halted = false; fired = 0; skipped.clear() }

    private fun tail(): List<String> {
        val ws = StreamText.words(heard)
        var acc = 0
        var k = 0
        while (k < ws.size && acc < doneChars) { acc += ws[k].length; k++ }
        tailAcc = acc
        return ws.subList(k, ws.size)
    }

    private fun run(full: String, flushed: Boolean): Int {
        heard = full
        var ran = 0
        var guard = 0
        while (!halted && guard++ < 64) {
            val ws = tail()
            if (ws.isEmpty()) return ran
            when (val l = grammar.look(ws, flushed)) {
                Look.Wait -> return ran
                Look.Halt -> { halted = true; return ran }
                is Look.Found -> {
                    if (l.open && !flushed) return ran
                    val end = l.end.coerceIn(1, ws.size)
                    for (j in 0 until l.start.coerceIn(0, end)) if (ws[j] !in InstantGrammar.SKIP) skipped += ws[j]
                    var chars = 0
                    for (j in 0 until end) chars += ws[j].length
                    doneChars = tailAcc + chars
                    fired++; ran++
                    onStep(l.step)
                }
            }
        }
        return ran
    }

    /** Words no step took: the ones skipped before a command, then everything after the cursor. Leading "and / then / please" removed. */
    private fun rest(): String {
        val all = skipped + tail()
        return all.dropWhile { it in InstantGrammar.SKIP }.joinToString(" ")
    }
}

// ---------------------------------------------------------------------------------------------------------------------------

sealed interface InstantStep {
    data class Open(val app: AppDef) : InstantStep
    data class Ctl(val control: LocalIntent.Control) : InstantStep
    data class Act(val action: ActionDef) : InstantStep
    /** [target] is a name the user said ("youtube", "maps"...) or null = whatever app is open; [play] = "play X" rather than "search X". */
    data class Search(val query: String, val target: String? = null, val play: Boolean = false) : InstantStep
}

/** The words the grammar knows. The Android side builds this from the user's settings, saved apps and installed apps. */
interface Lexicon {
    /** The user's control words: spoken words to what they run, longest first. */
    val phrases: List<Pair<List<String>, String>>
    /** What a control word's "run" text does (a saved action, a phone control, or opening an app). */
    fun runOf(run: String): InstantStep?
    /** A phone control spoken exactly as [seg]. closed = nothing can be added to it, so it runs the moment it is heard. Null = not for the stream. */
    fun control(seg: String): Pair<LocalIntent.Control, Boolean>?
    /** The app whose name, squashed, is [key]. [verb]: the user said open / launch / start (every installed app counts), else only saved apps. */
    fun app(key: String, verb: Boolean): AppDef?
    /** Another app name or control word starts with [key] and is longer. */
    fun longer(key: String): Boolean
}

class InstantGrammar(private val lexicon: () -> Lexicon) : Grammar<InstantStep> {
    companion object {
        /** Words that never start a command and are dropped from what is handed to the AI. */
        val SKIP = setOf("vani", "hey", "ok", "okay", "please", "can", "could", "you", "and", "then", "also", "now", "just", "so", "uh", "um", "kindly", "after", "that")
        private val CONNECT = setOf("and", "then", "also")
        private val OPEN_VERBS = setOf("open", "launch", "start")
        private val OPEN_LEAD = setOf("the", "my", "app")
        private val OPEN_TAIL = setOf("kholo", "khol", "karo", "kar", "do", "open", "please")
        /** Words that start a command by themselves, anywhere in a sentence. Shorter commands only count at the start or after "and / then". */
        private val STRONG = setOf("open", "launch", "turn", "switch", "set", "go", "take", "scroll", "swipe", "tap", "click", "press", "increase", "decrease", "raise", "lower",
            "lock", "close", "enable", "disable", "zoom", "select", "show", "put", "make", "wake", "dismiss", "clear", "search", "google", "play", "watch")
        /** Typing and messaging go to the verified message path, never to the stream. */
        private val FREE_TEXT = setOf("send", "message", "type", "write", "say", "saying", "text", "reply", "email", "tell")
        private val PREP = setOf("on", "in", "at", "using")
        private val NOT_QUERY_START = setOf("next", "previous", "pause", "resume", "stop", "skip", "it", "this", "that", "again", "music", "song", "video", "audio", "something")
        private val TARGETS = mapOf(
            "youtube" to "youtube", "yt" to "youtube", "youtubemusic" to "ytmusic", "ytmusic" to "ytmusic", "spotify" to "spotify", "brave" to "brave", "bravebrowser" to "brave", "bravesearch" to "brave",
            "maps" to "maps", "googlemaps" to "maps", "map" to "maps", "amazon" to "amazon", "flipkart" to "flipkart",
            "playstore" to "playstore", "wikipedia" to "wiki", "google" to "web", "chrome" to "web", "web" to "web",
        )
    }

    override fun look(words: List<String>, flushed: Boolean): Look<InstantStep> {
        val lex = lexicon()
        val n = words.size
        var i = 0
        while (i < n) {
            val w = words[i]
            if (w in SKIP) { i++; continue }
            val weakOk = weakStartOk(words, i)
            if (w in FREE_TEXT) return Look.Halt

            // 1. the user's own control words
            for ((p, run) in lex.phrases) {
                if (i + p.size > n || words.subList(i, i + p.size) != p) continue
                if (!(p.size >= 3 || w in STRONG || weakOk)) continue
                val step = lex.runOf(run) ?: continue
                val end = i + p.size
                return Look.Found(step, i, end, open = end == n && lex.longer(p.joinToString("")))
            }

            // 2. open / launch / start + an app name (one to three words; "you tube" is "youtube")
            if (w in OPEN_VERBS) {
                var from = i + 1
                while (from < n && words[from] in OPEN_LEAD) from++
                for (len in 3 downTo 1) {
                    if (from + len > n) continue
                    val key = words.subList(from, from + len).joinToString("")
                    val app = lex.app(key, true) ?: continue
                    val end = from + len
                    return Look.Found(InstantStep.Open(app), i, end, open = end == n && lex.longer(key))
                }
            }

            // 3. phone controls of two or more words ("volume up", "turn off wifi", "set a 5 minute timer")
            val limit = connectorAt(words, i + 1)
            for (len in minOf(6, limit - i) downTo 2) {
                val c = control(lex, words, i, len, weakOk) ?: continue
                return c
            }

            // 4. "search X" / "play X" / "google X" / "look up X"
            searchAt(lex, words, i)?.let { return it }

            // 5. one-word controls ("home", "back", "mute", "flashlight")
            control(lex, words, i, 1, weakOk)?.let { return it }

            // 6. a saved app's bare name ("youtube", optionally "youtube kholo")
            if (weakOk || i == 0) {
                for (len in 3 downTo 1) {
                    if (i + len > n) continue
                    val key = words.subList(i, i + len).joinToString("")
                    val app = lex.app(key, false) ?: continue
                    var end = i + len
                    while (end < n && words[end] in OPEN_TAIL) end++
                    return Look.Found(InstantStep.Open(app), i, end, open = end == n)
                }
            }
            i++
        }
        return Look.Wait
    }

    private fun control(lex: Lexicon, words: List<String>, i: Int, len: Int, weakOk: Boolean): Look<InstantStep>? {
        if (i + len > words.size) return null
        val strong = len >= 3 || words[i] in STRONG
        if (!strong && !weakOk) return null
        val (ctl, closed) = lex.control(words.subList(i, i + len).joinToString(" ")) ?: return null
        val end = i + len
        // "flash" with no on / off yet: only a command if nothing but "and / then / please" follows. "the flash is bright" is not.
        if (ctl.args["value"] == "toggle" && end < words.size && words[end] !in SKIP) return null
        return Look.Found(InstantStep.Ctl(ctl), i, end, open = end == words.size && !closed)
    }

    /** A command that is not introduced by a strong verb may only start the utterance or follow "and / then / after that". */
    private fun weakStartOk(words: List<String>, i: Int): Boolean {
        if ((0 until i).all { words[it] in SKIP }) return true
        val p = words[i - 1]
        return p in CONNECT || (p == "that" && words.getOrNull(i - 2) == "after")
    }

    /** Index of the first "and / then / after" at or after [from], else the end: a control never reaches across one. */
    private fun connectorAt(words: List<String>, from: Int): Int {
        for (j in from until words.size) if (words[j] == "and" || words[j] == "then" || (words[j] == "after" && words.getOrNull(j + 1) == "that")) return j
        return words.size
    }

    private fun searchAt(lex: Lexicon, words: List<String>, i: Int): Look<InstantStep>? {
        val n = words.size
        var from = i + 1
        var play = false
        when {
            words[i] == "search" || words[i] == "google" -> {}
            words[i] == "look" && words.getOrNull(i + 1) == "up" -> from = i + 2
            words[i] == "play" || words[i] == "watch" -> play = true
            else -> return null
        }
        if (from >= n) return Look.Wait   // the verb alone: the query is still coming, and nothing after it may run before it
        // "search on youtube for lofi", "play on spotify despacito"
        var k = from
        if (k < n && words[k] in PREP) k++
        var named: String? = null
        var used = 0
        for (len in 2 downTo 1) {
            if (k + len > n) continue
            val t = TARGETS[words.subList(k, k + len).joinToString("")]
            if (t != null) { named = t; used = len; break }
        }
        var target: String? = named
        if (named != null) { k += used; if (k < n && words[k] == "for") k++ }
        else { k = from; if (k < n && words[k] == "for") k++ }
        if (k >= n) return Look.Wait
        // "play next song", "play it again": not a query, leave the sentence to the normal path
        if (named == null && words[k] in NOT_QUERY_START) return Look.Wait
        var j = k
        while (j < n && !breaksAt(lex, words, j)) j++
        var q = words.subList(k, j).toMutableList()
        while (q.isNotEmpty() && q.last() in CONNECT) q.removeAt(q.size - 1)
        // "... on youtube" at the end of the query names the place
        if (target == null) {
            for (len in 2 downTo 1) {
                if (q.size <= len) continue
                val tw = q.subList(q.size - len, q.size).joinToString("")
                val t = TARGETS[tw] ?: continue
                if (q[q.size - len - 1] in PREP) {
                    target = t
                    q = q.subList(0, q.size - len - 1).toMutableList()
                    break
                }
            }
        }
        if (q.isEmpty()) return Look.Wait
        return Look.Found(InstantStep.Search(q.joinToString(" "), target, play), i, j, open = j == n)
    }

    /** Where a search query stops: "then", "and then", "after that", "and <command>", or "open <an app>". */
    private fun breaksAt(lex: Lexicon, words: List<String>, j: Int): Boolean {
        val w = words[j]
        if (w == "then") return true
        if (w == "after" && words.getOrNull(j + 1) == "that") return true
        if (w == "and") {
            val nx = words.getOrNull(j + 1) ?: return false
            return nx == "then" || startsCommand(lex, words, j + 1)
        }
        return openAppAt(lex, words, j)
    }

    private fun openAppAt(lex: Lexicon, words: List<String>, j: Int): Boolean {
        if (words[j] !in OPEN_VERBS) return false
        var from = j + 1
        while (from < words.size && words[from] in OPEN_LEAD) from++
        for (len in 3 downTo 1) {
            if (from + len > words.size) continue
            if (lex.app(words.subList(from, from + len).joinToString(""), true) != null) return true
        }
        return false
    }

    private fun startsCommand(lex: Lexicon, words: List<String>, j: Int): Boolean {
        if (j >= words.size) return false
        val w = words[j]
        if (w in OPEN_VERBS && openAppAt(lex, words, j)) return true
        if (w == "search" || w == "google" || w == "play" || w == "watch") return true
        for ((p, _) in lex.phrases) if (j + p.size <= words.size && words.subList(j, j + p.size) == p) return true
        val limit = connectorAt(words, j + 1)
        for (len in minOf(6, limit - j) downTo 1) {
            if (lex.control(words.subList(j, j + len).joinToString(" ")) != null) return true
        }
        return false
    }
}

// ---------------------------------------------------------------------------------------------------------------------------

/** "search X": the right page for the app that is open, as an Intent URL. Nothing is read from the screen. */
object SearchRoute {
    data class Route(val url: String, val pkg: String?)

    private fun enc(s: String) = java.net.URLEncoder.encode(s.trim(), "UTF-8")

    private fun forTarget(t: String, q: String): Route? = when (t) {
        "youtube" -> Route("https://www.youtube.com/results?search_query=" + enc(q), "com.google.android.youtube")
        "ytmusic" -> Route("https://music.youtube.com/search?q=" + enc(q), "com.google.android.apps.youtube.music")
        "spotify" -> Route("https://open.spotify.com/search/" + enc(q), "com.spotify.music")
        "brave" -> Route("https://search.brave.com/search?q=" + enc(q), "com.brave.browser")
        "maps" -> Route("https://www.google.com/maps/search/?api=1&query=" + enc(q), "com.google.android.apps.maps")
        "amazon" -> Route("https://www.amazon.in/s?k=" + enc(q), null)
        "flipkart" -> Route("https://www.flipkart.com/search?q=" + enc(q), "com.flipkart.android")
        "playstore" -> Route("https://play.google.com/store/search?c=apps&q=" + enc(q), "com.android.vending")
        "wiki" -> Route("https://en.wikipedia.org/w/index.php?search=" + enc(q), null)
        "web" -> Route("https://www.google.com/search?q=" + enc(q), null)
        else -> null
    }

    private val PKG_TARGET = mapOf(
        "com.google.android.youtube" to "youtube",
        "com.google.android.apps.youtube.music" to "ytmusic",
        "com.spotify.music" to "spotify",
        "com.brave.browser" to "brave",
        "com.google.android.apps.maps" to "maps",
        "com.amazon.mShop.android.shopping" to "amazon",
        "in.amazon.mShop.android.shopping" to "amazon",
        "com.flipkart.android" to "flipkart",
        "com.android.vending" to "playstore",
    )

    /** The target an open app implies, or null when the app has no search page of its own (the caller then searches the web). */
    fun targetOfPackage(pkg: String?): String? = pkg?.let { PKG_TARGET[it] }

    /**
     * [target]: a place the user named, else the app that is open ([contextPkg]), else YouTube for "play X" and the web for "search X".
     * Null = no direct page: the caller falls back to the normal web search tool.
     */
    fun resolve(query: String, target: String?, contextPkg: String?, play: Boolean, playDefault: String = "youtube"): Route? {
        val q = query.trim()
        if (q.isEmpty()) return null
        return effectiveTarget(target, contextPkg, play, playDefault)?.let { forTarget(it, q) }
    }

    private val MEDIA = setOf("youtube", "ytmusic", "spotify")

    /** Home screen, lock screen, notification shade, launchers: there "search" means a web search in the browser. Null (unknown) counts as home. */
    fun isHomeOrLock(pkg: String?): Boolean {
        val p = pkg?.lowercase() ?: return true
        return p == "com.android.systemui" || p.contains("launcher") || p.endsWith(".home") || p.contains("lockscreen") || p.contains("keyguard") || p == "com.miui.home" || p == "com.android.settings.intelligence" || p == "com.google.android.googlequicksearchbox"
    }

    /** Where a query goes. "play X" stays in a media app; in Play Store, Chrome or anything else it means a YouTube video. */
    fun effectiveTarget(target: String?, contextPkg: String?, play: Boolean, playDefault: String = "youtube"): String? {
        val t = target ?: targetOfPackage(contextPkg)
        return if (play && (t == null || t !in MEDIA)) playDefault else t
    }

    /** The app really in front right now. Skips Vani's own overlay window. Null when it cannot be read. */
    fun frontPackage(): String? = runCatching {
        val svc = com.vani.app.executor.VaniAccessibilityService.instance ?: return@runCatching null
        val own = svc.packageName
        svc.rootInActiveWindow?.packageName?.toString()?.takeIf { it != own }
            ?: svc.windows.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                .sortedByDescending { it.layer }
                .firstNotNullOfOrNull { it.root?.packageName?.toString()?.takeIf { p -> p != own } }
    }.getOrNull()
}

/** Which phone controls may run from a half-spoken sentence, and which must go through the normal path (spoken answers, secrets, calls). */
object StreamControls {
    private val NORMAL_PATH = setOf(
        "call", "send_sms", "type_password", "set_auto_pin_pay", "remember_rule", "forget_rule", "vani_timer",
        "read_sms", "read_notifications", "read_calendar", "call_log", "add_event", "remind_me", "dnd_for",
        // searches and links are the grammar's own "search / play X" step: the shared matcher would run them on half a query
        "web_search", "open_url",
        "smart_cleanup", "photos", "file_search", "organizer", "contact_groups", "contact_notes", "clipboard_history", "app_control", "call_stats", "block_number", "delete_texts",
    )
    /** Controls whose reply is the answer itself: the normal path speaks it. */
    private val ANSWERS = setOf("battery", "time", "date", "storage", "current_app", "wifi_state", "bluetooth_state", "say")

    /** (control, closed) or null when this control is not for the stream. closed = it can run the moment it is heard. */
    fun accept(seg: String, c: LocalIntent.Control): Pair<LocalIntent.Control, Boolean>? {
        if (c.tool in NORMAL_PATH || c.tool.startsWith("save_")) return null
        if (c.tool == "system_action" && c.args["key"] in ANSWERS) return null
        val d = LocalControls.earlyDelayMs(seg, c)
        // "toggle" = the user did not say on or off yet ("flash"): the next word may be "on" or "off"
        val closed = d == LocalControls.EARLY_FAST_MS && c.args["value"] != "toggle"
        return c to closed
    }
}
