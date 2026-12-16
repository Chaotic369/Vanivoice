package com.vani.app.assistant

import android.content.Context
import android.os.Build
import com.vani.app.VaniApp
import com.vani.app.data.*
import com.vani.app.executor.AlreadyDone
import com.vani.app.executor.LaneProfile
import com.vani.app.executor.ScreenDriver
import com.vani.app.executor.StepEvent
import com.vani.app.executor.StepExecutor
import com.vani.app.executor.VaniHealth
import com.vani.app.executor.VisionState
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** F19: per-action lane state. Kept in its own file so hand-made actions get no skill score from it. */
@Serializable
data class LaneState(
    val mode: String = "auto",          // auto | fast | slow
    val streak: Int = 0,
    val need: Int = 10,
    val recent: List<Boolean> = emptyList(),
    val hash: Int = 0,                  // steps of the last clean run; a mismatch means edited
    val appVersion: Long = 0,           // target app longVersionCode at the last clean run
    val appUpdated: Long = 0,           // legacy field kept for backwards JSON compatibility
    val since: Long = 0,                // time of the last recorded run
    val fastRuns: List<Boolean> = emptyList(),   // last 10 fast runs; true = had to downshift
    val lastFast: Boolean = false,
    val history: List<String> = emptyList(),     // last 5 lane changes
    val needsAttention: Boolean = false,
    val attentionReason: String = "",
    val secureLocked: Boolean = false,           // F19/F24: Always Slow lock when action hits a secure screen
    val inFlight: Boolean = false,               // persisted before step 1; still true after a crash/restart mid-run
    val forceSlowNext: Boolean = false,          // next run forced to Slow (e.g. service restarted mid-run)
    val forceSlowReason: String = "",
    val downshifts: Int = 0,
)

data class LaneDecision(
    val fast: Boolean,
    val reason: String,
    val locked: Boolean = false,
    val needsAttention: Boolean = false,
    val attentionReason: String = "",
)

/** Storage abstraction for [LaneEngine] so all lane rules can be unit-tested on a JVM without Android. */
interface LaneStore {
    fun loadAll(): Map<String, LaneState>
    fun saveAll(map: Map<String, LaneState>)
    fun clear()
}

class MemoryLaneStore(initial: Map<String, LaneState> = emptyMap()) : LaneStore {
    private val lock = Any()
    private var data: Map<String, LaneState> = initial
    override fun loadAll(): Map<String, LaneState> = synchronized(lock) { data }
    override fun saveAll(map: Map<String, LaneState>) = synchronized(lock) { data = map }
    override fun clear() = synchronized(lock) { data = emptyMap() }
}

class FileLaneStore(private val file: File) : LaneStore {
    private val lock = Any()
    override fun loadAll(): Map<String, LaneState> = synchronized(lock) {
        runCatching {
            val decoded: Map<String, LaneState> = AppJson.decodeFromString(file.readText())
            decoded
        }.getOrDefault(emptyMap())
    }
    override fun saveAll(map: Map<String, LaneState>) = synchronized(lock) {
        runCatching { file.writeText(AppJson.encodeToString(map)) }
        Unit
    }
    override fun clear() = synchronized(lock) { file.delete(); Unit }
}

/**
 * Pure-Kotlin F19 lane engine: resolves lanes, tracks promotion/demotion, enforces hard locks (PIN, risky, secure screens),
 * detects app version updates (`longVersionCode`), guards single-run concurrency, catches mid-run service restarts,
 * marks actions needing attention when Slow fails, and logs compact per-step lines.
 */
class LaneEngine(
    private val store: LaneStore,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val allowFast: () -> Boolean = { true },
    private val appVersion: (String) -> Long = { 0L },
    private val lastWrongAt: (Long) -> Long = { 0L },
    private val serviceRestartMs: () -> Long = { 0L },
    private val isSecurePackage: (String) -> Boolean = { pkg -> pkg.isNotBlank() && VisionState.known(pkg) == true },
) {
    private val storeLock = Any()
    private val activeRun = AtomicBoolean(false)
    @Volatile private var activeRunId: Long = 0L
    @Volatile private var activeRunName: String? = null

    fun isRunning(): Boolean = activeRun.get()

    /** Guards non-lane runs (such as F14 test replays) so only one action can run at a time. */
    suspend fun <T> withSingleRunGuard(actionId: Long, actionName: String, onBusy: (String) -> T, block: suspend () -> T): T {
        if (!activeRun.compareAndSet(false, true)) {
            val other = activeRunName ?: "another action"
            return onBusy("Another action (\"$other\") is already running. Wait for it to finish before starting \"$actionName\".")
        }
        activeRunId = actionId
        activeRunName = actionName
        return try {
            block()
        } finally {
            activeRunId = 0L
            activeRunName = null
            activeRun.set(false)
        }
    }

    private fun put(id: Long, f: (LaneState) -> LaneState): LaneState = synchronized(storeLock) {
        val m = store.loadAll()
        val updated = f(m[id.toString()] ?: LaneState())
        store.saveAll(m + (id.toString() to updated))
        updated
    }

    fun state(id: Long): LaneState = synchronized(storeLock) { store.loadAll()[id.toString()] ?: LaneState() }

    fun setMode(id: Long, mode: String) {
        val norm = mode.lowercase().takeIf { it == "fast" || it == "slow" } ?: "auto"
        put(id) { it.copy(mode = norm) }
    }

    fun markSecure(id: Long, a: ActionDef? = null) {
        put(id) { s -> s.copy(secureLocked = true, streak = 0, need = 10) }
        if (a != null) note(a, "Always Slow: runs on a secure screen")
    }

    fun clearAll() = synchronized(storeLock) { store.clear() }

    private fun stamp() = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault()).format(java.util.Date(clock()))

    /** Adds a history line when the action's lane differs from the last one noted, or when an explicit reason is forced. */
    fun note(a: ActionDef, why: String = "") {
        val d = resolve(a)
        put(a.id) { s ->
            if (s.lastFast == d.fast && why.isBlank()) s
            else s.copy(
                lastFast = d.fast,
                history = (s.history + "${stamp()} Â· ${if (d.fast) "Fast" else "Slow"}: ${why.ifBlank { d.reason }}").takeLast(5),
            )
        }
    }

    fun choose(a: ActionDef, mode: String) {
        setMode(a.id, mode)
        note(a)
    }

    fun hardLock(a: ActionDef, s: LaneState = state(a.id)): String? {
        if (s.secureLocked || isSecurePackage(a.packageName)) return "runs on a secure screen (FLAG_SECURE)"
        return Lanes.hardLock(a)
    }

    fun resolve(a: ActionDef): LaneDecision {
        val s = state(a.id)
        fun slow(reason: String, locked: Boolean = false) =
            LaneDecision(false, reason, locked = locked, needsAttention = s.needsAttention, attentionReason = s.attentionReason)
        fun fast(reason: String) =
            LaneDecision(true, reason, locked = false, needsAttention = s.needsAttention, attentionReason = s.attentionReason)

        hardLock(a, s)?.let { return slow("Always Slow: $it", locked = true) }
        if (!allowFast()) return slow("Fast lane is off in Settings")
        if (s.mode == "slow") return slow("Pinned Slow")
        // Mid-run crash or service restart forces the next run to Slow even if pinned Fast.
        val crashedMidRun = s.inFlight && activeRunId != a.id
        if (crashedMidRun || s.forceSlowNext) {
            return slow(s.forceSlowReason.ifBlank { "Service restarted during the last run" })
        }
        // You chose Fast yourself: no test run needed (the safety net still drops to Slow on a miss, and secure screens stay Slow).
        if (s.mode == "fast") return fast("Pinned Fast by you. Safety net still on")
        val ver = appVersion(a.packageName)
        if (s.hash != a.steps.hashCode()) return slow("Needs a clean run of these steps first")
        if (s.appVersion != ver) return slow("App was updated")
        if (lastWrongAt(a.id) > s.since) return slow("Marked wrong by you")
        if (!Lanes.checked(a)) return slow("Some taps have no expected result to check")
        if (s.streak < s.need) return slow("${s.need - s.streak} more clean runs needed")
        if (s.recent.size >= 20 && s.recent.count { it } < 19) return slow("Success rate below 95%")
        return fast("${s.streak} clean runs")
    }

    private fun record(
        a: ActionDef,
        ok: Boolean,
        clean: Boolean,
        fast: Boolean,
        downshift: Boolean,
        sawSecure: Boolean,
        restartedMidRun: Boolean,
        needsAttention: Boolean,
        attentionReason: String,
    ) {
        val wrong = lastWrongAt(a.id)
        val ver = appVersion(a.packageName)
        val now = clock()
        put(a.id) { s ->
            val changed = s.hash != a.steps.hashCode() || s.appVersion != ver || wrong > s.since
            val effectiveClean = clean && ok && !sawSecure && !restartedMidRun
            val streak = if (!effectiveClean) 0 else if (changed) 1 else s.streak + 1
            val need = when {
                sawSecure || changed -> 10
                !effectiveClean -> 5
                else -> s.need
            }
            s.copy(
                streak = streak,
                need = need,
                recent = (s.recent + ok).takeLast(20),
                since = now,
                hash = if (effectiveClean) a.steps.hashCode() else s.hash,
                appVersion = if (effectiveClean) ver else s.appVersion,
                fastRuns = if (fast) (s.fastRuns + downshift).takeLast(10) else s.fastRuns,
                needsAttention = needsAttention,
                attentionReason = if (needsAttention) attentionReason.take(160) else "",
                secureLocked = s.secureLocked || sawSecure,
                inFlight = false,
                forceSlowNext = restartedMidRun,
                forceSlowReason = if (restartedMidRun) "Service restarted during the last run" else "",
                downshifts = if (downshift) s.downshifts + 1 else s.downshifts,
            )
        }
        // More than 20% of recent fast runs had to downshift: the phone may be slow or busy.
        val f = state(a.id).fastRuns
        val busy = f.size >= 5 && f.count { it } * 5 > f.size
        if (busy) put(a.id) { it.copy(streak = 0, need = 10, fastRuns = emptyList()) }
        val why = when {
            sawSecure -> "runs on a secure screen"
            restartedMidRun -> "service restarted mid-run"
            needsAttention -> "needs attention"
            busy -> "too many downshifts, phone may be slow"
            else -> ""
        }
        note(a, why)
    }

    /** Fast lane driver: caps settles cleanly via [LaneProfile] without skipping settle checks the way old turbo did. */
    private fun laneDriver(d: ScreenDriver, profile: LaneProfile): ScreenDriver = object : ScreenDriver by d {
        override val turbo: Boolean get() = false
        override suspend fun settle(ms: Long) {
            val capped = if (profile.fast) minOf(ms, profile.pauseCapMs) else ms * 7 / 10
            if (capped > 0L) d.pause(capped)
        }
    }

    /**
     * Runs a saved action in its lane with:
     * - single-run concurrency guard (refuses a second concurrent run),
     * - mid-run service-restart detection (persisted `inFlight` + `serviceRestartMs`),
     * - automatic Fast -> Slow downshift on miss (no double-tap if `acted == true`),
     * - `needsAttention` flag if Slow also fails (or Fast fails after acting),
     * - runtime secure-screen Always Slow lock,
     * - compact per-step timing lines in [SpeedLog] and [onLane].
     */
    suspend fun run(
        a: ActionDef,
        steps: List<Step>,
        inputs: Map<String, String>,
        driver: ScreenDriver,
        make: (ScreenDriver, LaneProfile, () -> Unit) -> StepExecutor,
        onEvent: (StepEvent) -> Unit,
        onLane: (String) -> Unit = {},
    ): String? = withSingleRunGuard(a.id, a.name, onBusy = { it }) {
        val d = resolve(a)
        val restartBefore = serviceRestartMs()
        put(a.id) { it.copy(inFlight = true) }

        var clean = true
        var failedAt = -1
        var acted = false
        var offset = 0
        val t0 = clock()
        var downshifted = -1
        var sawSecure = false
        var runningFast = d.fast
        var began = 0L
        var limit = 0L
        var curType = StepType.TAP
        val stepLogs = ArrayList<String>()

        SpeedLog.setAction(a.id)
        SpeedLog.setLane(if (d.fast) "fast" else "slow")

        fun forward(e: StepEvent, isDownshiftedStep: Boolean) {
            when (e) {
                is StepEvent.Started -> {
                    began = clock()
                    curType = e.step.type
                    limit = if (e.step.type == StepType.WAIT || e.step.type == StepType.WAIT_UNTIL) 0L else e.step.timeoutMs * 4 / 5
                    onEvent(StepEvent.Started(e.index + offset, e.step, e.label))
                }
                is StepEvent.Failed -> {
                    failedAt = e.index + offset
                    val elapsed = (clock() - began).coerceAtLeast(0L)
                    val willDownshift = runningFast && !e.acted && !isDownshiftedStep
                    if (!willDownshift) {
                        stepLogs += SpeedLog.recordStep(
                            actionId = a.id,
                            stepNum = failedAt + 1,
                            stepType = curType.name,
                            laneName = if (runningFast) "fast" else "slow",
                            ms = elapsed,
                            result = "FAIL",
                            downshifted = isDownshiftedStep,
                        )
                    }
                    onEvent(StepEvent.Failed(failedAt, e.message, e.acted))
                }
                is StepEvent.Done -> {
                    val elapsed = (clock() - began).coerceAtLeast(0L)
                    if (limit > 0 && elapsed > limit) clean = false   // too close to the timeout
                    val skipped = e.note.startsWith(AlreadyDone.PREFIX)
                    if (!skipped && listOf("NOT confirmed", "did not visibly change", "unverified", "fallback", "OCR").any { e.note.contains(it, true) }) {
                        clean = false
                    }
                    stepLogs += SpeedLog.recordStep(
                        actionId = a.id,
                        stepNum = e.index + offset + 1,
                        stepType = curType.name,
                        laneName = if (runningFast) "fast" else "slow",
                        ms = elapsed,
                        result = if (skipped) "SKIP" else "OK",
                        downshifted = isDownshiftedStep,
                    )
                    onEvent(StepEvent.Done(e.index + offset, e.note))
                }
                else -> onEvent(e)
            }
        }

        var err: String? = null
        var completed = false
        try {
            val firstProfile = if (d.fast) LaneProfile.FAST else LaneProfile.SLOW
            val prepared = if (!d.fast) steps else steps.map {
                if (it.type == StepType.LAUNCH || it.type == StepType.WAIT || it.type == StepType.WAIT_UNTIL || it.type == StepType.OPEN_URL) it
                else it.copy(timeoutMs = minOf(it.timeoutMs, firstProfile.stepTimeoutMs), retries = firstProfile.retries)
            }
            val ex = make(laneDriver(driver, firstProfile), firstProfile) { sawSecure = true }
            err = ex.run(prepared, inputs) { e ->
                if (e is StepEvent.Failed) acted = e.acted
                forward(e, isDownshiftedStep = false)
            }
            if (err != null && d.fast && failedAt >= 0) {
                clean = false
                downshifted = failedAt
                if (!acted) {
                    runningFast = false
                    SpeedLog.setLane("slow")
                    offset = failedAt
                    err = make(laneDriver(driver, LaneProfile.SLOW), LaneProfile.SLOW) { sawSecure = true }
                        .run(steps.drop(offset), inputs) { e -> forward(e, isDownshiftedStep = e is StepEvent.Done && e.index == 0 || e is StepEvent.Failed && e.index == 0) }
                }
            }
            completed = true
            val restartedMidRun = serviceRestartMs() > restartBefore
            val needsAttention = err != null
            record(
                a = a,
                ok = err == null,
                clean = clean && err == null,
                fast = d.fast,
                downshift = downshifted >= 0,
                sawSecure = sawSecure,
                restartedMidRun = restartedMidRun,
                needsAttention = needsAttention,
                attentionReason = err.orEmpty(),
            )
            val totalMs = (clock() - t0).coerceAtLeast(0L)
            val laneLabel = when {
                !d.fast -> if (err != null) "slow lane, needs attention" else "slow lane"
                downshifted < 0 -> "fast lane"
                acted -> "fast lane, stopped at step ${downshifted + 1}, needs attention"
                err != null -> "slow lane, downshifted at step ${downshifted + 1}, needs attention"
                else -> "slow lane, downshifted at step ${downshifted + 1}"
            }
            val stepsSummary = if (stepLogs.isEmpty()) "" else " | ${stepLogs.joinToString("; ")}"
            onLane("$laneLabel, $totalMs ms$stepsSummary")
            err
        } finally {
            if (!completed) {
                // Cancelled or aborted abruptly: clear inFlight, and force Slow next if service restarted during the run.
                val restartedMidRun = serviceRestartMs() > restartBefore
                put(a.id) { s ->
                    s.copy(
                        inFlight = false,
                        secureLocked = s.secureLocked || sawSecure,
                        forceSlowNext = s.forceSlowNext || restartedMidRun,
                        forceSlowReason = if (restartedMidRun) "Service restarted during the last run" else s.forceSlowReason,
                        streak = if (restartedMidRun || sawSecure) 0 else s.streak,
                    )
                }
            }
        }
    }
}

object Lanes {
    private val engineLock = Any()
    @Volatile private var cachedApp: VaniApp? = null
    @Volatile private var cachedEngine: LaneEngine? = null

    private fun file(c: Context) = File(c.filesDir, "live_lanes.json")

    private fun engine(app: VaniApp): LaneEngine = synchronized(engineLock) {
        if (cachedApp === app && cachedEngine != null) return@synchronized cachedEngine!!
        LaneEngine(
            store = FileLaneStore(file(app)),
            allowFast = { app.latestPrefs.turboSteps },
            appVersion = { pkg -> appVersionCode(app, pkg) },
            lastWrongAt = { id -> SkillStore.get(app, id)?.lastWrong ?: 0L },
            serviceRestartMs = { runCatching { VaniHealth.get(app).snapshot().lastRestartMs }.getOrDefault(0L) },
            isSecurePackage = { pkg -> pkg.isNotBlank() && VisionState.known(pkg) == true },
        ).also {
            cachedApp = app
            cachedEngine = it
        }
    }

    /** F19: reads the target app's numeric `longVersionCode` (not `lastUpdateTime`). */
    fun appVersionCode(c: Context, pkg: String): Long = runCatching {
        val pi = c.packageManager.getPackageInfo(pkg, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode
        else @Suppress("DEPRECATION") pi.versionCode.toLong()
    }.getOrDefault(0L)

    fun state(c: Context, id: Long): LaneState = FileLaneStore(file(c)).loadAll()[id.toString()] ?: LaneState()

    fun setMode(c: Context, id: Long, mode: String) {
        val store = FileLaneStore(file(c))
        val norm = mode.lowercase().takeIf { it == "fast" || it == "slow" } ?: "auto"
        val m = store.loadAll()
        store.saveAll(m + (id.toString() to (m[id.toString()] ?: LaneState()).copy(mode = norm)))
    }

    fun note(app: VaniApp, a: ActionDef, why: String = "") = engine(app).note(a, why)
    fun choose(app: VaniApp, a: ActionDef, mode: String) = engine(app).choose(a, mode)
    fun resetAll(c: Context) = FileLaneStore(file(c)).clear()
    fun isRunning(app: VaniApp): Boolean = engine(app).isRunning()

    suspend fun <T> withSingleRunGuard(app: VaniApp, a: ActionDef, onBusy: (String) -> T, block: suspend () -> T): T =
        engine(app).withSingleRunGuard(a.id, a.name, onBusy, block)

    private val VOICE_SET = Regex("^(?:make|set|put) (.+?) (?:to |in |on )?(?:the )?(fast|slow) ?lane$")
    private val VOICE_AUTO = Regex("^let (?:vani|bani|wani) (?:choose|decide) for (.+)$")
    private val VOICE_ASK = Regex("^(?:which|what) lane is (.+?)(?: on| in)?$")
    private fun plain(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{M}\\p{N} ]"), " ").replace(Regex("\\s+"), " ").trim()

    /** "make X fast lane", "make X slow lane", "let Vani choose for X", "which lane is X on". Null unless X is a saved action. */
    fun voice(app: VaniApp, text: String): AppVoice.Cmd? {
        val t = plain(text).removePrefix("vani ").removePrefix("please ")
        val set = VOICE_SET.find(t); val auto = VOICE_AUTO.find(t); val ask = VOICE_ASK.find(t)
        val name = (set ?: auto ?: ask)?.groupValues?.get(1) ?: return null
        val a = app.repo.actionsNow().firstOrNull { x -> plain(x.name) == name || x.phrases.any { plain(it) == name } } ?: return null
        if (ask != null) resolve(app, a).let { d -> return AppVoice.Cmd("lane?${a.id}", "${a.name} is on the ${if (d.fast) "fast" else "slow"} lane. ${d.reason}.", 0L) {} }
        val mode = set?.groupValues?.get(2) ?: "auto"
        val lock = engine(app).hardLock(a)
        if (lock != null) return AppVoice.Cmd("lane${a.id}", "${a.name} always runs slow: it $lock.", 0L) {}
        val say = if (mode == "auto") "Vani will choose the lane for ${a.name}." else "${a.name} set to $mode lane."
        return AppVoice.Cmd("lane${a.id}$mode", say, 0L) { choose(it, a, mode) }
    }

    private val lockedTypes = setOf(
        StepType.AI_STEP, StepType.ENTER_PIN, StepType.SYSTEM, StepType.WEB_SEARCH,
        StepType.PINCH, StepType.SELECT_TEXT, StepType.ON_ERROR,
    )
    private val conditionalTypes = setOf(StepType.IF, StepType.IF_PRESENT)
    private val taps = setOf(StepType.TAP, StepType.LONG_PRESS, StepType.HOLD)
    private val securePkgHints = listOf(
        "upi", "paytm", "phonepe", "tez", "gpay", "bhim", "bharatpe", "cred",
        "bank", "sbi", "hdfc", "icici", "axis", "kotak", "yono", "imobile",
    )

    /** Why this action may never run fast, or null. */
    fun hardLock(a: ActionDef): String? = when {
        a.steps.any { it.type in lockedTypes } -> "contains a PIN, AI, system, search, pinch or select-text step"
        a.steps.any { it.type in conditionalTypes && (it.value.isNullOrBlank() || it.value.contains('=')) } ->
            "has a non-plain-text condition"
        a.risky || Safety.isRisky(a.name, a.steps) -> "risky action (pay, send, delete...)"
        a.steps.any {
            it.type == StepType.SET_TEXT && (
                it.target?.toString().orEmpty().contains("password", true) ||
                    it.target?.toString().orEmpty().contains("pin_", true) ||
                    it.target?.toString().orEmpty().contains("mpin", true)
                )
        } -> "types into a password or PIN field"
        a.packageName.lowercase().let { pkg -> securePkgHints.any { pkg.contains(it) } } ->
            "targets a banking or payment app (secure screen)"
        a.steps.any { s ->
            s.type in taps &&
                s.target?.let { it.viewId.isNullOrBlank() && it.text.isNullOrBlank() && it.contentDesc.isNullOrBlank() } != false &&
                s.expect.isNullOrBlank() && s.pkgAfter.isNullOrBlank() && s.thumb.isNullOrBlank()
        } -> "has a position-only step with no check"
        else -> null
    }

    internal fun checked(a: ActionDef) = a.steps.all {
        it.type !in taps && it.type != StepType.SUBMIT ||
            !it.expect.isNullOrBlank() || !it.pkgAfter.isNullOrBlank() || !it.thumb.isNullOrBlank()
    }

    fun resolve(app: VaniApp, a: ActionDef): LaneDecision = engine(app).resolve(a)

    suspend fun run(
        app: VaniApp,
        a: ActionDef,
        steps: List<Step>,
        inputs: Map<String, String>,
        driver: ScreenDriver,
        make: (ScreenDriver, Long, Long) -> StepExecutor,
        onEvent: (StepEvent) -> Unit,
        onLane: (String) -> Unit = {},
    ): String? = engine(app).run(
        a = a,
        steps = steps,
        inputs = inputs,
        driver = driver,
        make = { drv, profile, _ -> make(drv, profile.pollMs, profile.settleStableMs) },
        onEvent = onEvent,
        onLane = onLane,
    )

    suspend fun runWithProfile(
        app: VaniApp,
        a: ActionDef,
        steps: List<Step>,
        inputs: Map<String, String>,
        driver: ScreenDriver,
        make: (ScreenDriver, LaneProfile, () -> Unit) -> StepExecutor,
        onEvent: (StepEvent) -> Unit,
        onLane: (String) -> Unit = {},
    ): String? = engine(app).run(a, steps, inputs, driver, make, onEvent, onLane)
}