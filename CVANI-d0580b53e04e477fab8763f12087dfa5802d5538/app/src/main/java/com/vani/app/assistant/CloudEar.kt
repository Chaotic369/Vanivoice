package com.vani.app.assistant

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Base64
import kotlinx.coroutines.*
import okhttp3.OkHttpClient

/** Mic -> gemini-3.5-transcribe-live. Partial and final words go to the app's own instant actions. */
class CloudEar(private val scope: CoroutineScope, private val key: suspend () -> String?,
               private val partial: (String) -> Unit, private val final: (String) -> Unit, private val failed: () -> Unit,
               private val muted: () -> Boolean = { false }) {
    private val http = OkHttpClient.Builder().readTimeout(0, java.util.concurrent.TimeUnit.MILLISECONDS).build()
    private var job: Job? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch(Dispatchers.IO) {
            val k = key()?.takeIf { it.isNotBlank() } ?: return@launch failed()
            val rec = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, 8192)
            if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return@launch failed() }
            val fx = MicFx.attach(rec.audioSessionId)   // kept until the recording ends (a dropped effect object is garbage collected and switches off)
            val cleaner = MicCleaner()
            val cap = Captioner(http, k, final, partial)
            val chunk = ByteArray(640)   // 20 ms frames
            try {
                rec.startRecording()
                while (isActive) {
                    val n = rec.read(chunk, 0, chunk.size)
                    if (n < 0) { failed(); break }
                    if (n > 0) cleaner.process(chunk, n)
                    if (muted()) chunk.fill(0)   // silence instead of Vani's own voice
                    if (n > 0) cap.send(Base64.encodeToString(chunk, 0, n, Base64.NO_WRAP))
                }
            } finally { cap.close(); runCatching { rec.stop() }; rec.release(); fx.release() }
        }
    }

    fun stop() { job?.cancel(); job = null }
}
