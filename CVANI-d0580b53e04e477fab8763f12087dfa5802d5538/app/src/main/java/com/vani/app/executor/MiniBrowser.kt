package com.vani.app.executor

import android.app.DownloadManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.webkit.WebChromeClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import com.vani.app.VaniApp
import com.vani.app.assistant.Roman
import org.json.JSONObject

/** A small browser inside the overlay, driven by voice. No account or address bar. */
object MiniBrowser {
    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    val isOpen get() = web?.isAttachedToWindow == true

    private val OTHER = Regex("\\b(?:youtube|spotify|whatsapp|amazon|flipkart|play store|files?|pdf|contacts?|phone|gallery|apps?|messages?)\\b")
    private val SEARCH = Regex("^(?:google|browse)\\s+(.+)$|^(.+?)\\s+google karo$")
    private val WIKI = Regex("^(?:wikipedia|wiki)\\s+(.+)$|^(.+?)\\s+(?:on|in) wikipedia$")
    private val SITE = Regex("^(?:open|go to|visit)\\s+([a-z0-9-]+(?:\\.[a-z0-9-]+)+(?:/\\S*)?)$")
    private val CLICK = Regex("^(?:click|tap|open link|open result|select|choose|check)\\s+(?:on\\s+)?(?:number\\s+|link\\s+|result\\s+)?(.+)$")
    private val HOLD = Regex("^(?:long press|hold)\\s+(?:on\\s+)?(?:number\\s+)?(.+)$")
    private val TYPE = Regex("^(?:type|likho)\\s+(.+?)(?:\\s+in\\s+(.+))?$")
    private val FIND = Regex("^find\\s+(.+?)\\s+(?:on|in) (?:this )?page$")
    private val TAB = Regex("^(?:tab|switch to tab)\\s+(\\w+)$")
    private val SAVE = Regex("^download(?:\\s+(?:number\\s+|link\\s+)?(.+))?$")
    private val NUMBERS = listOf("one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten")
    private val tabs = mutableListOf<WebView>()
    private var tts: TextToSpeech? = null
    private val STOP_TALK = listOf("stop reading", "stop speaking", "chup", "ruko")

    // Every control on the page, including open shadow roots, with the label a person would call it by.
    private const val DOM = "var A=[];(function walk(r){r.querySelectorAll('*').forEach(function(e){" +
        "if(e.matches('a,button,input,textarea,select,summary,video,audio,img,[role=button],[role=link],[role=tab],[role=checkbox],[onclick]'))A.push(e);" +
        "if(e.shadowRoot)walk(e.shadowRoot)})})(document);" +
        "function L(e){return [e.innerText,e.getAttribute('aria-label'),e.placeholder,e.title,e.alt,e.name,e.value].filter(Boolean).join(' ').toLowerCase()}" +
        "function V(e){var r=e.getBoundingClientRect();return r.width>0&&r.height>0}" +
        "function F(n,s){if(n)return document.querySelector('[data-vn=\\''+n+'\\']');var m=A.filter(function(e){return V(e)&&L(e).indexOf(s)>=0});" +
        "return m.filter(function(e){return L(e).trim()===s})[0]||m[0]}"

    private fun number(x: String) = x.toIntOrNull() ?: (NUMBERS.indexOf(x) + 1).takeIf { it > 0 }

    fun handles(said: String): Boolean {
        val t = clean(said)
        return SpokenSearch.query(t) != null || t in STOP_TALK || command(t) != null || openFor(t) != null
    }

    private fun clean(said: String) = Roman.of(said).lowercase().trim().trimEnd('.', '!', '?', ',').removePrefix("vani ").trim()

    /** True when the sentence was a browser command and has been carried out. */
    fun voice(app: VaniApp, said: String): Boolean {
        val t = clean(said)
        if (t in STOP_TALK) { SpokenSearch.stop(); tts?.stop(); return true }
        // Every search and question opens the embedded browser straight away.
        SpokenSearch.query(t)?.let { q ->
            if (!app.overlay.canMorph()) return false
            main.post { load(app, google(q)); MorphPanel.stay() }
            return true
        }
        val act = command(t) ?: openFor(t)?.let { url -> { load(app, url) } } ?: return false
        if (!app.overlay.canMorph()) return false
        main.post { act(); if (isOpen) MorphPanel.stay() }
        return true
    }

    private fun openFor(t: String): String? {
        SITE.matchEntire(t)?.let { return "https://" + it.groupValues[1] }
        fun part(r: Regex) = r.matchEntire(t)?.let { m -> m.groupValues[1].ifBlank { m.groupValues[2] } }
        part(WIKI)?.let { return "https://en.m.wikipedia.org/w/index.php?search=" + Uri.encode(it) }
        if (OTHER.containsMatchIn(t)) return null
        if (Regex("\\b(?:weather|mausam)\\b").containsMatchIn(t) && !t.startsWith("open")) return google(t)
        return part(SEARCH)?.let { google(it) }
    }

    fun google(q: String) = "https://www.google.com/search?q=" + Uri.encode(q)

    private fun command(t: String): (() -> Unit)? {
        if (!isOpen) return null
        val w = web ?: return null
        val app = w.context.applicationContext as VaniApp
        fun js(code: String): () -> Unit = { w.evaluateJavascript("(function(){$code})()", null) }
        fun onElement(x: String, action: String) = js(DOM + "var e=F(${number(x) ?: 0},${JSONObject.quote(x)});" +
            "document.querySelectorAll('.vn').forEach(function(b){b.remove()});if(e){e.scrollIntoView({block:'center'});$action}")
        return when {
            t in listOf("close browser", "browser band karo", "close the browser", "band karo") -> { { tts?.stop(); MorphPanel.close() } }
            t in listOf("scroll down", "scroll", "neeche", "niche karo", "scroll karo") -> js("window.scrollBy({top:innerHeight*0.8,behavior:'smooth'})")
            t in listOf("scroll up", "upar", "upar karo") -> js("window.scrollBy({top:-innerHeight*0.8,behavior:'smooth'})")
            t in listOf("go to top", "top") -> js("window.scrollTo(0,0)")
            t in listOf("go to bottom", "bottom") -> js("window.scrollTo(0,document.body.scrollHeight)")
            t in listOf("scroll left", "scroll right") -> js("window.scrollBy({left:innerWidth*${if (t.endsWith("left")) -0.8 else 0.8},behavior:'smooth'})")
            t in listOf("back", "go back", "peeche", "piche jao") -> { { if (w.canGoBack()) w.goBack() } }
            t in listOf("forward", "go forward") -> { { if (w.canGoForward()) w.goForward() } }
            t in listOf("reload", "refresh") -> { { w.reload() } }
            t == "stop loading" -> { { w.stopLoading() } }
            t == "zoom in" -> { { w.zoomIn() } }
            t == "zoom out" -> { { w.zoomOut() } }
            t in listOf("new tab", "naya tab") -> { { open(app, "https://www.google.com") } }
            t == "close tab" -> { { closeTab(app) } }
            t == "next tab" -> { { if (tabs.size > 1) switch(app, tabs[(tabs.indexOf(w) + 1) % tabs.size]) } }
            TAB.matches(t) -> { { number(TAB.matchEntire(t)!!.groupValues[1])?.let { n -> tabs.getOrNull(n - 1)?.let { switch(app, it) } } } }
            t in listOf("read", "read page", "read this", "padho", "padh ke sunao") -> { { read(w) } }
            t in listOf("stop reading", "chup", "ruko") -> { { tts?.stop() } }
            t in listOf("play video", "pause video") -> js("var v=document.querySelector('video,audio');if(v)v.${if (t.startsWith("play")) "play" else "pause"}()")
            t in listOf("accept cookies", "accept all", "reject cookies", "reject all") -> onElement(if (t.startsWith("accept")) "accept" else "reject", "e.click()")
            t in listOf("show numbers", "numbers dikhao") -> js(DOM +
                "document.querySelectorAll('.vn').forEach(function(b){b.remove()});var n=0;A.forEach(function(e){e.removeAttribute('data-vn');" +
                "var r=e.getBoundingClientRect();if(!V(e)||r.bottom<0||r.top>innerHeight)return;e.setAttribute('data-vn',++n);" +
                "var b=document.createElement('b');b.className='vn';b.textContent=n;b.style.cssText='position:fixed;z-index:2147483647;background:#111;color:#fff;font:bold 11px sans-serif;padding:1px 4px;border-radius:6px;pointer-events:none;left:'+r.left+'px;top:'+r.top+'px';" +
                "document.body.appendChild(b)})")
            t in listOf("enter", "submit", "search it") -> js("var e=document.activeElement;if(e&&e.form)e.form.requestSubmit()")
            FIND.matches(t) -> { { w.findAllAsync(FIND.matchEntire(t)!!.groupValues[1]); w.findNext(true) } }
            SAVE.matches(t) -> {
                val x = SAVE.matchEntire(t)!!.groupValues[1]
                if (x.isBlank() || x in listOf("this", "page", "this page")) { { save(app, w.url.orEmpty(), w.settings.userAgentString, null, null) } }
                else { {
                    w.evaluateJavascript("(function(){$DOM var e=F(${number(x) ?: 0},${JSONObject.quote(x)});return e?(e.href||e.currentSrc||e.src||''):''})()") { r ->
                        val url = runCatching { org.json.JSONArray("[$r]").getString(0) }.getOrDefault("")
                        save(app, url, w.settings.userAgentString, null, null)
                    }
                } }
            }
            TYPE.matches(t) -> {
                val (v, field) = TYPE.matchEntire(t)!!.destructured
                js(DOM + "var f=${JSONObject.quote(field)};var I=A.filter(function(e){return V(e)&&e.matches('textarea,input:not([type=hidden]):not([type=submit]):not([type=button])')});" +
                    "var e=f?I.filter(function(x){return L(x).indexOf(f)>=0})[0]:(I.indexOf(document.activeElement)>=0?document.activeElement:I[0]);if(!e)return;e.focus();" +
                    "var p=e.tagName==='TEXTAREA'?HTMLTextAreaElement.prototype:HTMLInputElement.prototype;Object.getOwnPropertyDescriptor(p,'value').set.call(e,${JSONObject.quote(v)});" +
                    "e.dispatchEvent(new Event('input',{bubbles:true}));e.dispatchEvent(new Event('change',{bubbles:true}))")
            }
            HOLD.matches(t) -> onElement(HOLD.matchEntire(t)!!.groupValues[1],
                "e.dispatchEvent(new MouseEvent('contextmenu',{bubbles:true}));e.dispatchEvent(new TouchEvent('touchstart',{bubbles:true}));setTimeout(function(){e.dispatchEvent(new TouchEvent('touchend',{bubbles:true}))},800)")
            CLICK.matches(t) -> {
                val x = CLICK.matchEntire(t)!!.groupValues[1]
                // A dropdown choice comes first, then any control.
                js(DOM + "var s=${JSONObject.quote(x)};var o=[].find.call(document.querySelectorAll('option'),function(o){return o.text.toLowerCase()===s});" +
                    "if(o){o.parentNode.closest('select').value=o.value;o.parentNode.closest('select').dispatchEvent(new Event('change',{bubbles:true}));return}" +
                    "var e=F(${number(x) ?: 0},s);document.querySelectorAll('.vn').forEach(function(b){b.remove()});if(e){e.scrollIntoView({block:'center'});e.focus();e.click()}")
            }
            else -> null
        }
    }

    private fun read(w: WebView) {
        w.evaluateJavascript("(document.querySelector('article,main,#content')||document.body).innerText") { r ->
            val text = runCatching { org.json.JSONArray("[$r]").getString(0) }.getOrDefault("")
            if (text.isBlank()) return@evaluateJavascript
            fun speak() { text.take(12_000).chunked(3_500).forEachIndexed { i, part ->
                tts?.speak(part, if (i == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "page$i") } }
            if (tts != null) speak()
            else tts = TextToSpeech(w.context.applicationContext) { status -> if (status == TextToSpeech.SUCCESS) speak() else tts = null }
        }
    }

    private fun save(app: VaniApp, url: String, agent: String?, disposition: String?, mime: String?) {
        val ok = url.startsWith("http") && runCatching {
            val name = URLUtil.guessFileName(url, disposition, mime)
            val r = DownloadManager.Request(Uri.parse(url))
                .setTitle(name)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            agent?.let { r.addRequestHeader("User-Agent", it) }
            CookieManager.getInstance().getCookie(url)?.let { r.addRequestHeader("Cookie", it) }
            app.getSystemService(DownloadManager::class.java).enqueue(r)
        }.isSuccess
        Toast.makeText(app, if (ok) "Downloading to Downloads" else "Could not download that", Toast.LENGTH_SHORT).show()
    }

    fun load(app: VaniApp, url: String) {
        val current = web
        if (current != null) { current.loadUrl(url); if (!current.isAttachedToWindow) switch(app, current) } else open(app, url)
    }

    private fun open(app: VaniApp, url: String) {
        val w = WebView(app).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.setSupportZoom(true)
            webViewClient = WebViewClient()
            setOnTouchListener { _, _ -> MorphPanel.stay(); false }
            loadUrl(url)
        }
        w.setDownloadListener { link, agent, disposition, mime, _ -> save(app, link, agent, disposition, mime) }
        tabs.add(w)
        switch(app, w)
    }

    private fun closeTab(app: VaniApp) {
        val w = web ?: return
        tabs.remove(w)
        web = tabs.lastOrNull()
        val next = web
        if (next != null) switch(app, next) else MorphPanel.close()
        (w.parent as? ViewGroup)?.removeView(w)
        w.destroy()
    }

    /** Address pill, loading line, rounded page and a button bar around the WebView. */
    private fun frame(app: VaniApp, w: WebView): View {
        fun dp(v: Int) = (v * app.resources.displayMetrics.density).toInt()
        val dark = BlackoutOverlay.black || app.latestPrefs.overlayBg.lowercase() != "#ffffff"
        val ink = Color.parseColor(if (dark) "#F2F4F8" else "#111827")
        val soft = Color.parseColor(if (dark) "#1FFFFFFF" else "#0F111827")
        fun round(r: Int) = GradientDrawable().apply { setColor(soft); cornerRadius = dp(r).toFloat() }
        val host = TextView(app).apply {
            textSize = 12f; setTextColor(ink); gravity = Gravity.CENTER; maxLines = 1
            background = round(16); setPadding(dp(12), dp(7), dp(12), dp(7))
        }
        fun label() {
            val site = Uri.parse(w.url.orEmpty()).host.orEmpty().removePrefix("www.")
            host.text = if (tabs.size > 1) "$site  ·  ${tabs.indexOf(w) + 1}/${tabs.size}" else site
        }
        label()
        val line = ProgressBar(app, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progressTintList = ColorStateList.valueOf(Color.parseColor("#3B82F6")); visibility = View.INVISIBLE
        }
        w.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, p: Int) {
                line.progress = p; line.visibility = if (p < 100) View.VISIBLE else View.INVISIBLE; label()
            }
        }
        val page = FrameLayout(app).apply {
            background = round(18); clipToOutline = true
            addView(w, FrameLayout.LayoutParams(-1, -1))
        }
        val bar = LinearLayout(app)
        listOf<Pair<String, () -> Unit>>(
            "‹" to { if (w.canGoBack()) w.goBack() }, "›" to { if (w.canGoForward()) w.goForward() },
            "↻" to { w.reload() }, "+" to { open(app, "https://www.google.com") },
        ).forEach { (icon, act) ->
            bar.addView(TextView(app).apply {
                text = icon; textSize = 20f; setTextColor(ink); gravity = Gravity.CENTER; background = round(18)
                setOnClickListener { MorphPanel.stay(); act() }
            }, LinearLayout.LayoutParams(0, dp(36), 1f).apply { marginStart = dp(3); marginEnd = dp(3) })
        }
        return LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            addView(host, LinearLayout.LayoutParams(-1, -2))
            addView(line, LinearLayout.LayoutParams(-1, dp(3)))
            addView(page, LinearLayout.LayoutParams(-1, (app.resources.displayMetrics.heightPixels * 0.42f).toInt()))
            addView(bar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
    }

    private fun switch(app: VaniApp, w: WebView) {
        (w.parent as? ViewGroup)?.removeView(w)
        web = w
        MorphPanel.show(app, "", frame(app, w), LinearLayout.LayoutParams.WRAP_CONTENT, 180_000L, wide = true)
    }
}
