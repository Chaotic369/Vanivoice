package com.vani.app.assistant

import okhttp3.*
import okio.ByteString
import org.json.JSONObject

/** A second, text-only Live session that shows the user's words while they are still speaking. Commands stay with the main session. */
class Captioner(private val http: OkHttpClient, private val key: String, private val done: (String) -> Unit = {}, private val show: (String) -> Unit) {
    @Volatile private var ws: WebSocket? = null
    @Volatile private var ready = false
    @Volatile private var retryAt = 0L
    private val early = java.util.concurrent.ConcurrentLinkedQueue<String>()
    @Volatile var lastTextMs = 0L
        private set

    /** True while captions are really arriving; otherwise the main session's transcript is shown. */
    fun live() = System.currentTimeMillis() - lastTextMs < 3000L

    /** Sends one mic frame; (re)connects when needed, including after the 10 minute session limit. */
    fun send(b64: String) {
        // Keep up to 5 s of speech while connecting, so the first words are not lost.
        early.add(b64); while (early.size > 250) early.poll()
        if (ws == null) { if (System.currentTimeMillis() >= retryAt) open() ; return }
        if (ready) while (true) { val f = early.poll() ?: break; frame(f) }
    }

    private fun frame(b64: String) {
        ws?.send("""{"realtimeInput":{"audio":{"data":"$b64","mimeType":"audio/pcm;rate=16000"}}}""")
    }

    private fun open() {
        val url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$key"
        ws = http.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send("""{"setup":{"model":"models/gemini-3.5-transcribe-live","generationConfig":{"responseModalities":["TEXT"]},"inputAudioTranscription":{}}}""")
            }
            override fun onMessage(webSocket: WebSocket, text: String) = handle(webSocket, text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(webSocket, bytes.utf8())
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); drop(webSocket) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = drop(webSocket)
        })
    }

    private fun handle(from: WebSocket, raw: String) {
        if (from !== ws) return
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return
        if (o.has("setupComplete")) { ready = true; return }
        val sc = o.optJSONObject("serverContent") ?: return
        for (field in listOf("interimInputTranscription", "inputTranscription")) {
            val t = sc.optJSONObject(field)?.optString("text").orEmpty().trim()
            if (t.isEmpty()) continue
            lastTextMs = System.currentTimeMillis(); show(t)
            if (field == "inputTranscription") done(t)
        }
    }

    private fun drop(from: WebSocket) {
        if (from !== ws) return
        ws = null; ready = false; retryAt = System.currentTimeMillis() + 3000L
    }

    fun close() { val s = ws; ws = null; ready = false; s?.close(1000, null) }
}
