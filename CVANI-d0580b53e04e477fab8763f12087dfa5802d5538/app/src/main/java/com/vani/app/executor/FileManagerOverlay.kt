package com.vani.app.executor

import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import com.vani.app.VaniApp
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The file manager: a small half-screen sheet (assets/overlay/files.html) that pops up when a file task starts and shows
 * every change as it happens. Tap the dim area outside it, press back, or say "close" and it goes away.
 * All real work stays in [FileOps]; this only shows it, and lets the user do the same things by hand.
 */
object FileManagerOverlay {
    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    private var wm: WindowManager? = null
    private var ready = false
    private var startPath = ""
    private val queue = ArrayList<String>()
    @Volatile private var busy = 0
    /** After the user dismisses the sheet, the rest of the same task must not pop it back up. */
    @Volatile private var quietUntil = 0L
    /** The folder the sheet is showing right now ("" = the storage root), so "create folder x" lands where the user is looking. */
    @Volatile var cwd = ""
        private set
    /** Right after a voice "go to", ignore the page's own position reports until it has caught up. */
    @Volatile private var holdUntil = 0L

    val isOpen: Boolean get() = web != null

    /** The folder voice and tools should treat as "here": the sheet's folder while it is open, the storage root otherwise. */
    fun baseFor(fo: FileOps): File {
        if (!isOpen) return fo.at("")
        return runCatching { fo.at(cwd) }.getOrNull()?.takeIf { it.isDirectory } ?: fo.at("")
    }

    /** Shows [rel] in the sheet and makes it "here". */
    fun go(rel: String) {
        cwd = norm(rel); holdUntil = System.currentTimeMillis() + 1500L
        nav(rel, true, emptyList(), go = true)
    }

    // ---------- open and close ----------
    /** "open file manager": shows the sheet (at [spec] when given). */
    fun open(c: Context, spec: String = ""): String {
        val fo = FileTools.ops(c)
        val start = runCatching { if (spec.isBlank()) "" else fo.resolve(spec).let { if (it.isDirectory) it else it.parentFile ?: it }.let(fo::displayPath) }.getOrNull() ?: ""
        quietUntil = 0L
        if (!show(c, norm(start))) throw StepFailure(
            if (VaniAccessibilityService.instance == null && !Settings.canDrawOverlays(c)) "FAILED: Vani needs permission to draw over other apps (or the accessibility service on) to show the file manager."
            else "FAILED: the file manager did not appear in time. Say open file manager again.")
        if (isOpen && start.isNotEmpty()) go(start)
        return "VERIFIED: the file manager is open${if (start.isNotEmpty() && start != "/") " at $start" else ""}. Say what to do with the files; say close when done."
    }

    fun close() { onMain { hide() } }

    private fun hide() {
        val v = web ?: return
        quietUntil = System.currentTimeMillis() + 12_000L
        val m = wm
        web = null; ready = false; queue.clear(); busy = 0; cwd = ""
        runCatching { v.evaluateJavascript("fm.bye()", null) }
        main.postDelayed({ runCatching { m?.removeView(v) }; runCatching { v.destroy() } }, 190L)
    }

    private fun show(c: Context, rel: String): Boolean = onMain {
        if (web != null) return@onMain true
        val svc = VaniAccessibilityService.instance
        val type = when {
            svc != null -> WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
            Settings.canDrawOverlays(c) -> WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else -> return@onMain false
        }
        val host = svc ?: c.applicationContext
        val manager = host.getSystemService(WindowManager::class.java) ?: return@onMain false
        val v = WebView(host)
        v.settings.javaScriptEnabled = true
        v.setBackgroundColor(0)
        v.isFocusableInTouchMode = true
        v.addJavascriptInterface(Bridge(c.applicationContext), "N")
        v.webViewClient = object : WebViewClient() {}
        v.setOnKeyListener { _, code, e -> if (code == KeyEvent.KEYCODE_BACK && e.action == KeyEvent.ACTION_UP) { hide(); true } else false }
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT, type,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED, PixelFormat.TRANSLUCENT
        ).apply { softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or WindowManager.LayoutParams.SOFT_INPUT_STATE_HIDDEN }
        v.loadUrl("file:///android_asset/overlay/files.html")
        if (runCatching { manager.addView(v, p) }.isFailure) { v.destroy(); return@onMain false }
        web = v; wm = manager; ready = false; startPath = rel; cwd = rel; queue.clear()
        v.requestFocus()
        true
    } == true

    /** The page calls this once it has loaded: send the look and the first folder, then everything that happened meanwhile. */
    private fun pageReady(c: Context) = main.post {
        val v = web ?: return@post
        ready = true
        v.evaluateJavascript("fm.init(${JSONObject().put("path", startPath).put("theme", look(c))})", null)
        queue.forEach { v.evaluateJavascript(it, null) }; queue.clear()
    }

    /** Background, radius, outline and accent come from the user's Overlay settings, so the sheet matches the rest of Vani. */
    private fun look(c: Context): JSONObject {
        val p = VaniApp.get(c).latestPrefs
        return JSONObject().put("bg", p.overlayBg).put("accent", p.accent).put("radius", p.overlayRadius).put("opacity", p.overlayOpacity)
            .put("outline", p.overlayOutline).put("text", p.overlayText.toDouble())
    }

    // ---------- live feed ----------
    private fun js(code: String) = main.post { val v = web ?: return@post; if (ready) v.evaluateJavascript(code, null) else queue.add(code) }
    private fun ev(name: String, d: JSONObject = JSONObject()) = js("fm.ev(${JSONObject.quote(name)},$d)")
    private fun norm(p: String) = if (p == "/") "" else p.trim('/')

    /** A task is starting: pop the sheet up (already looking at the right folder) and show the working line. */
    fun begin(c: Context, hint: () -> String?) {
        busy++
        if (!isOpen && System.currentTimeMillis() < quietUntil) return
        if (!isOpen) { val h = norm(hint() ?: ""); if (!show(c, h)) { busy--; return } }
        ev("busy", JSONObject().put("on", true))
    }
    fun end() { if (busy > 0) busy--; if (isOpen) ev("busy", JSONObject().put("on", false)) }

    /** Called by [FileOps] after every verified change. */
    fun onFileEvent(e: FileOps.FileEvent) {
        if (!isOpen) return
        ev("op", JSONObject().put("kind", e.kind).put("path", norm(e.path)).put("from", norm(e.from)))
    }

    /** [go] = the page must jump into that folder (it becomes the folder shown); without it the page only reveals the spot. */
    fun nav(rel: String, dir: Boolean, hi: List<String> = emptyList(), go: Boolean = false) {
        if (!isOpen) return
        if (go && dir) { cwd = norm(rel); holdUntil = System.currentTimeMillis() + 1500L }
        ev("nav", JSONObject().put("path", norm(rel)).put("dir", dir).put("go", go).put("hi", JSONArray(hi.map(::norm))))
    }
    /** Shows a file or folder the task looked at (info, read). */
    fun reveal(fo: FileOps, f: File) {
        if (!isOpen) return
        val r = fo.displayPath(f)
        if (f.isDirectory) nav(r, true) else nav(fo.displayPath(f.parentFile ?: f), true, listOf(r))
    }
    /** A list the task produced (found files, biggest, duplicates). */
    fun results(fo: FileOps, title: String, files: List<File>) {
        if (!isOpen) return
        val a = JSONArray(); files.take(80).forEach { a.put(JSONObject().put("p", norm(fo.displayPath(it))).put("d", it.isDirectory)) }
        ev("results", JSONObject().put("title", title).put("paths", a))
    }

    private fun <T> onMain(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) return runCatching(block).getOrNull()
        val latch = CountDownLatch(1); var out: T? = null
        main.post { out = runCatching(block).getOrNull(); latch.countDown() }
        latch.await(6, TimeUnit.SECONDS)   // the first WebView on a cold phone can take a few seconds
        return out
    }

    // ---------- what the page can ask the phone ----------
    private class Bridge(private val c: Context) {
        private fun fo() = FileTools.ops(c)
        private fun err(e: Throwable) = JSONObject().put("ok", false).put("msg", (e.message ?: "Failed").removePrefix("FAILED: ").take(140)).toString()
        private fun ok(msg: String) = JSONObject().put("ok", true).put("msg", msg.removePrefix("VERIFIED: ")).toString()

        @JavascriptInterface fun ready() = pageReady(c)
        @JavascriptInterface fun close() = FileManagerOverlay.close()
        /** The page tells the phone which folder it is showing (after the user taps into one by hand, or a voice "go to"). */
        @JavascriptInterface fun here(p: String) { if (System.currentTimeMillis() >= holdUntil) cwd = norm(p) }

        @JavascriptInterface fun ls(rel: String): String = runCatching {
            val a = JSONArray()
            fo().at(rel).listFiles()?.filter { !it.name.startsWith(".") }?.forEach { a.put(JSONObject().put("n", it.name).put("d", if (it.isDirectory) 1 else 0)) }
            a.toString()
        }.getOrDefault("[]")

        @JavascriptInterface fun search(rel: String, q: String): String = runCatching {
            val f = fo(); val a = JSONArray()
            f.search(f.at(rel), q, limit = 150).forEach { a.put(JSONObject().put("p", norm(f.displayPath(it))).put("d", if (it.isDirectory) 1 else 0)) }
            a.toString()
        }.getOrDefault("[]")

        /** A path typed in the address bar. Uses the same forgiving matching as voice ("downloads/trip photoz"). */
        @JavascriptInterface fun goto(text: String): String = runCatching {
            val f = fo()
            val t = text.trim().replace(Regex("^(phone|/storage/emulated/0)(/|$)", RegexOption.IGNORE_CASE), "")
            val hit = if (t.isBlank()) f.at("") else f.resolve(t)
            JSONObject().put("ok", true).put("p", norm(f.displayPath(hit))).put("d", if (hit.isDirectory) 1 else 0).toString()
        }.getOrElse { err(it) }

        @JavascriptInterface fun open(rel: String): String = runCatching {
            FileTools.run(c, "open") { k -> if (k == "path") rel else "" }; "1"
        }.getOrElse { err(it) }

        @JavascriptInterface fun act(json: String): String = runCatching {
            val o = JSONObject(json); val f = fo()
            fun paths() = (0 until (o.optJSONArray("paths")?.length() ?: 0)).map { o.getJSONArray("paths").getString(it) }
            when (o.getString("op")) {
                "new" -> {
                    var cur = f.at(o.optString("dir"))
                    val parts = o.getString("path").split('/').map { it.trim() }.filter { it.isNotEmpty() }
                    val isFile = !o.getString("path").trim().endsWith("/") && Regex("\\.[^.\\s]+$").containsMatchIn(parts.last())
                    parts.forEachIndexed { i, part ->
                        if (i == parts.lastIndex && isFile) { val t = f.uniqueTarget(cur, part); f.write(t, "", false) }
                        else { f.mkdir(cur, part); cur = File(cur, part) }
                    }
                    ok("Created ${parts.joinToString("/")}")
                }
                "rename" -> ok(f.rename(f.at(o.getString("path")), o.getString("name")))
                "delete" -> { val n = paths().map { f.at(it) }.onEach { f.delete(it) }.size; ok("Deleted $n")  }
                "copy" -> { val to = f.at(o.optString("to")); paths().forEach { f.copy(f.at(it), to) }; ok("Copied") }
                "move" -> { val to = f.at(o.optString("to")); paths().forEach { f.move(f.at(it), to) }; ok("Moved") }
                "undo" -> { repeat(o.optInt("n", 1)) { f.undoLast() }; ok("Undone") }
                "share" -> {
                    // folders are zipped first (the zip shows up in the sheet), then everything goes to the share screen
                    val items = paths().map { f.at(it) }
                    val files = items.flatMap { if (it.isDirectory) { val z = f.uniqueTarget(it.parentFile ?: it, it.name + ".zip"); f.zip(listOf(it), z); listOf(z) } else listOf(it) }
                    FileManagerOverlay.close(); FileTools.shareFiles(c, files, ""); ok("Share screen opened")
                }
                else -> throw FileFailure("FAILED: unknown action.")
            }
        }.getOrElse { err(it) }
    }
}
