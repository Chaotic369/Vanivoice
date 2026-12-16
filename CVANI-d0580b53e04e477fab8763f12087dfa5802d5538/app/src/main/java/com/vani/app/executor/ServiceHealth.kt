package com.vani.app.executor

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * F25: keep the accessibility service alive.
 *
 * Phones that restrict background apps or battery stop the accessibility service without telling anyone, which looks
 * like random failures. This class (pure Kotlin, no Android) does three jobs:
 *  - writes a small, persistent log of the service's life: first start, restart after the system killed it, stopped,
 *    switched off by the user, and "the window is unavailable" while the screen is on;
 *  - counts restarts in the last 24 hours;
 *  - turns that into a clear instruction (battery setting, autostart for the phone's maker) when there is a problem.
 *
 * It never decides anything about steps; it only records and explains. Every public call is safe to make from any thread.
 */
interface HealthStore { fun read(): String; fun write(text: String) }

class MemoryHealthStore(var text: String = "") : HealthStore {
    override fun read() = text
    override fun write(text: String) { this.text = text }
}

class ServiceHealth(private val store: HealthStore, private val clock: () -> Long = { System.currentTimeMillis() }) {

    enum class Kind { FIRST_START, ENABLED, RESTART, KILLED, STOPPED, USER_OFF, WINDOW }

    data class Event(val atMs: Long, val kind: Kind, val detail: String)

    data class Snapshot(
        val up: Boolean,                 // what the log believes (the caller passes the live state to [report])
        val restarts24h: Int,
        val killed24h: Int,
        val windowFails24h: Int,
        val lastRestartMs: Long,         // 0 = never
        val lastSeenMs: Long,
        val events: List<Event>          // newest first
    )

    data class Advice(val show: Boolean, val headline: String, val steps: List<String>)

    data class Report(val connected: Boolean, val enabledInSettings: Boolean, val snapshot: Snapshot, val advice: Advice, val lines: List<String>)

    private val lock = Any()
    private var state = ""               // "" (never), "UP", "DOWN"
    private var lastStopByUser = false
    private var lastSeenMs = 0L
    private var lastWindowLogMs = 0L
    private val events = ArrayList<Event>()

    // not persisted: a streak of "no window" reads while the screen is on
    private var winStreak = 0
    private var winFirstMs = 0L

    init { load() }

    // ---------- recording ----------

    /** The system connected the service. Works out why: first run, the user switched it on, a restart, or a kill. */
    fun onConnected() = synchronized(lock) {
        val now = clock()
        when (state) {
            "" -> add(now, Kind.FIRST_START, "Service started for the first time")
            "UP" -> add(now, Kind.KILLED, "Restarted after the system stopped it without warning" +
                (if (lastSeenMs > 0) "; it was last seen " + span(now - lastSeenMs) + " ago" else ""))
            else -> if (lastStopByUser) add(now, Kind.ENABLED, "Switched on again")
            else add(now, Kind.RESTART, "Restarted after being stopped by the system")
        }
        state = "UP"
        lastSeenMs = now
        winStreak = 0
        save()
    }

    /** The service was unbound or destroyed. [stillEnabledInSettings] tells a user switch-off from a system stop. */
    fun onStopped(stillEnabledInSettings: Boolean) = synchronized(lock) {
        if (state == "DOWN") return@synchronized      // onUnbind and onDestroy both come: log once
        val now = clock()
        lastStopByUser = !stillEnabledInSettings
        if (stillEnabledInSettings) add(now, Kind.STOPPED, "Stopped by the system while still switched on in Settings")
        else add(now, Kind.USER_OFF, "Switched off in Settings")
        state = "DOWN"
        save()
    }

    /** Called often (on every accessibility event). Writes at most once per 30 s. */
    fun heartbeat() = synchronized(lock) {
        val now = clock()
        if (state == "UP" && now - lastSeenMs >= HEARTBEAT_MS) { lastSeenMs = now; save() }
    }

    /**
     * One read of the screen windows. [available] = the service could see at least one window.
     * [screenOn] = screen is on and unlocked (a locked or dark screen has no windows, which is normal).
     * Three failed reads over at least 1.5 s, at most one log per minute. Returns true when it wrote a line.
     */
    fun onWindow(available: Boolean, screenOn: Boolean): Boolean = synchronized(lock) {
        val now = clock()
        if (available || !screenOn) { winStreak = 0; return@synchronized false }
        if (winStreak == 0) winFirstMs = now
        winStreak++
        if (winStreak >= 3 && now - winFirstMs >= 1500 && now - lastWindowLogMs >= 60_000) {
            lastWindowLogMs = now
            add(now, Kind.WINDOW, "The screen is on but the service could not see any window")
            save()
            return@synchronized true
        }
        false
    }

    fun clearLog() = synchronized(lock) { events.clear(); save() }

    // ---------- reading ----------

    fun snapshot(): Snapshot = synchronized(lock) {
        val now = clock()
        val recent = events.filter { now - it.atMs <= DAY_MS }
        val rs = recent.filter { it.kind == Kind.RESTART || it.kind == Kind.KILLED }
        Snapshot(
            up = state == "UP",
            restarts24h = rs.size,
            killed24h = recent.count { it.kind == Kind.KILLED },
            windowFails24h = recent.count { it.kind == Kind.WINDOW },
            lastRestartMs = events.lastOrNull { it.kind == Kind.RESTART || it.kind == Kind.KILLED }?.atMs ?: 0L,
            lastSeenMs = lastSeenMs,
            events = events.asReversed().toList()
        )
    }

    fun report(connected: Boolean, enabledInSettings: Boolean, batteryExempt: Boolean, manufacturer: String): Report {
        val s = snapshot()
        return Report(connected, enabledInSettings, s,
            advise(s, connected, enabledInSettings, batteryExempt, manufacturer),
            s.events.take(12).map { line(it) })
    }

    // ---------- persistence ----------

    private fun add(at: Long, kind: Kind, detail: String) {
        events.add(Event(at, kind, detail))
        while (events.size > MAX_EVENTS) events.removeAt(0)
    }

    private fun clean(s: String) = s.replace("\t", " ").replace("\n", " ").replace("\r", " ")

    private fun save() {
        try {
            val head = listOf("S", state, if (lastStopByUser) "1" else "0", lastSeenMs.toString()).joinToString("\t")
            store.write((listOf(head) + events.map { listOf("E", it.atMs, it.kind.name, clean(it.detail)).joinToString("\t") }).joinToString("\n"))
        } catch (_: Exception) { /* the log is a convenience; it must never break the service */ }
    }

    private fun load() {
        try {
            store.read().lines().forEach { l ->
                val p = l.split("\t")
                if (p.firstOrNull() == "S" && p.size >= 4) {
                    state = if (p[1] == "UP" || p[1] == "DOWN") p[1] else ""
                    lastStopByUser = p[2] == "1"
                    lastSeenMs = p[3].toLongOrNull() ?: 0L
                } else if (p.firstOrNull() == "E" && p.size >= 4) {
                    val k = try { Kind.valueOf(p[2]) } catch (_: Exception) { return@forEach }
                    events.add(Event(p[1].toLongOrNull() ?: 0L, k, p[3]))
                }
            }
        } catch (_: Exception) { }
    }

    companion object {
        const val MAX_EVENTS = 40
        const val HEARTBEAT_MS = 30_000L
        const val DAY_MS = 24L * 60 * 60 * 1000

        fun span(ms: Long): String {
            val s = (ms.coerceAtLeast(0) / 1000)
            return when {
                s < 60 -> "${s}s"
                s < 3600 -> "${s / 60} min"
                s < 86400 -> "${s / 3600} h ${(s % 3600) / 60} min"
                else -> "${s / 86400} d"
            }
        }

        fun clock(ms: Long): String = SimpleDateFormat("d MMM HH:mm:ss", Locale.US).format(Date(ms))

        fun line(e: Event): String = clock(e.atMs) + "  " + e.detail

        /** What the person should do on this phone's maker's skin of Android. */
        fun makerSteps(manufacturer: String): List<String> {
            val m = manufacturer.lowercase(Locale.US)
            return when {
                m.contains("xiaomi") || m.contains("redmi") || m.contains("poco") -> listOf(
                    "Security > Permissions > Autostart: switch Vani on.",
                    "Settings > Apps > Vani > Battery saver: choose No restrictions.")
                m.contains("oppo") || m.contains("realme") || m.contains("oneplus") -> listOf(
                    "Settings > Apps > Vani > Battery usage: allow background activity.",
                    "Settings > Apps > Vani > Auto launch: switch on.")
                m.contains("vivo") || m.contains("iqoo") -> listOf(
                    "Settings > Battery > Background power consumption: allow Vani.",
                    "i Manager > App manager > Autostart: switch Vani on.")
                m.contains("huawei") || m.contains("honor") -> listOf(
                    "Settings > Battery > App launch > Vani: choose Manage manually and switch on all three options.")
                m.contains("samsung") -> listOf(
                    "Settings > Battery > Background usage limits > Never sleeping apps: add Vani.")
                m.contains("google") || m.contains("pixel") -> listOf(
                    "Settings > Apps > Vani > App battery usage: choose Unrestricted.")
                else -> listOf("If your phone has an Autostart or Auto launch list, switch Vani on there.")
            }
        }

        /** Decides whether to show a warning and what it says. Pure. */
        fun advise(s: Snapshot, connected: Boolean, enabledInSettings: Boolean, batteryExempt: Boolean, manufacturer: String): Advice {
            val stuckOff = !connected && enabledInSettings          // switched on in Android but not running
            val restarts = s.restarts24h >= 2 || s.killed24h >= 1
            val windows = s.windowFails24h >= 2
            val batteryProblem = !batteryExempt && (s.restarts24h >= 1 || stuckOff)
            if (!stuckOff && !restarts && !windows && !batteryProblem) return Advice(false, "", emptyList())

            val head = when {
                stuckOff -> "Vani's accessibility service is switched on but not running. The phone stopped it."
                s.killed24h >= 1 -> "The phone stopped Vani's accessibility service without warning (" + s.restarts24h + " restart" + (if (s.restarts24h == 1) "" else "s") + " in 24 h)."
                restarts -> "Vani's accessibility service restarted " + s.restarts24h + " times in 24 h."
                windows -> "Vani could not see the screen while it was on (" + s.windowFails24h + " times in 24 h)."
                else -> "The phone may stop Vani in the background."
            }
            val steps = ArrayList<String>()
            if (stuckOff) steps.add("Open Settings > Accessibility > Vani, switch it off and on again.")
            if (!batteryExempt) steps.add("Allow Vani to ignore battery optimisation (Settings > Permissions > Battery optimisation exemption).")
            steps.addAll(makerSteps(manufacturer))
            steps.add("Open the recent-apps list and lock Vani (long-press its card, choose Lock), so cleaners do not close it.")
            if (windows) steps.add("A locked screen, and apps that block screen reading (banking, some games), also hide the window. That is not a Vani fault.")
            return Advice(true, head, steps)
        }

        fun offMessage(enabledInSettings: Boolean): String =
            if (enabledInSettings) "Accessibility service is switched on in Android but not running, so the phone stopped it. See Settings > Permissions > Service health."
            else "Accessibility service is off. Enable it in Settings > Permissions."
    }
}
