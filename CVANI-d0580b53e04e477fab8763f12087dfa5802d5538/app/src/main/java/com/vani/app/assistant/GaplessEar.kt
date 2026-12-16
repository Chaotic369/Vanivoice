package com.vani.app.assistant

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.k2fsa.sherpa.onnx.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * The ear with no gaps. One AudioRecord and one streaming recogniser (sherpa-onnx online transducer, e.g. the English zipformer
 * imported in Settings > Local live mode as "streaming") run for the whole session. Audio is never stopped, restarted or
 * dropped between phrases: Android's SpeechRecognizer has to be re-armed after every phrase, and what is said in that moment
 * is lost. Here there is no such moment.
 *
 *  - [onPartial] gets the text so far, about every 50 ms while someone speaks. The instant stream turns it into commands.
 *  - [onEnd] gets the finished utterance when the model hears the end of it ([ENDPOINT_SEC] of silence); the stream is reset
 *    in place (the microphone keeps running) so the next phrase starts clean.
 */
class GaplessEar(
    private val scope: CoroutineScope,
    private val onPartial: (String) -> Unit,
    private val onEnd: (String) -> Unit,
    private val onLevel: (Float) -> Unit,
    private val onFail: () -> Unit,
    private val muted: () -> Boolean = { false },
) {
    companion object {
        private const val TAG = "VaniGaplessEar"
        private const val RATE = 16000
        /** Trailing silence that closes an utterance. Commands never wait for it; only an open one (a search) and the AI path do. */
        const val ENDPOINT_SEC = 0.3f

        fun available(profile: LocalModel.Profile?): Boolean = profile != null && profile.streaming && profile.kind == "transducer"

        private fun config(p: LocalModel.Profile) = OnlineRecognizerConfig().apply {
            featConfig = FeatureConfig().apply { sampleRate = RATE; featureDim = 80 }
            modelConfig = OnlineModelConfig().apply {
                transducer = OnlineTransducerModelConfig().apply {
                    encoder = p.file("encoder.onnx").absolutePath
                    decoder = p.file("decoder.onnx").absolutePath
                    joiner = p.file("joiner.onnx").absolutePath
                }
                tokens = p.file("tokens.txt").absolutePath
                numThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4); provider = "cpu"; debug = false
            }
            decodingMethod = "greedy_search"
            enableEndpoint = true
            endpointConfig = EndpointConfig(
                EndpointRule(false, 2.4f, 0.0f),
                EndpointRule(true, ENDPOINT_SEC, 0.0f),
                EndpointRule(false, 0.0f, 15.0f),
            )
        }
    }

    private var job: Job? = null
    @Volatile var running = false; private set

    /** Starts loading the model and listening (off the caller's thread). If the model or the microphone cannot be opened, [onFail] is called and the caller falls back to Android's recogniser. */
    fun start(profile: LocalModel.Profile) {
        if (job?.isActive == true) return
        running = true
        job = scope.launch(Dispatchers.IO) {
            val rec = try { OnlineRecognizer(config = config(profile)) } catch (t: Throwable) { Log.w(TAG, "model failed: ${t.message}"); running = false; onFail(); return@launch }
            val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val ar = try { AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(minBuf, 16000)) } catch (t: Throwable) { null }
            if (ar == null || ar.state != AudioRecord.STATE_INITIALIZED) { running = false; runCatching { ar?.release() }; runCatching { rec.release() }; onFail(); return@launch }
            val fx = MicFx.attach(ar.audioSessionId)   // kept until the recording ends (a dropped effect object is garbage collected and switches off)
            val cleaner = MicCleaner()
            val stream = rec.createStream()
            val buf = ShortArray(800)   // 50 ms
            var last = ""
            try {
                ar.startRecording()
                while (isActive) {
                    val n = ar.read(buf, 0, buf.size)
                    if (n < 0) break
                    if (n == 0) continue
                    if (muted()) { last = ""; rec.reset(stream); continue }   // drop Vani's own voice
                    cleaner.process(buf, n)
                    val f = FloatArray(n)
                    var sum = 0.0
                    for (i in 0 until n) { val v = buf[i] / 32768f; f[i] = v; sum += v * v }
                    onLevel(Math.sqrt(sum / n).toFloat().times(5f).coerceIn(0f, 1f))
                    stream.acceptWaveform(f, RATE)
                    while (rec.isReady(stream)) rec.decode(stream)
                    val t = rec.getResult(stream).text.trim()
                    if (t.isNotEmpty() && t != last) { last = t; onPartial(t) }
                    if (rec.isEndpoint(stream)) {
                        if (last.isNotEmpty()) onEnd(last)
                        last = ""
                        rec.reset(stream)   // same stream, same microphone: no restart, nothing lost
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "ear stopped: ${t.message}")
            } finally {
                running = false
                runCatching { ar.stop() }; runCatching { ar.release() }; fx.release()
                runCatching { stream.release() }; runCatching { rec.release() }
            }
        }
    }

    fun stop() { job?.cancel(); job = null; running = false }
}
