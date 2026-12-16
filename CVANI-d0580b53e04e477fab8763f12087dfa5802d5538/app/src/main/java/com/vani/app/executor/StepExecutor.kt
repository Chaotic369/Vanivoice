package com.vani.app.executor

import com.vani.app.data.InputTemplate
import com.vani.app.data.SpeedLog
import com.vani.app.data.Step
import com.vani.app.data.StepType
import com.vani.app.data.Target
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** [acted] = the gesture/click WAS delivered (it just had no visible effect), so it must never be repeated automatically. */
open class StepFailure(message: String, val acted: Boolean = false) : Exception(message)

/**
 * F19: per-run execution profile passed into [StepExecutor].
 * Controls polling, quiet settle windows, web no-effect timeouts, postcondition polling, and cheap-vs-full checks.
 */
data class LaneProfile(
    val fast: Boolean,
    val pollMs: Long,
    val settleQuietMs: Long,
    val settleStableMs: Long,
    val settleMaxMs: Long,
    val stepTimeoutMs: Long,
    val retries: Int,
    val webNoEffectMs: Long,
    val postCheckPollMs: Long,
    val postCheckTimeoutMs: Long,
    val thumbPollMs: Long,
    val pauseCapMs: Long,
    val cheapVerify: Boolean,
    val allowOcr: Boolean,
) {
    val label: String get() = if (fast) "fast" else "slow"

    companion object {
        val SLOW = LaneProfile(
            fast = false,
            pollMs = 60L,
            settleQuietMs = 180L,
            settleStableMs = 180L,
            settleMaxMs = 800L,
            stepTimeoutMs = 5000L,
            retries = 1,
            webNoEffectMs = 700L,
            postCheckPollMs = 80L,
            postCheckTimeoutMs = 2500L,
            thumbPollMs = 250L,
            pauseCapMs = Long.MAX_VALUE,
            cheapVerify = false,
            allowOcr = true,
        )

        val FAST = LaneProfile(
            fast = true,
            pollMs = 30L,
            settleQuietMs = 80L,
            settleStableMs = 70L,
            settleMaxMs = 400L,
            stepTimeoutMs = 1500L,
            retries = 0,
            webNoEffectMs = 600L,
            postCheckPollMs = 30L,
            postCheckTimeoutMs = 1500L,
            thumbPollMs = 100L,
            pauseCapMs = 80L,
            cheapVerify = true,
            allowOcr = false,
        )
    }
}

/** Runs steps through a [ScreenDriver]. Cancelling the calling coroutine aborts immediately (Stop button). */
class StepExecutor(
    private val driver: ScreenDriver,
    private val pollMs: Long = 100,
    /** How long the screen must stay unchanged after an action before the next step runs. Skill replays use less. */
    private val settleStableMs: Long = 250,
    private val aiStepRunner: (suspend (goal: String, screenSnapshot: String) -> Boolean)? = null,
    /** Live mode sets this to false: a tap that left the screen unchanged is reported as a note, not a failure (many pages never change their accessibility tree). */
    private val failOnNoEffect: Boolean = true,
    /** Called with the element a TAP / HOLD / SET_TEXT really hit; Live mode uses it to learn reliable targets. */
    private val onResolved: (suspend (Step, Match) -> Unit)? = null,
    /** Live mode: refuse to guess. A partial text match that fits several different elements, or typing with no field named while several fields are visible, fails with AMBIGUOUS instead of picking one. */
    private val strict: Boolean = false,
    /** Reads the locally encrypted PIN/password on demand for [StepType.ENTER_PIN] (works offline with zero AI). */
    private val secretProvider: (suspend () -> String?)? = null,
    /** Skill replays: do not abort on a stale dynamic [Step.expect] when the next step's target is already visible or the last step visibly changed the screen. */
    private val softExpect: Boolean = false,
    /** F1: wall clock in ms for the "screen cannot be read" streak. Tests pass a fake one. */
    private val clock: () -> Long = { System.nanoTime() / 1_000_000L },
    /** F14 test replay: every learned expected result must really be seen (none of the [softExpect] passes). */
    private val requireProof: Boolean = false,
    /** F19: explicit lane profile (Fast or Slow). Null preserves default non-lane behavior. */
    private val laneProfile: LaneProfile? = null,
    /** F19/F24: notified when a secure screen (FLAG_SECURE / HandOver) is detected during execution. */
    private val onSecureScreen: (() -> Unit)? = null,
) {
    /** Where the last TAP / LONG_PRESS / HOLD landed; used to compare the learned picture of that area. */
    private var lastTap: Pair<Int, Int>? = null
    /** F15: the next step's target during [run]; seeing it is how a PIN step knows the PIN screen is behind us. */
    private var nextUp: Target? = null
    /** Set while a step runs: the next step's target, only when it was NOT on screen before this step acted. */
    private var awaited: Target? = null

    /** @return null on success, otherwise the failure message. */
    suspend fun run(steps: List<Step>, inputs: Map<String, String>, onEvent: (StepEvent) -> Unit = {}): String? {
        val vars = inputs.toMutableMap()
        val missing = InputTemplate.missing(steps, vars)
        if (missing.isNotEmpty()) return "Missing inputs: ${missing.joinToString()}"
        var skipNextOnFalse = false
        var errorPolicy = "abort"
        // Control blocks: match every opener with its closer once before running.
        val endIfAt = HashMap<Int, Int>(); val elseAt = HashMap<Int, Int>(); val elseOwner = HashMap<Int, Int>()
        val loopEnd = HashMap<Int, Int>(); val loopStart = HashMap<Int, Int>(); val counters = HashMap<Int, Int>()
        val openers = ArrayDeque<Int>()
        steps.forEachIndexed { i, s ->
            when (s.type) {
                StepType.IF, StepType.LOOP -> openers.addLast(i)
                StepType.ELSE -> openers.lastOrNull()?.let { elseAt[it] = i; elseOwner[i] = it }
                StepType.END_IF -> openers.removeLastOrNull()?.let { endIfAt[it] = i }
                StepType.END_LOOP -> openers.removeLastOrNull()?.let { loopEnd[it] = i; loopStart[i] = it }
                else -> {}
            }
        }
        val postPoll = laneProfile?.postCheckPollMs ?: 150L
        val postLimit = laneProfile?.postCheckTimeoutMs ?: 2500L
        val thumbPoll = laneProfile?.thumbPollMs ?: 400L
        var idx = 0
        while (idx < steps.size) {
            currentCoroutineContext().ensureActive()
            val raw = steps[idx]
            if (skipNextOnFalse) {
                skipNextOnFalse = false
                idx++
                continue
            }
            when (raw.type) {
                StepType.IF -> {
                    if (ScreenReadiness.conditionReadsScreen(raw.value)) {
                        // F1: on a screen that cannot be read every "is it there?" test answers "no" (and "!text" answers "yes"): never pick a branch on that.
                        val blocked = try { awaitReadableScreen(); null } catch (e: ScreenUnreadable) { e.message }
                        if (blocked != null) {
                            onEvent(StepEvent.Failed(idx, blocked)); onEvent(StepEvent.Finished)
                            return "Step ${idx + 1} (${raw.type.label}) failed: $blocked"
                        }
                    }
                    settleWait(900)   // never choose a branch on a screen that is still changing
                    if (conditionHolds(raw.value.orEmpty(), vars)) { idx++ } else { idx = (elseAt[idx] ?: endIfAt[idx] ?: (steps.size - 1)) + 1 }
                    continue
                }
                StepType.ELSE -> { idx = (endIfAt[elseOwner[idx] ?: idx] ?: idx) + 1; continue }
                StepType.END_IF -> { idx++; continue }
                StepType.LOOP -> {
                    val done = counters.getOrDefault(idx, 0)
                    val times = (raw.value?.trim()?.toIntOrNull() ?: 1).coerceIn(0, 100)
                    if (done >= times) { counters.remove(idx); idx = (loopEnd[idx] ?: idx) + 1 }
                    else { counters[idx] = done + 1; idx++ }
                    continue
                }
                StepType.END_LOOP -> { idx = loopStart[idx] ?: (idx + 1); continue }
                StepType.END -> { onEvent(StepEvent.Finished); return null }
                StepType.SET_VAR -> {
                    val kv = raw.value.orEmpty().split("=", limit = 2)
                    if (kv.size == 2 && kv[0].isNotBlank()) vars[kv[0].trim()] = kv[1].trim()
                    idx++; continue
                }
                else -> {}
            }
            val step = InputTemplate.apply(raw, vars)
            onEvent(StepEvent.Started(idx, step, describeStep(step)))
            try {
                lastTap = null
                nextUp = steps.getOrNull(idx + 1)?.let { InputTemplate.apply(it, vars) }?.target
                val note = runStep(
                    step = step,
                    vars = vars,
                    onSetSkipNext = { nextSkip -> skipNextOnFalse = nextSkip },
                    onSetErrorPolicy = { policy -> errorPolicy = policy },
                )
                // F15: a skipped step caused nothing, so there is no learned result to wait for.
                val skipped = note.startsWith(AlreadyDone.PREFIX)
                val want = step.pkgAfter.takeUnless { skipped }
                if (!want.isNullOrBlank()) {
                    var waited = 0L
                    while (driver.currentPackage() != want && waited < postLimit) { driver.pause(postPoll); waited += postPoll }
                    val now = driver.currentPackage()
                    if (now != want) throw StepFailure("After this step $want should be in front but ${now ?: "another screen"} is. It did not end where it did when it was learned.", acted = true)
                }
                val exp = step.expect.takeUnless { skipped }
                if (!exp.isNullOrBlank()) {
                    // What this step made appear when it was learned. Not seeing it means the app did not react the same way: stop here, do not carry on blind.
                    var waited = 0L
                    while (!Expect.holds(driver.root(), exp, driver.screenSize()) && waited < postLimit) { driver.pause(postPoll); waited += postPoll }
                    if (!Expect.holds(driver.root(), exp, driver.screenSize())) {
                        val nextStep = steps.getOrNull(idx + 1)?.let { InputTemplate.apply(it, vars) }
                        val nextTarget = nextStep?.target
                        val nextReady = softExpect && !requireProof && nextTarget != null &&
                            (!nextTarget.viewId.isNullOrBlank() || !nextTarget.text.isNullOrBlank() || !nextTarget.contentDesc.isNullOrBlank()) &&
                            driver.root()?.let { NodeFinder.find(it, nextTarget, driver.screenSize(), allowPosition = false) } != null
                        val lastStepOk = softExpect && !requireProof && nextStep == null && !note.contains("NOT confirmed")
                        if (!nextReady && !lastStepOk)
                            throw StepFailure("After this step \"$exp\" should be on screen but it is not. The app did not react the way it did when this was learned.", acted = true)
                    }
                }
                var unchecked = false
                // F14: a web step learned with a picture of its result (used when there is no expected text).
                val pic = step.thumb.takeUnless { skipped }
                val at = lastTap
                if (!pic.isNullOrBlank() && exp.isNullOrBlank() && at != null) {
                    var now = driver.regionThumb(at.first, at.second); var waited = 0L
                    while ((now == null || !RegionThumb.same(now, pic)) && waited < postLimit) {
                        driver.pause(thumbPoll); waited += thumbPoll; now = driver.regionThumb(at.first, at.second)
                    }
                    if (now == null || !RegionThumb.same(now, pic)) {
                        val nextTarget = steps.getOrNull(idx + 1)?.let { InputTemplate.apply(it, vars) }?.target
                        val nextReady = softExpect && !requireProof && nextTarget != null &&
                            (!nextTarget.viewId.isNullOrBlank() || !nextTarget.text.isNullOrBlank() || !nextTarget.contentDesc.isNullOrBlank()) &&
                            driver.root()?.let { NodeFinder.find(it, nextTarget, driver.screenSize(), allowPosition = false) } != null
                        // No screenshot at all cannot prove anything wrong in a normal run; a test must not pass on it.
                        if (!nextReady && (requireProof || now != null))
                            throw StepFailure(if (now == null) "The result of this step could not be checked (no screenshot here)."
                                else "After this step the screen does not look the way it did when this was learned.", acted = true)
                        unchecked = now == null && !nextReady && driver.visionBlocked()
                        if (unchecked) {
                            SpeedLog.setScreen(SpeedLog.Screen.SECURE)
                            onSecureScreen?.invoke()
                        }
                    }
                }
                onEvent(StepEvent.Done(idx, if (unchecked) "$note (unverified)" else note))
            } catch (e: CancellationException) {
                throw e
            } catch (e: StepFailure) {
                if (e is HandOver) {
                    SpeedLog.setScreen(SpeedLog.Screen.SECURE)
                    onSecureScreen?.invoke()
                }
                val following = steps.getOrNull(idx + 1)?.let { InputTemplate.apply(it, vars) }?.target
                if (e is HandOver && userDidStep(e, InputTemplate.apply(raw, vars).expect, following)) {
                    onEvent(StepEvent.Done(idx, "done by you (unverified)"))
                    idx++
                    continue
                }
                onEvent(StepEvent.Failed(idx, e.message ?: "Step failed", e.acted))
                if (e !is ScreenUnreadable && e !is HandOver && (errorPolicy == "continue" || errorPolicy == "skip_next")) {   // F1: an unreadable screen is never "skipped": the next step would fail the same way
                    if (errorPolicy == "skip_next") skipNextOnFalse = true
                    idx++
                    continue
                }
                onEvent(StepEvent.Finished)
                return "Step ${idx + 1} (${step.type.label}) failed: ${e.message}"
            }
            idx++
        }
        onEvent(StepEvent.Finished)
        return null
    }

    /**
     * F24: after a hand-over, waits for the user and returns true only when the tree shows the expected next screen (the step's
     * expected text, or the next step's target). With nothing to check, or when it is already there, the run stops instead.
     */
    private suspend fun userDidStep(e: HandOver, expect: String?, next: com.vani.app.data.Target?): Boolean {
        val named = next?.takeIf { !it.viewId.isNullOrBlank() || !it.text.isNullOrBlank() || !it.contentDesc.isNullOrBlank() }
        if (expect.isNullOrBlank() && named == null) return false
        suspend fun there(root: UiNode): Boolean =
            if (!expect.isNullOrBlank()) Expect.holds(root, expect, driver.screenSize())
            else SecureScreen.find(root, named!!, driver.screenSize()) != null
        val start = driver.root()
        if (start != null && there(start)) return false
        val before = start?.signature()
        driver.tellUser(e.message.orEmpty().removePrefix("FAILED: "))
        return waitFor(SecureScreen.WAIT_MS) {
            val root = driver.root()
            if (root != null && root.signature() != before && there(root)) true else null
        } != null
    }

    /** IF conditions: "text" = visible on screen, "!text" = not visible, "name=value" = variable check. */
    private suspend fun conditionHolds(cond: String, vars: Map<String, String>): Boolean {
        val c = cond.trim()
        if (c.isEmpty()) return false
        if (c.contains('=') && !c.startsWith("!")) {
            val (k, v) = c.split("=", limit = 2).map { it.trim() }
            return vars[k] == v
        }
        val neg = c.startsWith("!")
        val q = c.removePrefix("!").trim()
        val root = driver.root()
        val visible = root != null && root.walk().any { n -> (n.text?.contains(q, true) == true) || (n.contentDesc?.contains(q, true) == true) }
        return if (neg) !visible else visible
    }

    /** Runs one step and logs how long it took (type and result only, never values). Filter logcat for "VaniTiming". */
    suspend fun runStep(
        step: Step,
        vars: MutableMap<String, String> = mutableMapOf(),
        onSetSkipNext: (Boolean) -> Unit = {},
        onSetErrorPolicy: (String) -> Unit = {},
    ): String {
        val t0 = System.nanoTime()
        var ok = false
        var verdict = "FAILED"
        SpeedLog.nextStep()
        SpeedLog.setScreen(screenKind())
        try {
            return runStepUntimed(step, vars, onSetSkipNext, onSetErrorPolicy).also { if (zoomWanted) repairZoom(doubleTap = step.type != StepType.SET_TEXT) }.let { r -> zoomNote?.let { zoomNote = null; "$r ($it)" } ?: r }.also { ok = true; verdict = verdictOf(it) }
        } catch (e: ScreenUnreadable) {
            if (e.vaniInFront) SpeedLog.setScreen(SpeedLog.Screen.OWN)
            throw e
        } finally {
            awaited = null
            val ms = (System.nanoTime() - t0) / 1_000_000
            SpeedLog.record(SpeedLog.Stage.TOTAL, ms, verdict)
            println("VaniTiming step=${step.type} ms=$ms ok=$ok strict=$strict lane=${laneProfile?.label ?: "default"}")
        }
    }

    private suspend fun runStepUntimed(
        step: Step,
        vars: MutableMap<String, String>,
        onSetSkipNext: (Boolean) -> Unit,
        onSetErrorPolicy: (String) -> Unit,
    ): String {
        var last = "unknown error"
        var acted = false
        if (ScreenReadiness.needsScreen(step.type)) SpeedLog.measure(SpeedLog.Stage.PREFLIGHT) { requireReadableScreen() }   // F1: Vani in front: fail now, before any retry or wait
        // F19/F24: secure screens are hard-locked to Always Slow; never run a Fast step on a known secure screen.
        if (laneProfile?.fast == true && ScreenReadiness.needsScreen(step.type)) {
            val pkg = driver.currentPackage()
            if (!pkg.isNullOrBlank() && VisionState.known(pkg) == true) {
                SpeedLog.setScreen(SpeedLog.Screen.SECURE)
                onSecureScreen?.invoke()
                throw StepFailure("Secure screen detected; Fast lane is locked off here", acted = false)
            }
        }
        if (ScreenReadiness.needsScreen(step.type)) ScreenRules.onSight(driver)
        zoomWanted = ScreenRules.zoomAfter(step)
        if (zoomWanted) noteNormalZoom()
        alreadyDone(step)?.let { return AlreadyDone.PREFIX + it }
        awaited = nextUp?.takeIf { t ->
            step.type in NEXT_AWARE && (!t.viewId.isNullOrBlank() || !t.text.isNullOrBlank() || !t.contentDesc.isNullOrBlank()) &&
                driver.root()?.let { NodeFinder.find(it, t, driver.screenSize(), allowPosition = false) } == null
        }
        repeat(step.retries.coerceAtLeast(0) + 1) { attempt ->
            currentCoroutineContext().ensureActive()
            try { return attemptStep(step, vars, onSetSkipNext, onSetErrorPolicy) } catch (e: ScreenUnreadable) { throw e } catch (e: HandOver) { throw e } catch (e: StepFailure) { last = e.message ?: last; acted = e.acted }
            if (acted) throw StepFailure(last, true)   // the tap/swipe/back already happened: repeating it would double-tap or go back twice
            // A pop-up or screen the user wrote an "ON <text> => TAP <label>" rule for is dealt with, then the same step runs again at once.
            if (ScreenReadiness.needsScreen(step.type) && ScreenRules.handle(driver)) {
                try { return attemptStep(step, vars, onSetSkipNext, onSetErrorPolicy) } catch (e: ScreenUnreadable) { throw e } catch (e: HandOver) { throw e } catch (e: StepFailure) { last = e.message ?: last; acted = e.acted }
                if (acted) throw StepFailure(last, true)
            }
            if (attempt < step.retries) react(400)
        }
        // Renamed or moved element: use the same one Vani has seen before in this app, and save the repair.
        if (!last.startsWith("AMBIGUOUS") && !last.startsWith("FAILED")) SelfHeal.heal(driver, step, strict)?.let { return it }
        // Self-healing attempt: if targeting a missing node, search by label across all screen text
        val t = step.target
        val label = t?.text?.takeIf { it.isNotBlank() } ?: t?.contentDesc?.takeIf { it.isNotBlank() }
        // Strict (Live) mode never takes this substring fallback: locate() already searched exact, partial and OCR matches, and this would just pick the first hit.
        if (label != null && !strict && !last.startsWith("AMBIGUOUS") && !last.startsWith("FAILED")) {   // FAILED = the last-moment hit test refused: do not tap it another way
            val root = driver.root()
            val match = root?.walk()?.firstOrNull { n ->
                n.visible && n.bounds.area > 0 && ((n.text?.contains(label, true) == true) || (n.contentDesc?.contains(label, true) == true))
            }
            if (match != null) {
                val ok = when (step.type) {
                    StepType.TAP -> match.click() || driver.tapAt(match.bounds.cx, match.bounds.cy)
                    StepType.LONG_PRESS -> match.longClick() || driver.longPressAt(match.bounds.cx, match.bounds.cy)
                    else -> false
                }
                if (ok) return "${step.type.label} via self-healing fallback"
            }
        }
        throw StepFailure(last)
    }

    /** F18: the result word logged for a finished step. A tap that "did not visibly change" the screen is UNCONFIRMED, never CONFIRMED. */
    private fun verdictOf(result: String): String =
        if (result.contains("NOT confirmed", true) || result.contains("did not visibly change", true)) "UNCONFIRMED" else "CONFIRMED"

    /** F18: native / web / secure for the screen field of the timing lines. "own" is set when the step fails with ScreenUnreadable. */
    private suspend fun screenKind(): String = runCatching {
        val rawPkg = driver.currentPackage() ?: ""
        if (rawPkg.isNotBlank() && VisionState.known(rawPkg) == true) return SpeedLog.Screen.SECURE
        val pkg = rawPkg.lowercase()
        if (ScreenIndex.hasWebView || listOf("chrome", "browser", "firefox", "brave", "edge", "opera", "webview").any { pkg.contains(it) }) SpeedLog.Screen.WEB else SpeedLog.Screen.NATIVE
    }.getOrDefault(SpeedLog.Screen.NATIVE)

    /** F15: why [step] needs nothing doing, or null to run it. Only LAUNCH, OPEN_URL, toggles and ENTER_PIN can say yes. */
    private suspend fun alreadyDone(step: Step): String? = when (step.type) {
        StepType.LAUNCH -> step.value?.takeIf { !it.startsWith("shortcut:") && !driver.ownAppInFront() && driver.currentPackage() == it }
            ?.let { "$it is already open." }
        StepType.OPEN_URL -> step.value?.takeIf { url ->
            val pkg = driver.currentPackage()
            !driver.ownAppInFront() && (step.appPkg.isNullOrBlank() || step.appPkg == pkg) && AlreadyDone.urlOpen(driver.root(), url)
        }?.let { "$it is already open, so the page was not reloaded." }
        StepType.TAP -> if (step.mode.equals("double", true)) null else step.toggleOn?.let { switchDone(step, it) } ?: wordDone(step)
        StepType.ENTER_PIN -> pinDone()
        else -> null
    }

    private suspend fun switchDone(step: Step, want: Boolean): String? {
        var on: Boolean? = null
        waitForScreen(step.timeoutMs) { root -> on = AlreadyDone.switchState(root, step.target, driver.screenSize()); on }
        // Tapping a switch whose state is unknown could undo it.
        val now = on ?: throw StepFailure("FAILED: the switch could not be read, so it was not tapped (it may already be ${if (want) "ON" else "OFF"}).")
        return if (now == want) "the switch is already ${if (want) "ON" else "OFF"}. Nothing was tapped." else null
    }

    /** "Unlock editor" when the screen offers only "Lock editor". Also stops the substring match tapping "Unlock" for "Lock". */
    private suspend fun wordDone(step: Step): String? {
        val label = AlreadyDone.label(step)
        if (label.isBlank() || ToggleState.wordState(driver.root(), label, driver.screenSize()) == null) return null
        settleWait(900)
        val seen = waitFor(minOf(step.timeoutMs, 2500L)) {
            ToggleState.wordState(driver.root(), label, driver.screenSize())?.takeIf { it.offersAsked || it.offersOppositeSame != null }
        } ?: return null
        return if (seen.offersAsked) null
        else "the screen offers \"${seen.offersOppositeSame}\", so it is already ${seen.done}. Nothing was tapped."
    }

    /** Past the PIN screen: the next step's target is there and nothing is waiting for a PIN. */
    private suspend fun pinDone(): String? {
        val next = nextUp ?: return null
        var seen = 0
        repeat(3) {
            val root = driver.root() ?: return null
            if (AlreadyDone.passwordField(root) || AlreadyDone.pinWords(root) || !AlreadyDone.visible(root, next, driver.screenSize())) return null
            // A keypad whose next step is its own OK key is still the PIN screen, whatever it is titled.
            if (AlreadyDone.keypadWithOk(root, next)) return null
            seen++
            driver.pause(200)
        }
        return if (seen == 3) "no PIN is being asked for and the next step is ready. The PIN was not typed." else null
    }

    private fun hasVisibleLoader(root: UiNode?): Boolean {
        if (root == null) return false
        return root.walk().any { n ->
            if (!n.visible || n.bounds.area <= 0) return false
            val cls = n.className?.substringAfterLast('.') ?: ""
            if (cls.contains("Seek", true) || cls.contains("Slider", true)) return false
            if (cls.contains("ProgressBar", true)) return true
            if (!n.editable && !n.clickable) {
                val l = (n.text ?: n.contentDesc ?: "").trim().lowercase()
                if (l == "loading" || l == "loading..." || l == "please wait" || l == "please wait..." || l == "searching..." || l == "fetching...") return true
            }
            false
        }
    }

    /** F16: UI-event-quiet window. Continue once no UI event has arrived for this long (and the tree is stable). */
    private val quietMs: Long = 90
    /** F19: active poll step, quiet window and stable window driven by [laneProfile] when present. */
    private val effectivePollMs: Long get() = laneProfile?.pollMs ?: minOf(pollMs, 35L)
    private val effectiveQuietMs: Long get() = laneProfile?.settleQuietMs ?: quietMs
    private val effectiveSettleStableMs: Long get() = laneProfile?.settleStableMs ?: settleStableMs
    /** F16: set when the last settleWait had to extend its allowance for a loader, so it can be reported. */
    @Volatile var lastSettleNote: String? = null
        private set

    /**
     * A pause after an action that ends as soon as the screen has reported a change and then been still for a moment.
     * [maxMs] is only the ceiling, for when nothing is reported (or the phone gives no events): then it pauses as before.
     */
    private suspend fun react(maxMs: Long) {
        val began = System.currentTimeMillis()
        val cap = if (driver.turbo) maxOf(maxMs / 5, 20L) else maxOf(maxMs * 7 / 10, 20L)
        var waited = 0L
        while (waited < cap) {
            currentCoroutineContext().ensureActive()
            val ev = driver.lastUiEventMs()
            if (ev >= began - REACT_SLACK_MS && System.currentTimeMillis() - ev >= REACT_QUIET_MS) return
            driver.pause(10); waited += 10
        }
    }

    private suspend fun settleWait(maxMs: Long = 900) {
        val cap = when {
            laneProfile == null -> maxMs
            maxMs <= 900L -> minOf(maxMs, laneProfile.settleMaxMs)
            laneProfile.fast -> minOf(maxMs, laneProfile.settleMaxMs * 2)
            else -> maxMs
        }
        val t0 = System.nanoTime()
        try { settleWaitImpl(cap) } finally { SpeedLog.record(SpeedLog.Stage.WAIT, (System.nanoTime() - t0) / 1_000_000, lastSettleNote?.let { "LOADER" }) }
    }

    private suspend fun settleWaitImpl(maxMs: Long) {
        lastSettleNote = null
        if (driver.turbo && maxMs <= 900) return   // turbo steps: act on the next step at once (explicit Wait-until timeouts still apply)
        var curRoot = driver.root()
        var prev = curRoot?.signature()
        var prevEv = driver.lastUiEventMs()
        val eventsWork = prevEv > 0L   // driver exposes UI events: use the lane's quiet window instead of a fixed stable time
        var sawLoader = hasVisibleLoader(curRoot)
        var stable = 0L
        var elapsed = 0L
        var seenAt: Bounds? = null; var held = 0
        val step = effectivePollMs
        val targetQuiet = effectiveQuietMs
        val targetStable = effectiveSettleStableMs
        while (elapsed < (if (sawLoader) maxOf(maxMs, 3500L) else maxMs)) {
            currentCoroutineContext().ensureActive()
            driver.pause(step)
            elapsed += step
            curRoot = driver.root()
            val loading = hasVisibleLoader(curRoot)
            if (loading) sawLoader = true
            val cur = curRoot?.signature()
            val curEv = driver.lastUiEventMs()
            // The next thing to act on has appeared and stopped moving: no need to wait for ads or animations elsewhere.
            awaited?.let { t ->
                val at = curRoot?.let { NodeFinder.find(it, t, driver.screenSize(), allowPosition = false) }?.node?.bounds
                held = if (at != null && at == seenAt) held + 1 else 0
                seenAt = at
                if (held >= 2) return
            }
            if (!loading && cur == prev && curEv == prevEv) {
                stable += step
                val quiet = if (eventsWork) (System.currentTimeMillis() - curEv) >= targetQuiet && stable >= step else stable >= targetStable
                if (quiet) { if (sawLoader) lastSettleNote = "waited ${elapsed} ms for a loader"; return }
            } else {
                stable = 0L
                prev = cur
                prevEv = curEv
            }
        }
        if (sawLoader) lastSettleNote = "loader still visible after ${elapsed} ms"
    }

    private suspend fun attemptStep(
        step: Step,
        vars: MutableMap<String, String>,
        onSetSkipNext: (Boolean) -> Unit,
        onSetErrorPolicy: (String) -> Unit,
    ): String = when (step.type) {
        StepType.LAUNCH -> {
            val pkg = step.value ?: throw StepFailure("No package given")
            if (pkg.startsWith("shortcut:")) {
                if (!driver.launch(pkg)) throw StepFailure("Could not open this app shortcut. Add the shortcut again.")
                settleWait()
                "Opened shortcut"
            } else {
                if (!driver.launch(pkg)) throw StepFailure("Could not launch $pkg (not installed or has no launcher activity)")
                val first = minOf(step.timeoutMs, 2500L)
                val up = waitFor(first) { driver.currentPackage() == pkg } != null ||
                    (driver.launchAlt(pkg) && waitFor(maxOf(step.timeoutMs - first, 3000L)) { driver.currentPackage() == pkg } != null)
                if (!up) throw StepFailure("$pkg did not come to the foreground (tried two ways). Tell the user it did not open; do not claim success.")
                if (step.mode != "nosettle") settleWait()   // nosettle: plain "open X" needs no wait for the UI to go still
                "Opened $pkg"
            }
        }
        StepType.TAP, StepType.LONG_PRESS, StepType.HOLD -> {
            var m = SpeedLog.measure(SpeedLog.Stage.RESOLVE) { locate(step) }
            // If a non-input target is hidden behind an open soft keyboard, dismiss the keyboard first and re-locate so the tap never hits a key.
            val kbTop = driver.keyboardTop()
            val (_, sh) = driver.screenSize()
            val named = !step.target?.text.isNullOrBlank() || !step.target?.contentDesc.isNullOrBlank() || !step.target?.viewId.isNullOrBlank()
            if (named && kbTop < sh && m.y >= kbTop && m.node?.editable != true) {
                if (driver.back()) {
                    react(350)
                    m = runCatching { locate(step) }.getOrDefault(m)
                }
            }
            onResolved?.invoke(step, m)
            val rootNow = SpeedLog.measure(SpeedLog.Stage.TREE_READ) { driver.root() }   // F10: the screen as it is right now: the hit test and the "before" fingerprint use this one read
            val before = rootNow?.signature()
            val pkgBefore = driver.currentPackage()
            val kbBefore = driver.keyboardTop()
            val isDouble = step.type == StepType.TAP && step.mode.equals("double", true)
            val isWebUi = ScreenIndex.hasWebView || (pkgBefore ?: "").lowercase().let {
                it.contains("chrome") || it.contains("browser") || it.contains("firefox") || it.contains("brave") || it.contains("edge") || it.contains("opera") || it.contains("webview")
            }
            val screen = driver.screenSize()
            val (ax, ay) = TapPlan.aim(rootNow, m, screen, kbBefore)
            SpeedLog.measure(SpeedLog.Stage.HIT_TEST, { r: String? -> if (r != null) "BLOCKED" else null }) { TapPlan.hitTest(rootNow, step.target, m, ax, ay, screen) }?.let { throw StepFailure(it) }
            val tGesture = System.nanoTime()
            val nodeFirst = step.type == StepType.TAP && !isDouble && TapPlan.method(isWebUi, m) == TapPlan.Method.NODE_CLICK
            var viaNodeFirst = false
            var usedNodeClick = false
            val ok = when {
                isDouble -> driver.doubleTapAt(ax, ay)
                step.type == StepType.TAP -> {
                    val (w, h) = screen
                    val node = m.node?.takeIf { it.bounds.r > it.bounds.l }
                    val onScreen = ax in 1 until w && ay in 1 until h
                    if (nodeFirst && node != null && node.click()) { viaNodeFirst = true; usedNodeClick = true; true }
                    else if (onScreen) {
                        if (driver.tapAt(ax, ay)) true
                        else { usedNodeClick = true; node?.click() ?: false }
                    } else { usedNodeClick = true; node?.click() ?: false }
                }
                step.type == StepType.LONG_PRESS -> {
                    val (w, h) = screen
                    val onScreen = ax in 1 until w && ay in 1 until h
                    if (onScreen) driver.longPressAt(ax, ay) || (m.node?.longClick() ?: false)
                    else (m.node?.longClick() ?: false) || driver.longPressAt(ax, ay)
                }
                step.type == StepType.HOLD -> driver.holdAt(ax, ay, step.holdMs.coerceIn(200, 10_000)) || (m.node?.longClick() ?: false)
                else -> false
            }
            SpeedLog.record(SpeedLog.Stage.GESTURE, (System.nanoTime() - tGesture) / 1_000_000, if (ok) null else "FAILED")
            if (!ok) throw StepFailure("The system rejected the ${step.type.label.lowercase()} at ($ax, $ay)")
            lastTap = m.x to m.y
            val cheapFast = laneProfile?.cheapVerify == true
            val checkLimit = minOf(step.timeoutMs, laneProfile?.stepTimeoutMs ?: 1500L)
            val webNoEffect = laneProfile?.webNoEffectMs ?: 700L
            // Fast lane never retries inside the lane; any no-effect stops and downshifts to Slow instead.
            val canEscalateTap = !cheapFast && !isWebUi && !isDouble && step.type == StepType.TAP && !usedNodeClick && m.node != null && (m.how != "position" || m.node.clickable)
            val canEscalateHold = !cheapFast && !isWebUi && (step.type == StepType.LONG_PRESS || step.type == StepType.HOLD) && m.node != null && (m.how != "position" || m.node.longClickable)
            fun moved(now: UiNode?) = now?.signature() != before
            // Web pages get one short look. A page that is still sending UI events gets more time (in Slow).
            val firstLook = when {
                isWebUi -> minOf(checkLimit, webNoEffect)
                canEscalateTap || canEscalateHold || viaNodeFirst -> minOf(checkLimit, 850L)
                else -> checkLimit
            }
            val tVerify = System.nanoTime()
            val evBefore = driver.lastUiEventMs()
            var changed = waitFor(firstLook) {
                moved(driver.root()) || driver.currentPackage() != pkgBefore || driver.keyboardTop() != kbBefore
            }
            if (changed == null && !cheapFast && isWebUi && driver.lastUiEventMs() != evBefore) {
                // On browsers/WebViews, wait longer for the real touch to render instead of firing a second ACTION_CLICK/LONG_CLICK on a parent link.
                changed = waitFor(minOf(checkLimit, 900L)) { moved(driver.root()) || driver.currentPackage() != pkgBefore || driver.keyboardTop() != kbBefore }
            }
            // Escalation ladder: on native apps (Slow lane / Live mode), if a coordinate tap/hold had no effect, try accessibility action once.
            if (changed == null && canEscalateTap && driver.lastUiEventMs() == evBefore) {
                if (m.node!!.click()) {
                    changed = waitFor(minOf(checkLimit, 900L)) { driver.root()?.signature() != before || driver.currentPackage() != pkgBefore || driver.keyboardTop() != kbBefore }
                }
            } else if (changed == null && !cheapFast && viaNodeFirst && driver.lastUiEventMs() == evBefore && ax in 1 until screen.first && ay in 1 until screen.second) {
                // The node's own click was accepted but nothing happened (it can land on a wrong ancestor): one real finger tap.
                if (driver.tapAt(ax, ay)) {
                    changed = waitFor(minOf(checkLimit, 900L)) { driver.root()?.signature() != before || driver.currentPackage() != pkgBefore || driver.keyboardTop() != kbBefore }
                }
            } else if (changed == null && canEscalateHold) {
                if (m.node!!.longClick()) {
                    changed = waitFor(minOf(checkLimit, 900L)) { driver.root()?.signature() != before || driver.currentPackage() != pkgBefore || driver.keyboardTop() != kbBefore }
                }
            }
            SpeedLog.record(SpeedLog.Stage.VERIFY, (System.nanoTime() - tVerify) / 1_000_000, if (changed != null) "CONFIRMED" else "UNCONFIRMED")
            if (changed == null && failOnNoEffect) throw StepFailure("${step.type.label} on ${step.target?.describe()} had no visible effect", acted = true)
            // F19: in Fast lane, if the expected app/text postcondition is already rendered, skip the extra trailing settle wait.
            val fastPostAlreadyMet = cheapFast && changed != null && step.toggleOn == null &&
                (!step.pkgAfter.isNullOrBlank() || !step.expect.isNullOrBlank()) &&
                (step.pkgAfter.isNullOrBlank() || driver.currentPackage() == step.pkgAfter) &&
                (step.expect.isNullOrBlank() || Expect.holds(driver.root(), step.expect, screen))
            if (changed != null && !fastPostAlreadyMet) settleWait()
            val wantOn = step.toggleOn
            if (wantOn != null && !isDouble && step.type == StepType.TAP &&
                waitFor(800) { AlreadyDone.switchState(driver.root(), step.target, screen) == wantOn } == null)
                throw StepFailure("The switch did not end up ${if (wantOn) "ON" else "OFF"} after the tap.", acted = true)
            val lbl = if (isDouble) "Double-tap" else step.type.label
            "$lbl on ${Guards.labelOf(m.node)} via ${m.how}" + if (changed == null) " (screen did not visibly change - NOT confirmed: do not tell the user it worked; check the attached screen or try another element/tap_coordinates)" else ""
        }
        StepType.IF, StepType.ELSE, StepType.END_IF, StepType.LOOP, StepType.END_LOOP, StepType.END, StepType.SET_VAR -> "Control step"
        StepType.SUBMIT -> {
            val before = driver.root()?.signature(); val pkgBefore = driver.currentPackage(); val kbBefore = driver.keyboardTop()
            if (!driver.submit()) throw StepFailure("Could not press Enter/Search (no focused field or search button found)")
            var changed = waitFor(minOf(step.timeoutMs, 1000)) { driver.root()?.signature() != before || driver.currentPackage() != pkgBefore || driver.keyboardTop() != kbBefore }
            if (changed == null && laneProfile?.fast != true && driver.submitFallback()) {
                changed = waitFor(minOf(step.timeoutMs, 1200)) { driver.root()?.signature() != before || driver.currentPackage() != pkgBefore || driver.keyboardTop() != kbBefore }
            }
            if (changed == null) throw StepFailure("Enter/Search had no visible effect", acted = true)
            settleWait(if (laneProfile?.fast == true) 600L else 2200L)
            "Pressed Enter/Search"
        }
        StepType.OPEN_URL -> {
            val url = step.value?.takeIf { it.isNotBlank() } ?: throw StepFailure("Open URL needs an address")
            val before = driver.root()?.signature(); val pkgBefore = driver.currentPackage(); val evBefore = driver.lastUiEventMs()
            val wanted = step.appPkg?.takeIf { it.isNotBlank() }
            if (!driver.openUrl(url, wanted)) throw StepFailure(if (wanted != null) "$wanted could not open $url directly. Open that app with launch_app and search inside it; do not use another app." else "No app could open $url")
            val changed = waitFor(minOf(step.timeoutMs, 3000)) {
                driver.currentPackage() != pkgBefore || driver.root()?.signature() != before || (evBefore > 0L && driver.lastUiEventMs() != evBefore)
            }
            val notInFront = wanted != null && waitFor(3000L) { driver.currentPackage() == wanted } == null
            val hidden = notInFront && driver.screenCovered()
            if (notInFront && !hidden) throw StepFailure("The link did not open in $wanted. Do not claim success.", acted = true)
            if (changed != null && step.mode != "nosettle") settleWait(if (laneProfile?.fast == true) 600L else 2200L)
            val curPkg = (driver.currentPackage() ?: "").lowercase()
            val inBrowser = curPkg.contains("chrome") || curPkg.contains("browser") || curPkg.contains("firefox") || curPkg.contains("brave") || curPkg.contains("edge") || curPkg.contains("opera")
            if (changed == null && !inBrowser && failOnNoEffect) throw StepFailure("Opening $url had no visible effect", acted = true)
            when {
                hidden -> "UNCONFIRMED: sent $url to $wanted, but one of Vani's own screens (file manager or Blackout) is covering the display, so I cannot see whether it loaded. Do NOT open it again. Tell the user, and offer to close the cover."
                changed != null -> "Opened $url"
                inBrowser -> "Opened $url in browser (still loading; do NOT call open_url or web_search again — wait_until settled and inspect the attached screen)"
                else -> "Opened $url (screen did not visibly change - NOT confirmed: do not tell the user it opened; check the attached screen)"
            }
        }
        StepType.WEB_SEARCH -> {
            val q = step.value?.takeIf { it.isNotBlank() } ?: throw StepFailure("Web search needs a query")
            val before = driver.root()?.signature(); val pkgBefore = driver.currentPackage(); val evBefore = driver.lastUiEventMs()
            if (!driver.webSearch(q, step.appPkg)) throw StepFailure("No browser could run the search")
            val changed = waitFor(minOf(step.timeoutMs, 3000)) {
                driver.currentPackage() != pkgBefore || driver.root()?.signature() != before || (evBefore > 0L && driver.lastUiEventMs() != evBefore)
            }
            if (changed != null && step.mode != "nosettle") settleWait(2200)
            val curPkg = (driver.currentPackage() ?: "").lowercase()
            val inBrowser = curPkg.contains("chrome") || curPkg.contains("browser") || curPkg.contains("firefox") || curPkg.contains("brave") || curPkg.contains("edge") || curPkg.contains("opera")
            if (changed == null && !inBrowser && failOnNoEffect) throw StepFailure("Web search for \"$q\" had no visible effect", acted = true)
            when {
                changed != null -> "Searched the web for \"$q\""
                inBrowser -> "Searched the web for \"$q\" in browser (still loading; do NOT search again — wait_until settled and read ONLY visible results)"
                else -> "Searched the web for \"$q\" (screen did not visibly change - NOT confirmed: do not invent search results; check the attached screen)"
            }
        }
        StepType.SET_TEXT -> {
            val value = step.value ?: ""
            val append = step.mode.equals("append", true)
            var used: UiNode? = null
            var tappedFocus = false
            var activatedWrapper = false
            var ambiguousFields: String? = null
            var barRefused = false
            var barWasFocused = false
            val barRequested = Guards.AddressBar.requested(step.target)
            val hasExplicitTarget = step.target.isSet()
            val hasSemanticTarget = step.target != null && (!step.target.viewId.isNullOrBlank() || !step.target.text.isNullOrBlank() || !step.target.contentDesc.isNullOrBlank())
            val maxWait = if (laneProfile?.fast == true) minOf(step.timeoutMs, laneProfile.stepTimeoutMs) else maxOf(step.timeoutMs, 4000)
            if (hasExplicitTarget && !hasSemanticTarget && step.target != checkedElement && driver.visionBlocked())
                throw HandOver("A remembered position is never used for typing here.")
            var polls = 0
            var refitted = false
            // Re-find, focus, set (with clipboard-paste fallback for React/WebView forms) and verify non-hint readback on every poll.
            val emptyReads = ScreenReadiness.NullStreak()
            val ok = waitFor(maxWait) {
                val root = driver.root().also { if (emptyReads.seen(it != null, clock())) throw unreadableError() } ?: return@waitFor null
                val size = driver.screenSize()
                val allowPos = !hasSemanticTarget || (!strict && (polls * effectivePollMs) >= minOf(maxWait / 2, 2000L))
                polls++
                val byPosition = allowPos && !(hasSemanticTarget && step.target?.relX != null && driver.visionBlocked())
                val m = step.target.takeIf { it.isSet() }?.let { NodeFinder.find(root, it, size, allowPosition = byPosition) }
                var n: UiNode? = m?.node?.takeIf { it.editable }
                    ?: m?.node?.walk()?.firstOrNull { it.editable && !it.password && it.visible }
                if (n == null && hasExplicitTarget && m != null && !activatedWrapper) {
                    // Target may be a clickable search pill/wrapper that reveals an EditText once tapped.
                    activatedWrapper = true
                    barWasFocused = root.walk().any { it.focused && Guards.AddressBar.matches(it) }
                    val tapped = driver.tapAt(m.x, m.y) || (m.node?.click() ?: false)
                    if (tapped) { react(250); return@waitFor null }
                }
                // A zoom can push the field off screen: put the page back once, then look again.
                if (n == null && m == null && polls > 1 && !refitted && zoomWanted) { refitted = true; repairZoom(doubleTap = false) }
                // The address bar counts only when the step named it, never as a stand-in for a missing field.
                // A search box on a browser's start page hands its typing to the address bar once tapped.
                val barRevealed = activatedWrapper && !barWasFocused &&
                    root.walk().any { it.focused && Guards.AddressBar.matches(it) }
                val barAllowed = barRequested || barRevealed
                val namedBar = barAllowed || (n != null && m != null && (!hasSemanticTarget || m.how != "position"))
                if (n != null && Guards.AddressBar.matches(n) && !namedBar) n = null
                if (n == null && (!hasExplicitTarget || activatedWrapper || !strict)) {
                    val barFocused = root.walk().any { it.editable && it.focused && Guards.AddressBar.matches(it) }
                    // No field was named and the cursor is in the address bar: do not guess another field either.
                    if (!(barFocused && !hasExplicitTarget)) {
                        fun usable(f: UiNode) = f.editable && !f.password && (barAllowed || !Guards.AddressBar.matches(f))
                        n = if (strict) when (val c = Guards.FieldPicker.pick(root, barAllowed)) {
                            is Guards.FieldPicker.Choice.One -> c.node
                            is Guards.FieldPicker.Choice.Many -> { ambiguousFields = c.message; null }
                            Guards.FieldPicker.Choice.None -> null
                        } else root.walk().firstOrNull { usable(it) && it.focused }
                            ?: root.walk().firstOrNull { usable(it) && it.visible }
                    }
                    barRefused = n == null && !barAllowed &&
                        root.walk().any { it.editable && it.visible && Guards.AddressBar.matches(it) }
                }
                val targetNode = n ?: return@waitFor null
                if (targetNode.password) throw StepFailure("Refusing to set text in a password field")
                if (!targetNode.focused && !tappedFocus && targetNode.bounds.area > 0) {
                    tappedFocus = true
                    val c = targetNode.bounds.clip(size.first, size.second)
                    runCatching { driver.tapAt(c.cx, c.cy) }
                    react(150)
                }
                val existing = if (append && !targetNode.showingHint) (targetNode.text ?: "") else ""
                val full = existing + value
                val wantNorm = Guards.norm(full)
                val valNorm = Guards.norm(value)
                suspend fun verified(): Boolean {
                    val fresh = driver.root() ?: return false
                    val fields = fresh.walk().filter {
                        it.editable && !it.password && it.visible &&
                            (Guards.AddressBar.matches(targetNode) || !Guards.AddressBar.matches(it))
                    }.toList()
                    if (full.isEmpty()) {
                        val hit = fields.firstOrNull { it.focused }
                            ?: fields.firstOrNull { it.viewId != null && it.viewId == targetNode.viewId }
                            ?: fields.firstOrNull()
                        return hit != null && (hit.showingHint || hit.text.isNullOrEmpty())
                    }
                    return fields.any { f ->
                        if (f.showingHint) return@any false
                        val cur = Guards.norm(f.text)
                        if (cur.isEmpty()) return@any false
                        cur == wantNorm || (append && cur.contains(valNorm)) || (valNorm.length >= 2 && cur.contains(valNorm) && cur.length <= wantNorm.length + 4)
                    }
                }
                val setOk = targetNode.setText(full)
                if (setOk) {
                    react(250)
                    if (verified()) { used = targetNode; return@waitFor true }
                }
                // Fallback for JS/React/WebView inputs that ignore ACTION_SET_TEXT or silently discard it.
                if (targetNode.pasteText(full)) {
                    react(250)
                    if (verified()) { used = targetNode; return@waitFor true }
                }
                null
            } ?: throw StepFailure(ambiguousFields ?: if (barRefused) Guards.AddressBar.REFUSAL else if (hasExplicitTarget && !activatedWrapper) "Could not find editable field ${step.target?.describe()}" else "Text was not accepted by the field")
            used?.let { onResolved?.invoke(step, Match(it, it.bounds.cx, it.bounds.cy, "text field")) }
            // The user's keyboard rule, done by the phone so it does not depend on the model remembering it.
            if (com.vani.app.assistant.RuleGuard.closeKeyboard(ScreenRules.provider()) && driver.keyboardTop() < driver.screenSize().second) {
                driver.back(); react(250)
            }
            "Text set (${value.length} chars) in field ${Guards.fieldLabel(used)}, read back from the field"
        }
        StepType.ENTER_PIN -> enterPinStep(step)
        StepType.SCROLL -> scrollStep(step)
        StepType.PINCH -> pinchStep(step)
        StepType.SELECT_TEXT -> selectTextStep(step)
        StepType.GLOBAL -> {
            val a = step.value?.trim().orEmpty()
            if (!driver.global(a)) throw StepFailure("System action \"$a\" was rejected (unknown or not supported on this Android version)")
            react(600); "System action: $a"
        }
        StepType.SYSTEM -> {
            val raw = step.value?.trim().orEmpty()
            val k = raw.substringBefore('=').trim(); val v = if (raw.contains('=')) raw.substringAfter('=') else ""
            if (k.isEmpty()) throw StepFailure("SYSTEM needs key=value")
            driver.system(k, v)
        }
        StepType.SWIPE -> {
            val before = driver.root()?.signature()
            if (!driver.swipe(step.value ?: "up")) throw StepFailure("Swipe gesture was rejected")
            val changed = waitFor(minOf(step.timeoutMs, 1500L)) { driver.root()?.signature() != before }
            if (changed == null && failOnNoEffect) throw StepFailure("Swipe had no visible effect", acted = true)
            "Swiped ${step.value}" + if (changed == null) " (screen did not visibly change - NOT confirmed: do not tell the user it worked)" else ""
        }
        StepType.BACK -> {
            val before = driver.root()?.signature(); val pkg = driver.currentPackage()
            if (!driver.back()) throw StepFailure("Back was rejected")
            val changed = waitFor(minOf(step.timeoutMs, 1500L)) { driver.root()?.signature() != before || driver.currentPackage() != pkg }
            if (changed == null && failOnNoEffect) throw StepFailure("Back had no visible effect", acted = true)
            "Back" + if (changed == null) " (screen did not visibly change - NOT confirmed: do not tell the user it worked)" else ""
        }
        StepType.WAIT -> {
            val ms = step.value?.toLongOrNull() ?: throw StepFailure("Wait needs a number of milliseconds")
            driver.pause(ms.coerceIn(0, 60_000)); "Waited $ms ms"
        }
        StepType.WAIT_UNTIL -> {
            val cond = step.value?.trim().orEmpty()
            if (cond.isEmpty()) throw StepFailure("WAIT_UNTIL needs a condition or text")
            if (cond.equals("settled", true)) {
                settleWait(step.timeoutMs.coerceIn(500, 30_000))
                "UI settled"
            } else {
                val emptyReads = ScreenReadiness.NullStreak()
                val found = waitFor(step.timeoutMs.coerceIn(500, 30_000)) {
                    val root = driver.root().also { if (emptyReads.seen(it != null, clock())) throw unreadableError() } ?: return@waitFor null
                    val matched = root.walk().any { n ->
                        (n.text?.contains(cond, true) == true) || (n.contentDesc?.contains(cond, true) == true)
                    }
                    if (matched) true else null
                }
                if (found == null) throw StepFailure("Timed out waiting for \"$cond\" within ${step.timeoutMs} ms")
                vars["last_matched"] = cond
                "Found \"$cond\""
            }
        }
        StepType.IF_PRESENT -> {
            val query = step.value?.trim().orEmpty()
            awaitReadableScreen()   // F1: an unreadable screen must not look like "not present"
            val root = driver.root()
            val present = query.isNotEmpty() && root != null && root.walk().any { n ->
                (n.text?.contains(query, true) == true) || (n.contentDesc?.contains(query, true) == true)
            }
            if (!present && step.elseAction.equals("skip_next", true)) {
                onSetSkipNext(true)
            }
            "Condition \"$query\" -> $present"
        }
        StepType.ON_ERROR -> {
            val mode = step.value?.trim()?.lowercase() ?: "abort"
            if (mode !in setOf("abort", "continue", "skip_next")) throw StepFailure("ON_ERROR mode must be abort, continue, or skip_next")
            onSetErrorPolicy(mode)
            "Error policy: $mode"
        }
        StepType.AI_STEP -> {
            val goal = step.value?.trim()?.takeIf { it.isNotEmpty() } ?: throw StepFailure("AI_STEP needs a goal")
            val runner = aiStepRunner ?: throw StepFailure("AI_STEP unavailable in this context")
            val snap = driver.snapshot()
            val ok = runner(goal, snap)
            if (!ok) throw StepFailure("AI_STEP failed for goal: $goal")
            settleWait()
            "AI_STEP completed: $goal"
        }
    }

    /**
     * Enters the locally saved encrypted PIN/password without AI: works on both standard Android password fields
     * and custom UPI / banking numeric keypads (0-9 + confirm/tick), never logging or returning the secret.
     */
    private companion object {
        private val NEXT_AWARE = setOf(StepType.TAP, StepType.SUBMIT, StepType.OPEN_URL, StepType.WEB_SEARCH, StepType.LAUNCH)
        private const val REACT_SLACK_MS = 30L
        private const val REACT_QUIET_MS = 50L
        private val BROWSER_HINTS = listOf("chrome", "browser", "firefox", "brave", "edge", "opera", "webview", "duckduckgo", "vivaldi", "samsung.android.app.sbrowser")
        /** Normal text size per site, shared because a new executor is made for each AI action. */
        @Volatile private var zoomBaselines = PageZoom.Baselines()
        const val PIN_GAP_MS = 20_000L
        @Volatile var lastPinAt = 0L
    }

    private suspend fun enterPinStep(step: Step): String {
        val secret = secretProvider?.invoke()?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw StepFailure("No PIN or password is saved yet. Save one in Settings > Safety or tell Vani your PIN once.")
        val allDigits = secret.all { it.isDigit() }
        val mode = step.mode?.trim()?.lowercase().orEmpty()
        val wantNoSubmit = mode == "nosubmit"
        val wantSubmit = mode == "submit" || mode == "true"

        fun findKeypadDigit(root: UiNode, digit: Char, size: Pair<Int, Int>): UiNode? {
            val (w, h) = size
            val d = digit.toString()
            val cands = root.walk().filter { n ->
                n.visible && n.enabled && !n.editable && n.bounds.area > 0 &&
                    n.bounds.r > 0 && n.bounds.l < w && n.bounds.b > 0 && n.bounds.t < h &&
                    (n.text?.trim() == d || n.contentDesc?.trim() == d)
            }.toList()
            return cands.minWithOrNull(compareBy(
                { if (it.bounds.cy >= (h * 0.35).toInt()) 0 else 1 },
                { if (it.clickable) 0 else 1 },
                { it.bounds.area },
            ))
        }

        fun hasKeypad(root: UiNode, size: Pair<Int, Int>): Boolean {
            if (!allDigits) return false
            var count = 0
            for (ch in '0'..'9') if (findKeypadDigit(root, ch, size) != null) count++
            return count >= 5
        }

        fun findConfirmKey(root: UiNode, size: Pair<Int, Int>): UiNode? {
            val (w, h) = size
            val exactLabels = setOf("✓", "✔", "☑", "submit", "confirm", "done", "ok", "verify", "enter", "proceed", "next", "go")
            val idHints = setOf("submit", "confirm", "tick", "done", "verify", "ok", "enter")
            val live = root.walk().filter { n ->
                n.visible && n.enabled && !n.editable && n.bounds.area > 0 &&
                    n.bounds.r > 0 && n.bounds.l < w && n.bounds.b > 0 && n.bounds.t < h
            }.toList()
            val byLabel = live.filter { n ->
                val t = Guards.norm(n.text); val d = Guards.norm(n.contentDesc)
                t in exactLabels || d in exactLabels ||
                    d.contains("submit") || d.contains("confirm") || d.contains("done") || d.contains("tick")
            }
            if (byLabel.isNotEmpty()) return byLabel.minWithOrNull(compareBy({ if (it.bounds.cy >= (h * 0.45).toInt()) 0 else 1 }, { if (it.clickable) 0 else 1 }, { it.bounds.area }))
            val byId = live.filter { n ->
                val id = n.viewId?.substringAfter(":id/")?.lowercase().orEmpty()
                id.split('_').any { it in idHints } && !id.contains("delete") && !id.contains("clear") && !id.contains("back")
            }
            return byId.minWithOrNull(compareBy({ if (it.bounds.cy >= (h * 0.45).toInt()) 0 else 1 }, { if (it.clickable) 0 else 1 }, { it.bounds.area }))
        }

        val emptyReads = ScreenReadiness.NullStreak()
        val ready = waitFor(maxOf(step.timeoutMs, 4500)) {
            val root = driver.root().also { if (emptyReads.seen(it != null, clock())) throw unreadableError() } ?: return@waitFor null
            val size = driver.screenSize()
            if (hasKeypad(root, size)) return@waitFor "keypad"
            val m = step.target.takeIf { it.isSet() }?.let { NodeFinder.find(root, it, size) }
            val field = m?.node?.takeIf { it.editable }
                ?: root.walk().firstOrNull { it.editable && it.password && it.focused && it.visible }
                ?: root.walk().firstOrNull { it.editable && it.password && it.visible }
                ?: root.walk().firstOrNull { it.editable && it.focused && it.visible }
                ?: root.walk().filter { it.editable && it.visible && it.bounds.area > 0 }.toList().singleOrNull()
            if (field != null && (field.password || step.target.isSet() || AlreadyDone.pinWords(root))) "field" else null
        } ?: throw (if (driver.visionBlocked()) HandOver("No keypad or PIN field is exposed here.")
            else StepFailure("No PIN keypad or password field found on screen"))

        if (System.currentTimeMillis() - lastPinAt < PIN_GAP_MS)
            throw StepFailure("The PIN was entered a moment ago, so it was not typed again. Read the screen to see the result.", true)

        if (ready == "keypad") {
            val size = driver.screenSize()
            // F24: check every digit BEFORE the first tap, so a secure keypad is never left half typed.
            val keys = driver.root()
            if (secret.any { ch -> keys == null || findKeypadDigit(keys, ch, size) == null } && driver.visionBlocked())
                throw HandOver("Some keypad keys have no label. Nothing was typed.")
            lastPinAt = System.currentTimeMillis()
            for (ch in secret) {
                val root = driver.root()
                val key = root?.let { findKeypadDigit(it, ch, size) }
                val tapped = if (key != null) {
                    val c = key.bounds.clip(size.first, size.second)
                    driver.tapAt(c.cx, c.cy) || key.click()
                } else {
                    driver.ocrFind(ch.toString())?.let { (x, y) -> driver.tapAt(x, y) } ?: false
                }
                // acted = true: a half-typed PIN must never be retried from the start
                if (!tapped) throw StepFailure("Could not tap a PIN keypad digit. The PIN is only partly entered.", true)
                driver.pause(110)
            }
            if (!wantNoSubmit) {
                driver.pause(400)
                val r = driver.root()
                // Apps that auto-submit have already left the keypad: tapping a "confirm" now would hit the next screen.
                if (r != null && hasKeypad(r, size)) {
                    val okBtn = findConfirmKey(r, size)
                    if (okBtn != null) {
                        val c = okBtn.bounds.clip(size.first, size.second)
                        if (!(driver.tapAt(c.cx, c.cy) || okBtn.click())) driver.submit()
                    } else {
                        if (driver.visionBlocked()) throw HandOver("The PIN was typed. Press the confirm key yourself.", true)
                        driver.submit()
                    }
                    settleWait()
                }
            }
            val after = driver.root()
            val state = when {
                after == null -> "the result could not be read"
                hasKeypad(after, size) -> "the keypad is still showing"
                else -> "the keypad closed; success is not verified"
            }
            return "Typed the saved PIN on the keypad, $state"
        }

        // Standard password / PIN EditText field
        val root = driver.root() ?: throw StepFailure("The screen could not be read")
        val size = driver.screenSize()
        val m = step.target.takeIf { it.isSet() }?.let { NodeFinder.find(root, it, size) }
        val field = m?.node?.takeIf { it.editable }
            ?: root.walk().firstOrNull { it.editable && it.password && it.focused && it.visible }
            ?: root.walk().firstOrNull { it.editable && it.password && it.visible }
            ?: root.walk().firstOrNull { it.editable && it.focused && it.visible }
            ?: root.walk().firstOrNull { it.editable && it.visible && it.bounds.area > 0 }
            ?: throw StepFailure("No password or PIN field is visible")
        if (!field.focused && field.bounds.area > 0) {
            val c = field.bounds.clip(size.first, size.second)
            runCatching { driver.tapAt(c.cx, c.cy) }
            react(150)
        }
        lastPinAt = System.currentTimeMillis()
        val before = driver.root()?.signature()
        var accepted = field.setText(secret)
        if (accepted) react(200)
        val afterSet = driver.root()
        val changed = afterSet?.signature() != before || afterSet?.walk()?.any { it.editable && !it.showingHint && (it.text?.length ?: 0) >= secret.length } == true
        if (!accepted || !changed) {
            accepted = field.pasteText(secret)
            if (accepted) react(200)
        }
        if (!accepted) throw StepFailure("The PIN/password field refused the saved PIN")
        if (wantSubmit || (!wantNoSubmit && field.password)) {
            driver.pause(120)
            val r2 = driver.root()
            val okBtn = r2?.let { findConfirmKey(it, size) }
            if (okBtn != null) {
                val c = okBtn.bounds.clip(size.first, size.second)
                if (!(driver.tapAt(c.cx, c.cy) || okBtn.click())) driver.submit()
            } else {
                if (driver.visionBlocked()) throw HandOver("The PIN was typed. Press the confirm key yourself.", true)
                driver.submit()
            }
            settleWait()
        }
        return "Typed the saved PIN into the field; success is not verified"
    }

    /**
     * One real finger tap at the element's centre, like the user would do. Only when the point is off screen (or the gesture is
     * refused) the node's own click action is used: ACTION_CLICK often "succeeds" on a wrong or hidden ancestor and does nothing.
     */
    private suspend fun tapNow(m: Match): Boolean {
        val (w, h) = driver.screenSize()
        val node = m.node?.takeIf { it.bounds.r > it.bounds.l }
        val onScreen = m.x in 1 until w && m.y in 1 until h
        return if (onScreen) driver.tapAt(m.x, m.y) || (node?.click() ?: false) else (node?.click() ?: false)
    }

    /** Picks the best visible scrollable container for [dir] (or containing [target] if specified). */
    private suspend fun mainScrollable(root: UiNode, dir: String = "down", target: com.vani.app.data.Target? = null): UiNode? {
        val (w, h) = driver.screenSize()
        val scrollables = root.walk().filter { it.scrollable && it.visible && it.bounds.clip(w, h).area > 0 }.toList()
        if (target.isSet()) {
            val m = NodeFinder.find(root, target!!, w to h)
            if (m != null) {
                val containing = scrollables.filter { it.bounds.l <= m.x && m.x <= it.bounds.r && it.bounds.t <= m.y && m.y <= it.bounds.b }
                    .minByOrNull { it.bounds.area }
                if (containing != null) return containing
            }
        }
        val canDir = scrollables.filter {
            when (dir) {
                "down" -> it.canScrollDown; "up" -> it.canScrollUp
                "right" -> it.canScrollRight; "left" -> it.canScrollLeft
                else -> true
            }
        }
        val pool = canDir.ifEmpty {
            if (dir == "left" || dir == "right") {
                scrollables.filter { (it.bounds.r - it.bounds.l) >= (it.bounds.b - it.bounds.t) }.ifEmpty { scrollables }
            } else scrollables
        }
        return pool.maxByOrNull { it.bounds.clip(w, h).area }
    }

    /**
     * One scroll. Tries directional accessibility scroll first when applicable, then automatically falls back to a
     * safe-margin finger swipe (fixing WebViews, Chrome, Compose, Flutter, maps and custom lists where ACTION_SCROLL fails).
     */
    private suspend fun scrollOnce(dir: String, amount: Float?, fast: Boolean, container: com.vani.app.data.Target? = null): Boolean {
        val root0 = driver.root(); val t0 = textSet(root0)
        val moved = scrollOnceRaw(dir, amount, fast, container)
        if (!moved || root0 == null) return moved
        if (!fast) scrollSettle()   // the list is still gliding when the first change shows: taps and reads must wait until it has stopped
        // A clock, an ad rotator or a loader changes the tree without scrolling anything: nearly the same visible texts = the end of the list.
        return amount != null || !sameContent(t0, textSet(driver.root()))
    }

    private fun textSet(root: UiNode?): Set<String> =
        root?.walk()?.filter { it.visible }?.mapNotNull { (it.text ?: it.contentDesc)?.trim()?.lowercase()?.takeIf { s -> s.length in 2..80 } }?.take(300)?.toSet() ?: emptySet()

    private fun sameContent(a: Set<String>, b: Set<String>): Boolean {
        if (a.size < 4 || b.size < 4) return false   // too little text to tell (maps, canvases, video): trust the signature
        val inter = a.count { it in b }
        return inter.toDouble() / (a.size + b.size - inter) >= 0.9
    }

    /** Waits until two reads 60 ms apart agree, so the scroll animation has really ended (max [maxMs]). Uses real pauses, never the turbo shortcut. */
    private suspend fun scrollSettle(maxMs: Long = 700) {
        var prev = driver.root()?.signature(); var waited = 0L; var calm = 0
        while (waited < maxMs) {
            currentCoroutineContext().ensureActive()
            driver.pause(60); waited += 60
            val cur = driver.root()?.signature()
            if (cur == prev) { if (++calm >= 2) return } else { calm = 0; prev = cur }
        }
    }

    private suspend fun scrollOnceRaw(dir: String, amount: Float?, fast: Boolean, container: com.vani.app.data.Target? = null): Boolean {
        val root = driver.root()
        val (w, h) = driver.screenSize()
        val pkg = (driver.currentPackage() ?: "").lowercase()
        val isWebUi = ScreenIndex.hasWebView || pkg.contains("chrome") || pkg.contains("browser") || pkg.contains("firefox") || pkg.contains("brave") || pkg.contains("edge") || pkg.contains("opera") || pkg.contains("webview")
        val sc = root?.let { mainScrollable(it, dir, container) }
        val before = root?.signature()
        val fwd = dir == "down" || dir == "right"
        if (sc != null && amount == null && !fast && !isWebUi) {
            val evScroll = driver.lastUiEventMs()
            if (sc.scrollDir(dir)) {
                if (waitFor(600) { driver.root()?.signature() != before } != null) return true
                if (driver.lastUiEventMs() != evScroll) return true   // the app reacted: a swipe now would scroll twice
            }
        }
        val ignoreThinWebStrip = isWebUi && container == null && (dir == "up" || dir == "down") && sc != null && (sc.bounds.b - sc.bounds.t) < h * 0.35f
        val targetBounds = if (sc != null && !ignoreThinWebStrip) sc.bounds.clip(w, h)
        else if (container.isSet() && root != null) NodeFinder.find(root, container!!, w to h)?.node?.bounds?.clip(w, h)
        else null
        val b = targetBounds?.takeIf { (it.r - it.l) > w * 0.15f && (it.b - it.t) > h * 0.12f }
            ?: Bounds((w * 0.10).toInt(), (h * 0.18).toInt(), (w * 0.90).toInt(), (h * 0.84).toInt())
        val frac = (amount ?: if (fast) 0.86f else 0.66f).coerceIn(0.12f, 0.92f)
        // A flick by default (the driver turns this into about 70 ms + 0.2 ms per pixel); only an asked-for amount is a slow, controlled drag.
        val dur = if (fast) 110L else if (amount != null) 700L else 300L
        val kbTop = driver.keyboardTop()
        fun cl(v: Int, lo: Int, hi: Int) = v.coerceIn(lo, hi.coerceAtLeast(lo))
        val ok = if (dir == "up" || dir == "down") {
            val topSafe = maxOf(b.t + ((b.b - b.t) * 0.14).toInt(), (h * 0.18).toInt())
            val rawBot = minOf(b.b - ((b.b - b.t) * 0.10).toInt(), (h * 0.86).toInt())
            val botSafe = if (kbTop < h) minOf(rawBot, (kbTop - (h * 0.04).toInt()).coerceAtLeast(topSafe + 40)) else rawBot
            val span = ((botSafe - topSafe) * frac).toInt().coerceAtLeast((h * 0.12).toInt())
            val cy = (topSafe + botSafe) / 2
            val yLo = cl(cy - span / 2, topSafe, botSafe)
            val yHi = cl(cy + span / 2, topSafe, botSafe)
            // Keep downward finger drag (scroll up) below the top 28% of screen so pull-to-refresh isn't triggered accidentally.
            val y1 = if (fwd) yHi else maxOf(yLo, (h * 0.28).toInt().coerceAtMost(botSafe))
            val y2 = if (fwd) yLo else yHi
            driver.swipeBy(b.cx, y1, b.cx, y2, dur) || driver.swipe(if (fwd) "up" else "down", gentle = true)
        } else {
            // Stay away from Android's left/right system edge-back gesture zones (14%..86%) and above any open keyboard.
            val leftSafe = maxOf(b.l + ((b.r - b.l) * 0.08).toInt(), (w * 0.14).toInt())
            val rightSafe = minOf(b.r - ((b.r - b.l) * 0.08).toInt(), (w * 0.86).toInt())
            val span = ((rightSafe - leftSafe) * frac).toInt().coerceAtLeast((w * 0.20).toInt())
            val cx = (leftSafe + rightSafe) / 2
            val xLo = cl(cx - span / 2, leftSafe, rightSafe)
            val xHi = cl(cx + span / 2, leftSafe, rightSafe)
            val x1 = if (fwd) xHi else xLo; val x2 = if (fwd) xLo else xHi
            val safeY = if (kbTop < h) b.cy.coerceAtMost((kbTop - (h * 0.06).toInt()).coerceAtLeast((h * 0.15).toInt())) else b.cy
            driver.swipeBy(x1, safeY, x2, safeY, dur) || driver.swipe(if (fwd) "left" else "right", gentle = true)
        }
        if (!ok) throw StepFailure("Nothing could be scrolled $dir")
        if (root == null) { react(350); return true }
        return waitFor(if (fast) 700 else 1100) { driver.root()?.signature() != before } != null
    }

    private fun visibleText(root: UiNode?, q: String) = root?.walk()?.any { n -> n.visible && ((n.text?.contains(q, true) == true) || (n.contentDesc?.contains(q, true) == true)) } == true

    private suspend fun scrollStep(step: Step): String {
        val dir = (step.value ?: "down").lowercase()
        val container = if (step.mode.equals("until", true)) null else step.target
        when (step.mode?.lowercase()) {
            "top", "bottom" -> {
                val d = if (step.mode.equals("top", true)) "up" else "down"; var stuck = 0; var n = 0
                while (n < 40 && stuck < 2) { n++; if (scrollOnce(d, step.amount, true, container)) stuck = 0 else stuck++ }
                return "Reached the ${if (d == "up") "top" else "bottom"} after $n scrolls"
            }
            "until" -> {
                val q = step.target?.text?.takeIf { it.isNotBlank() } ?: step.target?.contentDesc?.takeIf { it.isNotBlank() } ?: throw StepFailure("Scroll until needs the text to look for")
                suspend fun search(d: String): String? {
                    var stuck = 0
                    for (n in 0..25) {
                        val curRoot = driver.root()
                        val sparse = curRoot == null || ScreenIndex.last.size < 6
                        if (visibleText(curRoot, q) || (laneProfile?.allowOcr != false && sparse && driver.ocrFind(q) != null)) return "Found \"$q\"" + if (n > 0) " after $n scrolls" else ""
                        if (scrollOnce(d, step.amount, false, null)) stuck = 0 else if (++stuck >= 2) break
                    }
                    return null
                }
                search(dir)?.let { return it }
                // Not that way: look back the other way (the target may be behind the start point).
                search(when (dir) { "down" -> "up"; "up" -> "down"; "left" -> "right"; else -> "left" })?.let { return it }
                throw StepFailure("Did not find \"$q\" while scrolling $dir (reached the end)")
            }
            else -> {
                val moved = scrollOnce(dir, step.amount, step.mode.equals("fast", true), container)
                val fwd = dir == "down" || dir == "right"
                val streak = ScrollGuard.note(dir, moved, System.currentTimeMillis())
                if (moved && streak >= 8) return "Scrolled $dir, but that is $streak scrolls in a row. If what you need is not visible yet, STOP scrolling and tell the user, or search for it instead."
                if (!moved && streak >= 2) return "End of the list: nothing new appeared after $streak scroll attempts $dir. Do NOT call scroll $dir again; tell the user it is the end, or scroll the other way."
                return if (moved) "Scrolled $dir" else "Already at the ${if (fwd) "end" else "start"}; nothing more to scroll $dir"
            }
        }
    }

    /**
     * F21: measured pinch. Centre on the target, fingers exactly opposite and equally far from the centre ([PinchMeasure.fit]),
     * read the scale back from known elements ([PinchMeasure.measure]; OCR text where the tree has none), judge it, and when it is off
     * send ONE corrected gesture sized from what the first really did. Never more than two gestures. Reports only what was measured.
     */
    private suspend fun pinchStep(step: Step): String {
        val root0 = driver.root() ?: throw StepFailure("No window content available")
        val (w, h) = driver.screenSize()
        val m = step.target.takeIf { it.isSet() }?.let { NodeFinder.find(root0, it, w to h) }
        val centre = m?.let { it.x to it.y } ?: mainScrollable(root0)?.let { it.bounds.cx to it.bounds.cy } ?: (w / 2 to h / 2)
        val zoomIn = !(step.value ?: "in").trim().equals("out", true)
        val spec = PinchMeasure.Spec.of(zoomIn, step.scale, step.amount)
        var g = PinchMeasure.first(spec, w, h)
        var curRoot: UiNode = root0
        var total: Double? = 1.0; var how: PinchMeasure.Reading? = null
        var tries = 0; var shift = 0; var changed = false; var blind = false
        while (true) {
            tries++
            val f = PinchMeasure.fit(centre.first, centre.second, g.r0, g.r1, w, h)
            shift = maxOf(shift, f.shiftPx)
            val before = PinchMeasure.treeItems(curRoot, w, h, f.cx, f.cy)
            var ocrBefore: List<PinchMeasure.Item>? = null; var thumbBefore: String? = null
            if (before.size < 3 && !runCatching { driver.visionBlocked() }.getOrDefault(true)) {
                ocrBefore = runCatching { PinchMeasure.nearest(PinchMeasure.ocrItems(driver.ocrLines(), w, h, f.cx, f.cy, Int.MAX_VALUE), f.cx, f.cy) }.getOrNull()
                thumbBefore = runCatching { driver.regionThumb(f.cx, f.cy) }.getOrNull()
            }
            val sigBefore = curRoot.signature()
            if (!driver.pinchRadii(f.cx, f.cy, f.r0, f.r1, 240)) throw StepFailure("The pinch gesture was rejected (needs Android 7+ and the accessibility service)")
            waitFor(650) { driver.root()?.signature() != sigBefore }
            settleWait(450)   // let the zoom animation end before measuring
            val afterRoot = driver.root()
            var reading = afterRoot?.let { PinchMeasure.measure(before, PinchMeasure.treeItems(it, w, h, f.cx, f.cy, Int.MAX_VALUE)) }
            if (reading == null && ocrBefore != null) {
                val afterOcr = runCatching { PinchMeasure.ocrItems(driver.ocrLines(), w, h, f.cx, f.cy, Int.MAX_VALUE) }.getOrNull()
                if (afterOcr != null) reading = PinchMeasure.measure(ocrBefore, afterOcr)
            }
            changed = afterRoot?.signature() != sigBefore
            if (!changed && thumbBefore != null) { val now = runCatching { driver.regionThumb(f.cx, f.cy) }.getOrNull(); if (now != null && !RegionThumb.same(thumbBefore, now)) changed = true }
            blind = !changed && thumbBefore == null && before.size < 3   // nothing here could have shown a change
            if (reading == null) { total = null; break }
            total = (total ?: 1.0) * reading.scale; how = reading
            if (tries >= 2 || PinchMeasure.judge(spec, total) == PinchMeasure.Verdict.REACHED) break
            g = PinchMeasure.correction(spec, g, reading.scale, total) ?: break
            curRoot = afterRoot ?: break
        }
        val dir = if (zoomIn) "in" else "out"
        val asked = spec.target?.let { " (asked ${PinchMeasure.fmt(it)})" } ?: ""
        val note = (if (tries > 1) ", corrected once" else "") + (if (shift > 0) ", centre moved $shift px to keep both fingers on screen" else "")
        val unsure = " - NOT confirmed: do not tell the user it worked"
        fun bad(msg: String): String = if (failOnNoEffect) throw StepFailure(msg, acted = true) else msg + unsure
        return when (PinchMeasure.judge(spec, total)) {
            PinchMeasure.Verdict.REACHED -> "Zoomed $dir ${PinchMeasure.fmt(total!!)}$asked, measured on ${how!!.describe}$note"
            PinchMeasure.Verdict.SHORT, PinchMeasure.Verdict.OVERSHOT ->
                "Zoomed $dir ${PinchMeasure.fmt(total!!)}$asked, not what was wanted$note (the app may have reached its zoom limit)$unsure"
            PinchMeasure.Verdict.NO_EFFECT -> bad("The pinch $dir had no effect: the content stayed at ${PinchMeasure.fmt(total!!)} after $tries ${if (tries == 1) "try" else "tries"} (the page is at its zoom limit: mobile pages usually cannot zoom out below 100%. Do NOT pinch again; scroll, or find the button by its text on the screen)")
            PinchMeasure.Verdict.WRONG_WAY -> bad("The pinch $dir moved the wrong way: the content changed ${PinchMeasure.fmt(total!!)}$note")
            PinchMeasure.Verdict.UNMEASURED -> when {
                changed -> "Pinched $dir; the screen changed but the zoom amount could not be measured (no steady labelled element or text)$unsure"
                blind -> "Pinched $dir; nothing on this screen can show whether it worked$unsure"
                else -> bad("The pinch $dir had no visible effect")
            }
        }
    }

    // ---- F20: page zoom guard --------------------------------------------------------------------

    /** Test hook: forget the remembered normal text sizes. */
    fun forgetZoomSizes() { zoomBaselines = PageZoom.Baselines() }

    private var zoomNote: String? = null

    /** True while the running step has a "check zoom after" rule. Nothing about zoom is looked at otherwise. */
    private var zoomWanted = false

    /** Before a step with a zoom rule: note the normal text size, so the page can be put back to exactly that. Only looks. */
    private suspend fun noteNormalZoom() {
        val pkg = driver.currentPackage() ?: return
        if (BROWSER_HINTS.none { pkg.lowercase().contains(it) }) return
        val root = driver.root() ?: return
        val (w, h) = driver.screenSize()
        val look = PageZoom.look(root, w, h); val site = PageZoom.siteKey(pkg, root)
        if (PageZoom.fault(look, zoomBaselines.get(site), h) == PageZoom.Fault.NONE) zoomBaselines.remember(site, look)
    }

    /** The typing field went missing on a step whose zoom the user asked to check. Never fails the step. */
    private suspend fun repairZoom(doubleTap: Boolean) {
        try { fixPage(doubleTap)?.let { zoomNote = it } }
        catch (e: kotlin.coroutines.cancellation.CancellationException) { throw e }
        catch (e: Exception) { /* the step's own result stands */ }
    }

    /**
     * Too big: double-tap on an empty spot, then measured pinches out. Too small: measured pinches in.
     * At most [PageZoom.MAX_TRIES] tries. Returns a note saying what happened, or null when the page was fine.
     */
    private suspend fun fixPage(doubleTap: Boolean): String? {
        val pkg = driver.currentPackage() ?: return null
        if (BROWSER_HINTS.none { pkg.lowercase().contains(it) }) return null
        val root = driver.root() ?: return null
        val (w, h) = driver.screenSize()
        var look = PageZoom.look(root, w, h)
        val site = PageZoom.siteKey(pkg, root); val normal = zoomBaselines.get(site)
        val first = PageZoom.fault(look, normal, h)
        if (first == PageZoom.Fault.NONE) { zoomBaselines.remember(site, look); return null }
        var fault = first
            for (n in 1..PageZoom.MAX_TRIES) {
                val cur = driver.root() ?: break
                val spot = if (doubleTap && n == 1 && fault == PageZoom.Fault.BIG) PageZoom.emptyPoint(cur, w, h) else null
                if (spot != null) { driver.doubleTapAt(spot.first, spot.second); settleWait(900) }
                else try {
                    val big = fault == PageZoom.Fault.BIG
                    val scale = if (big) PageZoom.scaleBack(look, normal) else PageZoom.scaleUp(look, normal, h)
                    pinchStep(Step(StepType.PINCH, value = if (big) "out" else "in", scale = scale.toFloat(), timeoutMs = 3000, retries = 0))
                } catch (e: ScreenUnreadable) { throw e } catch (e: StepFailure) { /* counts as a failed try */ }
                val after = driver.root() ?: break
                look = PageZoom.look(after, w, h)
                fault = PageZoom.fault(look, normal, h)
                if (fault == PageZoom.Fault.NONE) {
                    zoomBaselines.remember(site, look)
                    return "page zoom was reset first, $n ${if (n == 1) "try" else "tries"}"
                }
            }
        return "NOT confirmed: the page zoom is still wrong after ${PageZoom.MAX_TRIES} tries"
    }

    private suspend fun tapLabel(vararg labels: String): Boolean {
        repeat(6) {
            val root = driver.root()
            val hit = root?.walk()?.firstOrNull { n -> labels.any { l -> n.text.equals(l, true) || n.contentDesc.equals(l, true) } }
            if (hit != null && (hit.click() || driver.tapAt(hit.bounds.cx, hit.bounds.cy))) return true
            driver.pause(150)
        }
        return false
    }

    /** value: all | range:<text> | start | end | copy | cut | paste | clear. Works on inputs; on plain text it long-presses to open the selection toolbar. */
    private suspend fun selectTextStep(step: Step): String {
        val op = (step.value ?: "all").trim()
        val root = driver.root() ?: throw StepFailure("No window content available")
        val size = driver.screenSize()
        val named = step.target.takeIf { it.isSet() }?.let { NodeFinder.find(root, it, size) }
        val field = named?.node?.takeIf { it.editable } ?: root.walk().firstOrNull { it.editable && it.focused } ?: root.walk().firstOrNull { it.editable && !it.password && it.visible }
        val lower = op.lowercase()
        fun len(n: UiNode) = if (n.showingHint) 0 else (n.text?.length ?: 0)
        return when {
            lower == "copy" -> if ((field?.copy() == true) || tapLabel("Copy")) "Copied" else throw StepFailure("Nothing selected to copy")
            lower == "cut" -> if ((field?.cut() == true) || tapLabel("Cut")) "Cut" else throw StepFailure("Nothing selected to cut")
            lower == "paste" -> if ((field?.paste() == true) || tapLabel("Paste")) "Pasted" else throw StepFailure("Could not paste (no focused input)")
            lower == "clear" -> { val f = field ?: throw StepFailure("No input field to clear"); if (!f.setText("")) throw StepFailure("The field refused to be cleared"); "Cleared the field" }
            lower == "start" || lower == "end" -> { val f = field ?: throw StepFailure("No input field"); val p = if (lower == "start") 0 else len(f); if (!f.selectRange(p, p)) throw StepFailure("Cursor move was refused"); "Cursor at the $lower" }
            lower == "all" -> {
                if (field != null && field.selectRange(0, len(field))) "Selected all text in the field"
                else {
                    val t = named?.let { it.x to it.y } ?: field?.let { it.bounds.cx to it.bounds.cy } ?: throw StepFailure("Select all needs a target (text or field)")
                    driver.longPressAt(t.first, t.second); react(400)
                    if (tapLabel("Select all", "Select All")) "Selected all (via long-press toolbar)" else "Long-pressed; the selection toolbar did not offer Select all"
                }
            }
            lower.startsWith("range:") -> {
                val q = op.substring(6)
                val src = field ?: named?.node ?: throw StepFailure("Select range needs a field or a target text")
                val txt = src.text ?: ""; val at = txt.indexOf(q, ignoreCase = true)
                if (at < 0) throw StepFailure("\"$q\" is not in that text")
                if (src.editable && src.selectRange(at, at + q.length)) "Selected \"$q\""
                else {
                    val b = src.bounds; val frac = (at + q.length / 2f) / txt.length.coerceAtLeast(1)
                    driver.longPressAt((b.l + (b.r - b.l) * frac).toInt().coerceIn(b.l + 2, b.r - 2), b.cy)
                    "Long-pressed near \"$q\" to select that word; adjust the handles if the whole phrase is needed"
                }
            }
            else -> throw StepFailure("select_text op must be all, range:<text>, start, end, copy, cut, paste or clear")
        }
    }

    /** F1: fails fast instead of waiting out the whole timeout when Vani is in front. One cheap check, plus a short grace only if it says "Vani". */
    private suspend fun requireReadableScreen() {
        if (ScreenReadiness.vaniStaysInFront({ driver.ownAppInFront() }, { driver.pause(it) })) throw ScreenUnreadable(ScreenReadiness.Why.VANI_IN_FRONT)
    }

    /** F1: the reason the screen could not be read, decided at the moment the empty-read streak is over. */
    private suspend fun unreadableError(): ScreenUnreadable =
        ScreenUnreadable(if (driver.ownAppInFront()) ScreenReadiness.Why.VANI_IN_FRONT else ScreenReadiness.Why.UNREADABLE)

    /** F1: like [waitFor], but hands [check] a readable root and gives up early when the screen stays unreadable. */
    private suspend fun <T : Any> waitForScreen(timeoutMs: Long, check: suspend (UiNode) -> T?): T? {
        val emptyReads = ScreenReadiness.NullStreak()
        return waitFor(timeoutMs) {
            val root = SpeedLog.measure(SpeedLog.Stage.TREE_READ) { driver.root() }
            if (emptyReads.seen(root != null, clock())) throw unreadableError()
            if (root == null) null else check(root)
        }
    }

    /** F1: returns once a screen can be read; throws [ScreenUnreadable] if Vani is in front or nothing readable appears. */
    private suspend fun awaitReadableScreen() {
        requireReadableScreen()
        val emptyReads = ScreenReadiness.NullStreak()
        while (true) {
            currentCoroutineContext().ensureActive()
            if (driver.root() != null) return
            if (emptyReads.seen(false, clock())) throw unreadableError()
            driver.pause(effectivePollMs)
        }
    }

    /** F24: the "#number" element the caller has just re-checked on the current tree (label and bounds). */
    var checkedElement: com.vani.app.data.Target? = null

    private suspend fun locate(step: Step): Match {
        val t = step.target ?: throw StepFailure("This step has no target")
        val hasSemantic = !t.viewId.isNullOrBlank() || !t.text.isNullOrBlank() || !t.contentDesc.isNullOrBlank()
        val ocrAllowed = laneProfile?.allowOcr != false
        if (hasSemantic) {
            val readLabel = t.text?.takeIf { it.isNotBlank() } ?: t.contentDesc?.takeIf { it.isNotBlank() }
            val began = clock()
            var popupChecked = false
            val found = try {
                waitForScreen(step.timeoutMs) { root ->
                    val hit = NodeFinder.find(root, t, driver.screenSize(), allowPosition = false)
                    // Still missing after a moment: a pop-up may be covering it. Clear it now, not after the whole timeout.
                    if (hit == null && !popupChecked && clock() - began >= 700L) { popupChecked = true; ScreenRules.handle(driver) }
                    hit
                }
            } catch (e: ScreenUnreadable) {
                // F1: no readable window. A screenshot may still show the label, unless Vani itself is in front or Fast lane forbids OCR.
                if (ocrAllowed && !e.vaniInFront && readLabel != null) driver.ocrFind(readLabel)?.let { (x, y) -> return Match(null, x, y, "on-screen text (OCR)") }
                if (!e.vaniInFront && driver.visionBlocked()) throw HandOver("Nothing on it can be read.")
                throw e
            }
            found?.let { m ->
                // F24: a partial or repeated label is fine to resolve from a picture, never on a screen that blocks one.
                val root0 = driver.root()
                val unique = root0?.let { SecureScreen.find(it, t, driver.screenSize()) }
                if ((unique == null || unique.bounds != m.node?.bounds) && driver.visionBlocked())
                    throw HandOver("${t.describe()} is not one clearly labelled element here, so nothing was tapped.")
                if (strict && m.how != "position") {
                    val root = driver.root()
                    if (root != null) Guards.AmbiguityGuard.partialCandidates(root, t, driver.screenSize())
                        ?.let { throw StepFailure(Guards.AmbiguityGuard.message(t.text?.takeIf { q -> q.isNotBlank() } ?: t.contentDesc.orEmpty(), it)) }
                }
                return m
            }
            // Last resort: the text may be drawn without an accessibility node (canvas, game, web view). Skipped in Fast lane (no screenshots).
            val label = t.text?.takeIf { it.isNotBlank() } ?: t.contentDesc?.takeIf { it.isNotBlank() }
            if (ocrAllowed && label != null) driver.ocrFind(label)?.let { (x, y) -> return Match(null, x, y, "on-screen text (OCR)") }
            if (driver.visionBlocked()) throw HandOver("I could not find ${t.describe()} by its label or id.")   // F24: no remembered position either
            // Replay fallback: if a learned target's dynamic label changed (e.g. feed/video title) but coordinates were saved, use them once the screen is settled.
            if (!strict && t.relX != null && t.relY != null) {
                settleWait(1500)
                val root = driver.root()
                if (root != null) NodeFinder.find(root, t, driver.screenSize(), allowPosition = true)?.let { return it }
            }
            throw StepFailure("Could not find ${t.describe()} within ${step.timeoutMs} ms")
        }
        // F24: coordinates are a guess on a screen that cannot be seen. Only an element just re-checked on this tree passes.
        if (t != checkedElement && driver.visionBlocked()) throw HandOver("A remembered position is never tapped here.")
        // Position-only target: wait for in-flight loading/transitions to settle before tapping coordinates.
        if (!strict || softExpect) settleWait(2000)
        waitForScreen(step.timeoutMs) { root -> NodeFinder.find(root, t, driver.screenSize(), allowPosition = true) }?.let { return it }
        throw StepFailure("Could not find ${t.describe()} within ${step.timeoutMs} ms")
    }

    /** Polls [check] until it returns a non-null/true value or the timeout passes. */
    private suspend fun <T : Any> waitFor(timeoutMs: Long, check: suspend () -> T?): T? {
        var waited = 0L
        while (true) {
            currentCoroutineContext().ensureActive()
            val ev0 = driver.lastUiEventMs()
            val r = check()
            if (r != null && r != false) return r
            if (waited >= timeoutMs) return null
            // Wake as soon as the screen reports a change (min 20 ms apart), so a tap lands the moment its result has loaded.
            val st = effectivePollMs
            var slept = 0L
            while (slept < st) { driver.pause(10); slept += 10; if (slept >= 20L && ev0 > 0L && driver.lastUiEventMs() != ev0) break }
            waited += slept
        }
    }
}