package com.vani.app.executor

import android.app.ActivityManager
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import android.util.Base64
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import com.vani.app.VaniApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * Instant, zero-animation timer / stopwatch + fullscreen blackout controller.
 * Caches the loaded blackout WebView in memory so re-entering blackout takes ~1 frame.
 */
object BlackoutOverlay {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var prefsJob: Job? = null

    private var web: WebView? = null
    private var lp: WindowManager.LayoutParams? = null
    private var cachedWeb: WebView? = null
    private var cachedSvc: VaniAccessibilityService? = null
    private var cachedReady = false
    private var ready = false
    private val queue = ArrayList<String>()

    private val SCREEN_TOOLS = setOf(
        "launch_app", "open_url", "open_settings", "window_manage",
        "tap_element", "tap_coordinates", "double_tap", "long_press",
        "type_text", "press_key", "scroll", "swipe", "global_action",
        "read_screen", "web_search", "whatsapp_message", "telegram_message",
        "gmail_send", "call", "run_skill", "type_password"
    )

    @Volatile var active = false
        private set
    @Volatile var black = false
        private set
    @Volatile var preferOrb = false
        private set
    @Volatile var soloTimer = false
        private set
    @Volatile var hideHud = false
        private set
    @Volatile var hideOrb = false
        private set
    @Volatile var hideCaption = false
        private set
    @Volatile var hideNotes = false
        private set
    @Volatile var hideTaskTitle = true
        private set
    @Volatile var hideTaskDate = true
        private set
    @Volatile var hideStats = false
        private set
    @Volatile var hideBattery = false
        private set
    @Volatile var hideStorage = false
        private set
    @Volatile var hideRam = false
        private set
    @Volatile var hideScreenTime = false
        private set
    @Volatile var hideMusic = false
        private set
    @Volatile var hideTimer = false
        private set
    val view: View? get() = web

    private fun resetBlackoutLayers() {
        soloTimer = false
        hideHud = false
        hideOrb = false
        hideCaption = false
        hideNotes = false
        hideTaskTitle = true
        hideTaskDate = true
        hideStats = false
        hideBattery = false
        hideStorage = false
        hideRam = false
        hideScreenTime = false
        hideMusic = false
        hideTimer = false
    }

    private fun parseLayerKeys(raw: String): LinkedHashSet<String> {
        val out = LinkedHashSet<String>()
        raw.lowercase(Locale.US).split(Regex("[,;|]+")).map { it.trim() }.filter { it.isNotEmpty() }.forEach { tok ->
            when (tok.replace(' ', '_').replace('-', '_')) {
                "hud", "clock" -> out.add("hud")
                "orb", "ai_orb", "vani_orb" -> out.add("orb")
                "caption", "captions", "transcript", "subtitles" -> out.add("caption")
                "notes", "note", "tasks", "task", "todo", "todos", "checklist", "tasks_view" -> out.add("notes")
                "task_title", "task_name", "task_list_name", "list_name", "list_title" -> out.add("task_title")
                "task_date", "list_date", "tasks_date" -> out.add("task_date")
                "task_header", "tasks_header", "tasks_only" -> { out.add("task_title"); out.add("task_date") }
                "stats", "device_info", "device_stats", "system_info", "system_stats", "info" -> out.add("stats")
                "battery" -> out.add("battery")
                "storage" -> out.add("storage")
                "ram", "memory" -> out.add("ram")
                "screentime", "screen_time" -> out.add("screentime")
                "music", "media", "player", "song", "music_card" -> out.add("music")
                "timer", "stopwatch", "countdown" -> out.add("timer")
            }
        }
        return out
    }

    private fun applyLayerVisibility(key: String, visible: Boolean) {
        when (key) {
            "hud" -> hideHud = !visible
            "orb" -> { hideOrb = !visible; preferOrb = visible }
            "caption" -> hideCaption = !visible
            "notes" -> hideNotes = !visible
            "task_title" -> { hideTaskTitle = !visible; if (visible) hideNotes = false }
            "task_date" -> { hideTaskDate = !visible; if (visible) hideNotes = false }
            "stats" -> {
                hideStats = !visible
                if (visible) {
                    hideBattery = false; hideStorage = false; hideRam = false; hideScreenTime = false
                }
            }
            "battery" -> { hideBattery = !visible; if (visible) hideStats = false }
            "storage" -> { hideStorage = !visible; if (visible) hideStats = false }
            "ram" -> { hideRam = !visible; if (visible) hideStats = false }
            "screentime" -> { hideScreenTime = !visible; if (visible) hideStats = false }
            "music" -> hideMusic = !visible
            "timer" -> hideTimer = !visible
        }
    }

    private fun layerLabel(key: String): String = when (key) {
        "hud" -> "clock"
        "orb" -> "orb"
        "caption" -> "captions"
        "notes" -> "tasks"
        "task_title" -> "task list name"
        "task_date" -> "task date"
        "stats" -> "device info"
        "battery" -> "battery"
        "storage" -> "storage"
        "ram" -> "RAM"
        "screentime" -> "screen time"
        "music" -> "music"
        "timer" -> "timer"
        else -> key
    }

    private fun appendLayersScript(sb: StringBuilder) {
        sb.append("setLayer('hud',").append(!hideHud).append(");")
        sb.append("setLayer('orb',").append(!hideOrb).append(");")
        sb.append("setLayer('caption',").append(!hideCaption).append(");")
        sb.append("setLayer('notes',").append(!hideNotes).append(");")
        sb.append("setLayer('task-title',").append(!hideTaskTitle).append(");")
        sb.append("setLayer('task-date',").append(!hideTaskDate).append(");")
        sb.append("setLayer('stats',").append(!hideStats).append(");")
        sb.append("setLayer('battery',").append(!hideBattery).append(");")
        sb.append("setLayer('storage',").append(!hideStorage).append(");")
        sb.append("setLayer('ram',").append(!hideRam).append(");")
        sb.append("setLayer('screentime',").append(!hideScreenTime).append(");")
        sb.append("setLayer('music',").append(!hideMusic).append(");")
        sb.append("setLayer('timer',").append(!hideTimer).append(");")
        sb.append("setSolo(").append(soloTimer).append(");")
    }

    private fun pushAllLayersToWeb() {
        if (!black) return
        val sb = StringBuilder()
        appendLayersScript(sb)
        runWeb(sb.toString())
    }

    @Volatile private var lastMode = OverlayManager.ORB_IDLE
    private var lastPing = 0L
    private var lastLvlSent = 0L
    private var lastLvlVal = -1f

    @Volatile var hasTimer = false
        private set
    @Volatile var timerType = "timer"
        private set
    @Volatile var timerLenMs = 0L
        private set
    @Volatile var timerFromMs = 0L
        private set
    @Volatile var timerPausedAtMs = 0L
        private set
    @Volatile var timerLabel = ""
        private set
    @Volatile var timerDone = false
        private set

    private var lastPushedClock = ""
    private var lastPushedLabel = ""
    private var lastPushedPaused = false
    private var lastPushedDone = false

    private var tickerRunning = false
    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!hasTimer) { tickerRunning = false; return }
            val now = System.currentTimeMillis()
            val elapsed = (if (timerPausedAtMs > 0L) timerPausedAtMs else now) - timerFromMs
            val displayMs = if (timerType == "sw") elapsed.coerceAtLeast(0L) else (timerLenMs - elapsed + 999L).coerceAtLeast(0L)
            if (timerType != "sw" && !timerDone && elapsed >= timerLenMs) {
                timerDone = true
                playBeep()
                main.postDelayed({
                    if (hasTimer && timerDone) {
                        if (black) clearTimerOnly() else close()
                    }
                }, 2500L)
            }
            if (!black) {
                val clock = if (timerDone) "Done" else formatMs(displayMs)
                val paused = timerPausedAtMs > 0L
                val prog = if (timerDone) 1f else if (timerType == "sw") ((elapsed % 60_000L).toFloat() / 60_000f) else (elapsed.toFloat() / timerLenMs.coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
                svc()?.let { s -> VaniApp.get(s).overlay.updateTimerProgress(prog) }
                if (clock != lastPushedClock || timerLabel != lastPushedLabel || paused != lastPushedPaused || timerDone != lastPushedDone) {
                    lastPushedClock = clock; lastPushedLabel = timerLabel; lastPushedPaused = paused; lastPushedDone = timerDone
                    svc()?.let { s ->
                        VaniApp.get(s).overlay.updateMainTimer(
                            visible = true, label = timerLabel, clock = clock, paused = paused, done = timerDone
                        )
                    }
                }
            }
            main.postDelayed(this, if (timerPausedAtMs > 0L && !timerDone) 1000L else 500L)
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    /** Whole seconds left on a countdown (rounded up, like the clock shows). */
    private fun remainingSec(): Long {
        val now = if (timerPausedAtMs > 0L) timerPausedAtMs else System.currentTimeMillis()
        return ((timerLenMs - (now - timerFromMs) + 999L) / 1000L).coerceAtLeast(0L)
    }

    /** Shows a changed timer at once instead of on the next 500 ms tick. */
    private fun refreshTimerNow() {
        lastPushedClock = ""
        startTicker()
        main.removeCallbacks(tickRunnable); main.post(tickRunnable)
        if (black) pushTimerToWeb()
    }

    private fun startTicker() {
        lastPushedClock = ""
        if (tickerRunning) return
        tickerRunning = true
        main.post(tickRunnable)
    }

    private fun formatMs(ms: Long): String {
        val s = (ms / 1000L).coerceAtLeast(0L)
        val h = s / 3600L
        val m = (s % 3600L) / 60L
        val sec = s % 60L
        return if (h > 0L) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    private fun playBeep() {
        runCatching {
            android.media.ToneGenerator(android.media.AudioManager.STREAM_ALARM, 100).also { g ->
                g.startTone(android.media.ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD, 2000)
                main.postDelayed({ g.release() }, 2500)
            }
        }
    }

    private fun svc() = VaniAccessibilityService.instance
    private fun wm() = svc()?.getSystemService(WindowManager::class.java)
    private fun update() { val v = web ?: return; val p = lp ?: return; runCatching { wm()?.updateViewLayout(v, p) } }

    private fun isScreenAction(text: String): Boolean {
        val body = text.removePrefix("▶").removePrefix(">").trim()
        val tool = body.substringBefore(' ').substringBefore(':').lowercase(Locale.US)
        return tool in SCREEN_TOOLS
    }

    fun command(op: String, seconds: String, label: String): String {
        val s = svc() ?: throw StepFailure("FAILED: the accessibility service is off.")
        val cleanLabel = label.trim().take(40)
        return when (op.trim().lowercase(Locale.US)) {
            "timer" -> {
                val sec = seconds.toDoubleOrNull()?.toLong()?.takeIf { it > 0 }
                    ?: throw StepFailure("FAILED: say how long the timer is.")
                hasTimer = true; active = true; preferOrb = false; hideTimer = false
                timerType = "timer"; timerLenMs = sec * 1000L; timerFromMs = System.currentTimeMillis()
                timerPausedAtMs = 0L; timerLabel = cleanLabel; timerDone = false
                VaniApp.get(s).overlay.setOverlayFace(false)
                if (!black) VaniApp.get(s).overlay.ensureMainOverlayForTimer { close() }
                startTicker()
                if (black) { runWeb("setLayer('timer',true)"); pushTimerToWeb() }
                "Timer set for ${sec}s"
            }
            "add_time", "add", "extend" -> {
                val sec = seconds.toDoubleOrNull()?.toLong()?.takeIf { it > 0 }
                    ?: throw StepFailure("FAILED: say how much time to add.")
                if (!hasTimer || timerType != "timer") throw StepFailure("FAILED: no active countdown timer to add time to.")
                if (timerDone) {   // it just rang: the added time starts now
                    timerFromMs = System.currentTimeMillis(); timerPausedAtMs = 0L; timerLenMs = sec * 1000L; timerDone = false
                } else timerLenMs += sec * 1000L
                refreshTimerNow()
                "Added ${com.vani.app.assistant.TimerWords.say(sec)}. ${com.vani.app.assistant.TimerWords.say(remainingSec())} left"
            }
            "subtract_time", "subtract", "reduce" -> {
                val sec = seconds.toDoubleOrNull()?.toLong()?.takeIf { it > 0 }
                    ?: throw StepFailure("FAILED: say how much time to subtract.")
                if (!hasTimer || timerType != "timer") throw StepFailure("FAILED: no active countdown timer to adjust.")
                if (timerDone) throw StepFailure("FAILED: the timer has already finished.")
                val left = remainingSec()
                val now = if (timerPausedAtMs > 0L) timerPausedAtMs else System.currentTimeMillis()
                val elapsed = (now - timerFromMs).coerceAtLeast(0L)
                val tooMuch = sec >= left
                timerLenMs = if (tooMuch) elapsed + 1000L else timerLenMs - sec * 1000L
                refreshTimerNow()
                if (tooMuch) "That is more than the ${com.vani.app.assistant.TimerWords.say(left)} left, so the timer ends in 1 second"
                else "Took ${com.vani.app.assistant.TimerWords.say(sec)} off. ${com.vani.app.assistant.TimerWords.say(remainingSec())} left"
            }
            "stopwatch" -> {
                hasTimer = true; active = true; preferOrb = false; hideTimer = false
                timerType = "sw"; timerLenMs = 0L; timerFromMs = System.currentTimeMillis()
                timerPausedAtMs = 0L; timerLabel = cleanLabel; timerDone = false
                VaniApp.get(s).overlay.setOverlayFace(false)
                if (!black) VaniApp.get(s).overlay.ensureMainOverlayForTimer { close() }
                startTicker()
                if (black) { runWeb("setLayer('timer',true)"); pushTimerToWeb() }
                "Stopwatch started"
            }
            "show_orb", "orb" -> {
                preferOrb = true; hideOrb = false; soloTimer = false
                VaniApp.get(s).overlay.setOverlayFace(true)
                if (black) runWeb("setSolo(false);setLayer('orb',true)")
                "Showing orb"
            }
            "hide_orb", "remove_orb" -> {
                preferOrb = false; hideOrb = true
                VaniApp.get(s).overlay.setOverlayFace(false)
                if (black) runWeb("setLayer('orb',false)")
                "Removed orb"
            }
            "show_timer", "timer_view" -> {
                preferOrb = false; hideTimer = false
                VaniApp.get(s).overlay.setOverlayFace(false)
                if (hasTimer && !black) VaniApp.get(s).overlay.ensureMainOverlayForTimer { close() }
                if (black) runWeb("setLayer('timer',true)")
                if (hasTimer) "Showing timer" else "No active timer"
            }
            "hide_timer", "remove_timer" -> {
                hideTimer = true; soloTimer = false
                if (black) runWeb("setSolo(false);setLayer('timer',false)")
                "Removed timer from screen"
            }
            "solo_timer", "timer_solo" -> {
                if (!hasTimer) throw StepFailure("FAILED: no active timer to solo.")
                soloTimer = true; preferOrb = false; hideTimer = false
                active = true
                runOnMain { if (!black) setBlack(true) else runWeb("setLayer('timer',true);setSolo(true)") }
                "Timer solo mode on"
            }
            "hide_all", "blank", "clear_screen" -> {
                soloTimer = false; hideHud = true; hideOrb = true; hideCaption = true
                hideNotes = true; hideStats = true; hideMusic = true; hideTimer = true
                if (black) runWeb("setLayer('none',false)")
                "Hidden everything on blackout screen"
            }
            "show_all", "unsolo" -> {
                resetBlackoutLayers()
                if (black) runWeb("setLayer('all',true)")
                "Showing everything on blackout screen"
            }
            "keep_only", "only_show", "show_only" -> {
                val keys = parseLayerKeys(label)
                if (keys.isEmpty()) throw StepFailure("FAILED: say which blackout items to keep.")
                soloTimer = false
                hideHud = true; hideOrb = true; hideCaption = true
                hideNotes = true; hideStats = true; hideMusic = true; hideTimer = true
                val statSubs = setOf("battery", "storage", "ram", "screentime")
                if (keys.any { it in statSubs } && "stats" !in keys) {
                    hideStats = false
                    hideBattery = "battery" !in keys
                    hideStorage = "storage" !in keys
                    hideRam = "ram" !in keys
                    hideScreenTime = "screentime" !in keys
                }
                keys.forEach { applyLayerVisibility(it, true) }
                if ("orb" in keys) VaniApp.get(s).overlay.setOverlayFace(true)
                pushAllLayersToWeb()
                "Keeping only ${keys.joinToString(", ") { layerLabel(it) }}"
            }
            "hide_items", "remove_items" -> {
                val keys = parseLayerKeys(label)
                if (keys.isEmpty()) throw StepFailure("FAILED: say which blackout items to remove.")
                keys.forEach { applyLayerVisibility(it, false) }
                if ("orb" in keys) VaniApp.get(s).overlay.setOverlayFace(false)
                pushAllLayersToWeb()
                "Removed ${keys.joinToString(", ") { layerLabel(it) }}"
            }
            "show_items", "restore_items" -> {
                val keys = parseLayerKeys(label)
                if (keys.isEmpty()) throw StepFailure("FAILED: say which blackout items to show.")
                soloTimer = false
                keys.forEach { applyLayerVisibility(it, true) }
                if ("orb" in keys) VaniApp.get(s).overlay.setOverlayFace(true)
                pushAllLayersToWeb()
                "Showing ${keys.joinToString(", ") { layerLabel(it) }}"
            }
            "hide_notes", "remove_notes", "hide_tasks", "remove_tasks" -> {
                hideNotes = true
                if (black) runWeb("setLayer('notes',false)")
                "Removed tasks from blackout"
            }
            "show_notes", "show_tasks" -> {
                hideNotes = false; soloTimer = false
                if (black) runWeb("setSolo(false);setLayer('notes',true)")
                "Showing tasks"
            }
            "hide_task_title", "remove_task_title", "hide_task_name", "remove_task_name" -> {
                hideTaskTitle = true
                if (black) runWeb("setLayer('task-title',false)")
                "Hidden task list name"
            }
            "show_task_title", "show_task_name" -> {
                hideTaskTitle = false; hideNotes = false; soloTimer = false
                pushAllLayersToWeb()
                "Showing task list name"
            }
            "hide_task_date", "remove_task_date" -> {
                hideTaskDate = true
                if (black) runWeb("setLayer('task-date',false)")
                "Hidden task date"
            }
            "show_task_date" -> {
                hideTaskDate = false; hideNotes = false; soloTimer = false
                pushAllLayersToWeb()
                "Showing task date"
            }
            "hide_task_header", "remove_task_header", "tasks_only" -> {
                hideTaskTitle = true; hideTaskDate = true
                pushAllLayersToWeb()
                "Hidden task list name and date"
            }
            "show_task_header" -> {
                hideTaskTitle = false; hideTaskDate = false; hideNotes = false; soloTimer = false
                pushAllLayersToWeb()
                "Showing task list name and date"
            }
            "hide_stats", "remove_stats", "hide_device_info", "remove_device_info" -> {
                hideStats = true
                if (black) runWeb("setLayer('stats',false)")
                "Removed device info from blackout"
            }
            "show_stats", "show_device_info" -> {
                hideStats = false; hideBattery = false; hideStorage = false; hideRam = false; hideScreenTime = false; soloTimer = false
                pushAllLayersToWeb()
                "Showing device info"
            }
            "hide_battery", "remove_battery" -> {
                hideBattery = true
                if (black) runWeb("setLayer('battery',false)")
                "Hidden battery"
            }
            "show_battery" -> {
                hideBattery = false; hideStats = false; soloTimer = false
                pushAllLayersToWeb()
                "Showing battery"
            }
            "hide_storage", "remove_storage" -> {
                hideStorage = true
                if (black) runWeb("setLayer('storage',false)")
                "Hidden storage"
            }
            "show_storage" -> {
                hideStorage = false; hideStats = false; soloTimer = false
                pushAllLayersToWeb()
                "Showing storage"
            }
            "hide_ram", "remove_ram" -> {
                hideRam = true
                if (black) runWeb("setLayer('ram',false)")
                "Hidden RAM"
            }
            "show_ram" -> {
                hideRam = false; hideStats = false; soloTimer = false
                pushAllLayersToWeb()
                "Showing RAM"
            }
            "hide_screentime", "hide_screen_time", "remove_screentime", "remove_screen_time" -> {
                hideScreenTime = true
                if (black) runWeb("setLayer('screentime',false)")
                "Hidden screen time"
            }
            "show_screentime", "show_screen_time" -> {
                hideScreenTime = false; hideStats = false; soloTimer = false
                pushAllLayersToWeb()
                "Showing screen time"
            }
            "hide_caption", "remove_caption" -> {
                hideCaption = true
                if (black) runWeb("setLayer('caption',false)")
                "Removed captions from blackout"
            }
            "show_caption" -> {
                hideCaption = false; soloTimer = false
                if (black) runWeb("setSolo(false);setLayer('caption',true)")
                "Showing captions"
            }
            "hide_music", "remove_music" -> {
                hideMusic = true
                if (black) runWeb("setLayer('music',false)")
                "Removed music card from blackout"
            }
            "show_music" -> {
                hideMusic = false; soloTimer = false
                if (black) runWeb("setSolo(false);setLayer('music',true)")
                "Showing music card"
            }
            "hide_hud", "remove_hud", "hide_clock", "remove_clock" -> {
                hideHud = true
                if (black) runWeb("setLayer('hud',false)")
                "Removed clock from blackout"
            }
            "show_hud", "show_clock" -> {
                hideHud = false; soloTimer = false
                if (black) runWeb("setSolo(false);setLayer('hud',true)")
                "Showing clock"
            }
            "blackout_white", "white_mode" -> {
                scope.launch {
                    val repo = VaniApp.get(s).settings
                    val cur = runCatching { JSONObject(repo.prefsNow().widgets.ifBlank { "{}" }) }.getOrDefault(JSONObject())
                    cur.put("bdark", false)
                    repo.setWidgets(cur.toString())
                }
                if (black) runWeb("setTheme(false)")
                "Blackout mode set to white"
            }
            "blackout_black", "dark_mode" -> {
                scope.launch {
                    val repo = VaniApp.get(s).settings
                    val cur = runCatching { JSONObject(repo.prefsNow().widgets.ifBlank { "{}" }) }.getOrDefault(JSONObject())
                    cur.put("bdark", true)
                    repo.setWidgets(cur.toString())
                }
                if (black) runWeb("setTheme(true)")
                "Blackout mode set to black"
            }
            "pause" -> {
                if (!hasTimer) throw StepFailure("FAILED: no Vani timer is running.")
                togglePause()
                if (timerPausedAtMs > 0L) "Timer paused" else "Timer resumed"
            }
            "resume" -> {
                if (!hasTimer) throw StepFailure("FAILED: no Vani timer is running.")
                if (timerPausedAtMs > 0L) togglePause()
                "Timer resumed"
            }
            "restart" -> {
                if (!hasTimer) throw StepFailure("FAILED: no Vani timer is running.")
                restartTimer()
                "Timer restarted"
            }
            "label" -> {
                if (!hasTimer) throw StepFailure("FAILED: no Vani timer is running.")
                timerLabel = cleanLabel
                lastPushedClock = ""
                if (black) runWeb("label(${JSONObject.quote(timerLabel)})")
                "Label set"
            }
            "blackout", "black", "black_mode" -> {
                active = true
                runOnMain { setBlack(true) }
                "Blackout mode on"
            }
            "blackout_off", "black_off", "normal" -> {
                if (!black) return "Blackout mode is already off"
                runOnMain { setBlack(false) }
                "Blackout mode off"
            }
            "cancel", "stop" -> {
                if (black && hasTimer) { clearTimerOnly(); "Timer stopped" }
                else { close(); "Timer stopped" }
            }
            else -> throw StepFailure("FAILED: unknown timer command '$op'.")
        }
    }

    private fun clearTimerOnly() {
        hasTimer = false; timerDone = false; timerPausedAtMs = 0L; lastPushedClock = ""
        runOnMain {
            main.removeCallbacks(tickRunnable); tickerRunning = false
            svc()?.let { VaniApp.get(it).overlay.updateMainTimer(false, "", "", false, false) }
            if (black) runWeb("clearTimer()")
        }
    }

    fun togglePause() {
        if (!hasTimer) return
        val now = System.currentTimeMillis()
        if (timerPausedAtMs > 0L) { timerFromMs += (now - timerPausedAtMs); timerPausedAtMs = 0L }
        else timerPausedAtMs = now
        lastPushedClock = ""
        if (black) pushTimerToWeb()
    }

    fun restartTimer() {
        if (!hasTimer) return
        val now = System.currentTimeMillis()
        timerFromMs = now; timerDone = false
        if (timerPausedAtMs > 0L) timerPausedAtMs = now
        lastPushedClock = ""
        if (black) pushTimerToWeb()
    }

    fun enterBlackoutFromMain() {
        if (!active) active = true
        runOnMain { setBlack(true) }
    }

    fun cancel(): Boolean { if (!active && !hasTimer) return false; close(); return true }

    /** A panel replaces the orb; the other widgets fade while it is up. */
    fun panelMode(on: Boolean, dimOthers: Boolean) {
        if (!active || !black) return
        val o = if (on && dimOthers) "0.12" else ""
        val hide = if (on) "hidden" else ""
        runWeb("(function(){var t=document.getElementById('orbTile');if(t)t.style.visibility='$hide';" +
            "['hud','tdcard','syscard','mini','tdial'].forEach(function(i){var e=document.getElementById(i);if(e)e.style.opacity='$o'})})()")
    }

    fun level(l: Float) {
        if (!active || !black) return
        val clamped = l.coerceIn(0f, 1f)
        val n = System.currentTimeMillis()
        if (n - lastLvlSent >= 55L) {
            val quiet = clamped < 0.015f
            if (!(quiet && lastLvlVal == 0f)) {
                lastLvlSent = n
                lastLvlVal = if (quiet) 0f else clamped
                runWeb("orbLvl(${"%.3f".format(Locale.US, lastLvlVal)})")
            }
        }
        if (clamped >= 0.08f && n - lastPing >= 300L && (!hasTimer || preferOrb)) {
            lastPing = n
            runWeb("aiPing()")
        }
    }

    fun speaking(on: Boolean) {
        if (!active || !black) return
        if (hasTimer && !preferOrb) runWeb("speak($on)")
        else runWeb("aiOn($on);speak($on)")
    }

    fun mode(m: Int) {
        lastMode = m
        if (!active || !black) return
        runWeb("orbMode($m)")
        if (!hasTimer || preferOrb) {
            if (m == OverlayManager.ORB_WORKING) runWeb("aiOn(true)")
            else if (m == OverlayManager.ORB_IDLE) runWeb("aiOn(false)")
        }
    }

    fun refreshTodos() {
        val s = svc() ?: return
        if (!active || !black) return
        val raw = com.vani.app.assistant.TodoStore.todayJson(s)
        runWeb("syncTodos(${JSONObject.quote(raw)})")
    }

    fun ai(text: String) {
        if (!active || !black) return
        if (text.startsWith("▶") || text.startsWith("> ")) {
            if (isScreenAction(text)) {
                runWeb("aiOff()")
                runOnMain { setBlack(false) }
            }
            return
        }
        val ms = when {
            text.isBlank() -> 0
            text.startsWith("Vani:") -> maxOf(2200, text.length * 55)
            text.startsWith("You:") -> 2600
            else -> return
        }
        val who = when {
            text.startsWith("You:") -> "YOU"
            text.startsWith("Vani:") -> "VANI"
            else -> ""
        }
        val body = when {
            text.startsWith("You:") -> text.substring(4).trim()
            text.startsWith("Vani:") -> text.substring(5).trim()
            else -> text.trim()
        }
        runWeb("aiText($ms,${JSONObject.quote(who)},${JSONObject.quote(body)})")
    }

    fun close() {
        active = false; hasTimer = false; timerDone = false; timerPausedAtMs = 0L; lastPushedClock = ""
        resetBlackoutLayers()
        runOnMain {
            main.removeCallbacks(tickRunnable); tickerRunning = false
            val s = svc()
            s?.let {
                val ov = VaniApp.get(it).overlay
                ov.updateMainTimer(false, "", "", false, false)
                if (black) { black = false; ov.blackoutChanged(false) }
            } ?: run { black = false }
            detachWebNow(destroy = (s == null))
        }
    }

    private fun detachWebNow(destroy: Boolean) {
        prefsJob?.cancel(); prefsJob = null
        queue.clear()
        val v = web
        if (v != null) {
            runCatching { v.evaluateJavascript("black(false)", null) }
            runCatching { wm()?.removeView(v) }
            runCatching { v.onPause() }
        }
        web = null; lp = null; ready = false
        if (destroy) {
            cachedWeb?.let { cv -> runCatching { cv.destroy() } }
            cachedWeb = null; cachedSvc = null; cachedReady = false
        }
    }

    private fun pushTimerToWeb() {
        if (!hasTimer) { runWeb("clearTimer()"); return }
        runWeb("syncTimer(${JSONObject.quote(timerType)},$timerLenMs,$timerFromMs,$timerPausedAtMs,${JSONObject.quote(timerLabel)},$timerDone)")
    }

    private fun runWeb(js: String) = runOnMain {
        if (!active || !black) return@runOnMain
        ensureBlackoutWeb()
        if (ready) web?.evaluateJavascript(js, null) else queue.add(js)
    }

    private fun startLivePrefsSync(s: Context) {
        prefsJob?.cancel()
        prefsJob = scope.launch {
            var lastAcc = ""
            var lastWdg = ""
            VaniApp.get(s).settings.prefs.collect { p ->
                if (!black || !ready) return@collect
                if (p.accent != lastAcc) { lastAcc = p.accent; web?.evaluateJavascript("accent(${JSONObject.quote(p.accent)})", null) }
                if (p.widgets != lastWdg) { lastWdg = p.widgets; web?.evaluateJavascript("wstyle(${JSONObject.quote(p.widgets)})", null) }
            }
        }
    }

    private fun makeParams(): WindowManager.LayoutParams = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START; x = 0; y = 0
        if (android.os.Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    private fun initialDimColor(s: Context): Int {
        val o = runCatching { JSONObject(VaniApp.get(s).latestPrefs.widgets) }.getOrNull()
        val dim = (o?.optInt("dim", 100) ?: 100).coerceIn(40, 100)
        val dark = o?.optBoolean("bdark", false) ?: false
        val a = dim * 255 / 100
        return if (dark) Color.argb(a, 0, 0, 0) else Color.argb(a, 0xF5, 0xF6, 0xF8)
    }

    private fun readBatteryJson(c: Context): String {
        val bm = c.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val intent = runCatching { c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val pct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
            ?: run {
                val lv = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val sc = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                if (lv >= 0 && sc > 0) (lv * 100) / sc else -1
            }
        val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        return JSONObject().put("pct", pct).put("charging", charging).toString()
    }

    @Volatile private var cachedBlkScreenMs: Long = -1L
    @Volatile private var cachedBlkScreenAt: Long = 0L
    @Volatile private var cachedBlkStats: String = ""
    @Volatile private var cachedBlkStatsAt: Long = 0L

    private fun screenTimeTodayMs(c: Context): Long {
        val nowCheck = System.currentTimeMillis()
        if (cachedBlkScreenAt > 0L && nowCheck - cachedBlkScreenAt < 30_000L) return cachedBlkScreenMs
        val appOps = c.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return -1L
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), c.packageName)
        } else {
            @Suppress("DEPRECATION")
            appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, android.os.Process.myUid(), c.packageName)
        }
        if (mode != AppOpsManager.MODE_ALLOWED) {
            cachedBlkScreenMs = -1L; cachedBlkScreenAt = nowCheck
            return -1L
        }
        val usm = c.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return -1L
        val start = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val now = System.currentTimeMillis()
        var total = 0L
        runCatching {
            val events = usm.queryEvents(start, now)
            val ev = UsageEvents.Event()
            var curPkg: String? = null
            var curStart = -1L
            while (events.hasNextEvent()) {
                events.getNextEvent(ev)
                when (ev.eventType) {
                    1 -> {
                        if (curStart > 0L) total += (ev.timeStamp - curStart).coerceIn(0L, 4 * 3_600_000L)
                        curPkg = ev.packageName
                        curStart = ev.timeStamp
                    }
                    2, 23 -> {
                        if (curStart > 0L && ev.packageName == curPkg) {
                            total += (ev.timeStamp - curStart).coerceIn(0L, 4 * 3_600_000L)
                            curStart = -1L; curPkg = null
                        }
                    }
                    16, 17 -> {
                        if (curStart > 0L) {
                            total += (ev.timeStamp - curStart).coerceIn(0L, 4 * 3_600_000L)
                            curStart = -1L; curPkg = null
                        }
                    }
                }
            }
            val interactive = (c.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive == true
            if (curStart > 0L && interactive) total += (now - curStart).coerceIn(0L, 4 * 3_600_000L)
        }
        cachedBlkScreenMs = total; cachedBlkScreenAt = now
        return total
    }

    private fun readDeviceStatsJson(c: Context): String {
        val now = System.currentTimeMillis()
        if (cachedBlkStats.isNotEmpty() && now - cachedBlkStatsAt < 8_000L) return cachedBlkStats
        val bm = c.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val bi = runCatching { c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val batPct = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
            ?: run {
                val lv = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val sc = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
                if (lv >= 0 && sc > 0) (lv * 100) / sc else -1
            }
        val batStatus = bi?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val batCharging = batStatus == BatteryManager.BATTERY_STATUS_CHARGING || batStatus == BatteryManager.BATTERY_STATUS_FULL
        val batTempC = (bi?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0

        val am = c.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        val ramTotal = mi.totalMem
        val ramUsed = (ramTotal - mi.availMem).coerceAtLeast(0L)

        val st = runCatching { StatFs(Environment.getDataDirectory().path) }.getOrNull()
        val storTotal = st?.totalBytes ?: 0L
        val storUsed = (storTotal - (st?.availableBytes ?: 0L)).coerceAtLeast(0L)

        return JSONObject()
            .put("batPct", batPct)
            .put("batCharging", batCharging)
            .put("batTempC", batTempC)
            .put("ramUsed", ramUsed)
            .put("ramTotal", ramTotal)
            .put("storUsed", storUsed)
            .put("storTotal", storTotal)
            .put("screenTimeMs", screenTimeTodayMs(c))
            .toString().also { cachedBlkStats = it; cachedBlkStatsAt = now }
    }

    private fun buildSyncScript(s: Context): String {
        val prefs = VaniApp.get(s).latestPrefs
        val d = s.resources.displayMetrics.density
        val cx = (s.resources.displayMetrics.widthPixels / 2f / d) - 130f
        val cy = (s.resources.displayMetrics.heightPixels * 0.25f / d)
        val sb = StringBuilder()
        sb.append("accent(").append(JSONObject.quote(prefs.accent)).append(");")
        sb.append("wstyle(").append(JSONObject.quote(prefs.widgets)).append(");")
        if (hasTimer) {
            sb.append("syncTimer(").append(JSONObject.quote(timerType)).append(',').append(timerLenMs)
                .append(',').append(timerFromMs).append(',').append(timerPausedAtMs).append(',')
                .append(JSONObject.quote(timerLabel)).append(',').append(timerDone).append(");")
        } else {
            sb.append("clearTimer();")
        }
        appendLayersScript(sb)
        sb.append("syncStats(").append(JSONObject.quote(readDeviceStatsJson(s))).append(");")
        sb.append("syncTodos(").append(JSONObject.quote(com.vani.app.assistant.TodoStore.todayJson(s))).append(");")
        sb.append("black(true,").append(cx).append(',').append(cy).append(");")
        sb.append("orbMode(").append(lastMode).append(");")
        if (lastMode == OverlayManager.ORB_SPEAKING) sb.append("speak(true);")
        return sb.toString()
    }

    private fun ensureBlackoutWeb() {
        if (web != null) return
        val s = svc() ?: return
        val p = makeParams()

        // Fast path: re-attach cached WebView in ~1 frame with zero HTML reload
        val reused = cachedWeb
        if (reused != null && cachedSvc === s && cachedReady) {
            runCatching { reused.onResume() }
            if (runCatching { wm()?.addView(reused, p) }.isSuccess) {
                web = reused; lp = p; ready = true
                reused.setBackgroundColor(0)
                reused.evaluateJavascript(buildSyncScript(s), null)
                queue.forEach { reused.evaluateJavascript(it, null) }; queue.clear()
                startLivePrefsSync(s)
                return
            }
            runCatching { reused.destroy() }
            cachedWeb = null; cachedSvc = null; cachedReady = false
        } else if (reused != null) {
            runCatching { reused.destroy() }
            cachedWeb = null; cachedSvc = null; cachedReady = false
        }

        // First open: paint exact dim color immediately on frame 0 while HTML finishes booting
        val v = WebView(s)
        v.settings.javaScriptEnabled = true
        v.setBackgroundColor(initialDimColor(s))
        v.addJavascriptInterface(Bridge(s.applicationContext), "N")
        v.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView, url: String) {
                cachedReady = true
                if (web !== view) return
                ready = true
                view.setBackgroundColor(0)
                view.evaluateJavascript(buildSyncScript(s), null)
                queue.forEach { view.evaluateJavascript(it, null) }; queue.clear()
                startLivePrefsSync(s)
            }
        }
        v.loadUrl("file:///android_asset/overlay/blackout.html")
        if (runCatching { wm()?.addView(v, p) }.isSuccess) {
            web = v; lp = p; cachedWeb = v; cachedSvc = s
        } else {
            v.destroy(); black = false
        }
    }

    private fun setBlack(on: Boolean) {
        if (on == black) return
        val s = svc() ?: return
        black = on
        VaniApp.get(s).overlay.blackoutChanged(on)
        if (on) {
            VaniApp.get(s).live.onBlackoutEntered()
            ensureBlackoutWeb()
        } else {
            resetBlackoutLayers()
            detachWebNow(destroy = false)
            if (hasTimer) {
                VaniApp.get(s).overlay.ensureMainOverlayForTimer { close() }
                startTicker()
            } else {
                active = false
            }
        }
    }

    private class Bridge(private val c: Context) {
        private var artKey = ""
        private var art = ""

        private fun appLabel(pkg: String): String = runCatching {
            c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(pkg, 0)).toString()
        }.getOrDefault(pkg.substringAfterLast('.').replaceFirstChar { it.uppercase() })

        private fun player(): MediaController? = runCatching {
            val l = c.getSystemService(MediaSessionManager::class.java).getActiveSessions(ComponentName(c, NotificationCleaner::class.java))
            val pl = l.filter { val st = it.playbackState?.state; st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING }
            pl.firstOrNull { !it.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank() } ?: pl.firstOrNull() ?: l.firstOrNull()
        }.getOrNull()

        @JavascriptInterface fun media(): String {
            val m = player()
            if (m == null) {
                val am = c.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                return if (am?.isMusicActive == true && lastMode != OverlayManager.ORB_SPEAKING) {
                    JSONObject().put("key", "active_audio").put("title", "Playing audio").put("artist", "")
                        .put("art", "").put("playing", true).put("pos", 0L).put("dur", 0L).toString()
                } else ""
            }
            val md = m.metadata
            val ps = m.playbackState
            val playing = ps?.state == PlaybackState.STATE_PLAYING || ps?.state == PlaybackState.STATE_BUFFERING
            val rawTitle = md?.getString(MediaMetadata.METADATA_KEY_TITLE)?.takeIf { it.isNotBlank() }
                ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE)?.takeIf { it.isNotBlank() } ?: ""
            if (rawTitle.isBlank() && !playing) return ""
            val pkg = m.packageName ?: ""
            val title = rawTitle.ifBlank { appLabel(pkg).ifBlank { "Now playing" } }
            val artist = md?.getString(MediaMetadata.METADATA_KEY_ARTIST)?.takeIf { it.isNotBlank() }
                ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)?.takeIf { it.isNotBlank() }
                ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)?.takeIf { it.isNotBlank() }
                ?: md?.getString(MediaMetadata.METADATA_KEY_AUTHOR)?.takeIf { it.isNotBlank() }
                ?: if (rawTitle.isBlank()) "" else appLabel(pkg)
            val dur = md?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
            var pos = (ps?.position ?: 0L).coerceAtLeast(0L)
            if (ps?.state == PlaybackState.STATE_PLAYING) pos += ((android.os.SystemClock.elapsedRealtime() - ps.lastPositionUpdateTime) * ps.playbackSpeed).toLong()
            if (dur > 0L) pos = pos.coerceIn(0L, dur)
            val key = "$pkg|$title|$artist"
            if (key != artKey) {
                artKey = key
                art = runCatching {
                    var b = md?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                        ?: md?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                        ?: md?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
                    if (b == null) {
                        val us = md?.getString(MediaMetadata.METADATA_KEY_ART_URI)
                            ?: md?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
                            ?: md?.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)
                        if (!us.isNullOrBlank() && (us.startsWith("content:") || us.startsWith("file:"))) {
                            b = c.contentResolver.openInputStream(android.net.Uri.parse(us))?.use { android.graphics.BitmapFactory.decodeStream(it) }
                        }
                    }
                    val bmp = b ?: return@runCatching ""
                    val side = minOf(bmp.width, bmp.height).coerceAtLeast(1)
                    val sq = if (bmp.width != bmp.height) Bitmap.createBitmap(bmp, (bmp.width - side) / 2, (bmp.height - side) / 2, side, side) else bmp
                    val target = minOf(side, 288)
                    val sb = if (side > target) Bitmap.createScaledBitmap(sq, target, target, true) else sq
                    val o = java.io.ByteArrayOutputStream()
                    try { sb.compress(Bitmap.CompressFormat.JPEG, 88, o) } finally {
                        if (sb !== sq && sb !== bmp) sb.recycle()
                        if (sq !== bmp) sq.recycle()
                    }
                    "data:image/jpeg;base64," + Base64.encodeToString(o.toByteArray(), Base64.NO_WRAP)
                }.getOrDefault("")
            }
            return JSONObject().put("key", key).put("title", title).put("artist", artist).put("art", art)
                .put("playing", playing).put("pos", pos).put("dur", dur).toString()
        }

        @JavascriptInterface fun ctl(cmd: String, ms: Double) {
            val m = player()
            if (m == null) {
                val am = c.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager ?: return
                val code = when (cmd) {
                    "prev" -> android.view.KeyEvent.KEYCODE_MEDIA_PREVIOUS
                    "next" -> android.view.KeyEvent.KEYCODE_MEDIA_NEXT
                    "seek" -> return
                    else -> android.view.KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE
                }
                am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_DOWN, code))
                am.dispatchMediaKeyEvent(android.view.KeyEvent(android.view.KeyEvent.ACTION_UP, code))
                return
            }
            val t = m.transportControls
            when (cmd) {
                "prev" -> t.skipToPrevious()
                "next" -> t.skipToNext()
                "seek" -> t.seekTo(ms.toLong())
                else -> if (m.playbackState?.state == PlaybackState.STATE_PLAYING) t.pause() else t.play()
            }
        }

        @JavascriptInterface fun syncState(fromMs: Double, pausedAtMs: Double, done: Boolean, label: String) {
            timerFromMs = fromMs.toLong(); timerPausedAtMs = pausedAtMs.toLong()
            timerDone = done; timerLabel = label.take(40)
        }

        @JavascriptInterface fun battery(): String = readBatteryJson(c)
        @JavascriptInterface fun deviceStats(): String = readDeviceStatsJson(c)
        @JavascriptInterface fun todos(): String = com.vani.app.assistant.TodoStore.todayJson(c)
        @JavascriptInterface fun toggleTodo(id: String): String {
            com.vani.app.assistant.TodoStore.toggleById(c, id)
            return com.vani.app.assistant.TodoStore.todayJson(c)
        }

        @JavascriptInterface fun blackout(on: Boolean) { runOnMain { if (!on && !black && web != null) detachWebNow(false) else setBlack(on) } }
        @JavascriptInterface fun nav(cmd: String) {
            runOnMain {
                val s = svc() ?: return@runOnMain
                val act = when (cmd) {
                    "back" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK
                    "home" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_HOME
                    "recents" -> android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_RECENTS
                    else -> return@runOnMain
                }
                setBlack(false)
                main.postDelayed({ runCatching { s.performGlobalAction(act) } }, 25L)
            }
        }
        @JavascriptInterface fun stop() { if (black && hasTimer) clearTimerOnly() else close() }
        @JavascriptInterface fun beep() { playBeep() }
        @JavascriptInterface fun move(dx: Double, dy: Double) {}
        @JavascriptInterface fun pos(x: Double, y: Double) {}
        @JavascriptInterface fun focus(on: Boolean) {
            runOnMain {
                val p = lp ?: return@runOnMain
                p.flags = if (on) p.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv() else p.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                update()
            }
        }
    }
}