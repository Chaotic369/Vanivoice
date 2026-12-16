package com.vani.app.assistant

import android.os.SystemClock
import android.util.Log

/** Times each transcribed word against the actions it triggers (Transcribe mode). Read with `adb logcat -s VaniTiming` or in the chat. */
object WordTimer {
    @Volatile private var words = emptyList<String>()
    @Volatile private var lastWordAt = 0L
    @Volatile var sink: ((String) -> Unit)? = null

    private fun log(line: String) { Log.i("VaniTiming", line); sink?.invoke("⏱ $line") }

    /** [text] is the whole partial transcript; only words that are new or changed are logged. */
    @Synchronized fun heard(text: String) {
        val now = SystemClock.elapsedRealtime()
        val next = text.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        next.forEachIndexed { i, w ->
            if (words.getOrNull(i) != w) {
                log("word \"$w\" +${if (lastWordAt == 0L) 0L else now - lastWordAt} ms")
                lastWordAt = now
            }
        }
        words = next
    }

    fun action(stage: String, what: String) {
        if (lastWordAt != 0L) log("$stage $what: ${SystemClock.elapsedRealtime() - lastWordAt} ms after last word")
    }

    @Synchronized fun segmentEnd() { words = emptyList(); log("final text") }

    @Synchronized fun reset() { words = emptyList(); lastWordAt = 0L; sink = null }
}
