package com.vani.app.data

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * F18 / F19: per-stage millisecond timers and compact per-step lines.
 *
 * One JSON line per stage, e.g.
 * `{"t":1765500000000,"run":"r12","action":42,"step":3,"stage":"verify","ms":38,"lane":"fast","screen":"web","result":"CONFIRMED"}`.
 * Lines are kept in a ring buffer (for the Settings "Speed report") and appended to `speed_log.jsonl` (for export).
 * Secrets are masked with [Redact] before anything is stored. Pure Kotlin (no Android classes), so it is unit tested on a JVM.
 */
object SpeedLog {
    object Stage {
        const val PREFLIGHT = "preflight"; const val TREE_READ = "treeRead"; const val RESOLVE = "resolve"; const val HIT_TEST = "hitTest"
        const val GESTURE = "gesture"; const val WAIT = "wait"; const val VERIFY = "verify"; const val SCREENSHOT = "screenshot"
        const val OCR = "ocr"; const val MODEL = "model"; const val TOTAL = "total"; const val RUN = "run"; const val STEP = "step"
        val ALL = listOf(PREFLIGHT, TREE_READ, RESOLVE, HIT_TEST, GESTURE, WAIT, VERIFY, SCREENSHOT, OCR, MODEL, TOTAL)
    }
    object Screen { const val NATIVE = "native"; const val WEB = "web"; const val OWN = "own"; const val SECURE = "secure" }

    @Serializable
    data class Entry(
        val t: Long,
        val run: String,
        val action: Long = 0,
        val step: Int = 0,
        val stage: String,
        val ms: Long,
        val lane: String = "n/a",
        val screen: String = Screen.NATIVE,
        val result: String? = null,
        val brain: String? = null,
        /** On `run` lines: heard text (redacted, short). On `step` lines: compact per-step summary. Never on stage lines. */
        val note: String? = null,
    )

    data class StageStat(val stage: String, val n: Int, val p50: Long, val p95: Long)

    private val json = Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = true }

    const val MAX_ENTRIES = 4000
    const val MAX_FILE_BYTES = 512 * 1024L
    const val NOTE_MAX = 80
    /** No record for this long: the next one belongs to a new run. */
    const val RUN_GAP_MS = 20_000L

    /** Replaced in tests. */
    @Volatile var clock: () -> Long = { System.currentTimeMillis() }
    @Volatile var enabled = true

    private val lock = Any()
    private val buf = ArrayDeque<Entry>()
    private var file: File? = null
    private var runCounter = 0L
    private var runId = ""
    private var lastAt = 0L
    private var action = 0L
    private var step = 0
    private var lane = "n/a"
    private var screen = Screen.NATIVE
    private var brain: String? = null

    /** Opens the log file and loads the tail of it, so the report survives an app restart. Safe to call twice. */
    fun attachFile(f: File) = synchronized(lock) {
        file = f
        if (buf.isNotEmpty()) return@synchronized
        runCatching {
            if (f.exists()) f.readLines().takeLast(MAX_ENTRIES).forEach { l ->
                runCatching { json.decodeFromString<Entry>(l) }.getOrNull()?.let { buf.addLast(it) }
            }
            buf.lastOrNull()?.let { runId = it.run; runCounter = it.run.removePrefix("r").toLongOrNull() ?: runCounter }
        }
    }

    /** Test helper and the "Clear" button of the report. */
    fun reset(deleteFile: Boolean = false) = synchronized(lock) {
        buf.clear(); runCounter = 0; runId = ""; lastAt = 0; action = 0; step = 0; lane = "n/a"; screen = Screen.NATIVE; brain = null
        if (deleteFile) runCatching { file?.delete(); File(file?.path + ".1").delete() }
    }

    /** A new request starts. [heard] is masked and shortened; [brainName] is "local" or "gemini". */
    fun beginRun(brainName: String, heard: String = "") = synchronized(lock) {
        if (!enabled) return@synchronized
        newRun(clock())
        brain = brainName; step = 0; lane = "n/a"; screen = Screen.NATIVE
        append(Entry(clock(), runId, action, 0, Stage.RUN, 0, lane, screen, null, brain, heard.takeIf { it.isNotBlank() }?.let { Redact.text(it).replace(Regex("\\s+"), " ").take(NOTE_MAX) }))
    }

    private fun newRun(now: Long) { runCounter++; runId = "r$runCounter"; action++; lastAt = now }

    fun setBrain(b: String?) = synchronized(lock) { brain = b }
    fun setLane(l: String) = synchronized(lock) { lane = l }
    fun setScreen(s: String) = synchronized(lock) { screen = s }
    fun setAction(id: Long) = synchronized(lock) { action = id }
    fun nextStep() = synchronized(lock) { step++ }
    fun currentRun(): String = synchronized(lock) { runId }

    /** F19: formats one compact per-step line, e.g. `#1 TAP fast 112ms OK`. */
    fun formatStepLine(
        stepNum: Int,
        stepType: String,
        laneName: String,
        ms: Long,
        result: String,
        downshifted: Boolean = false,
    ): String {
        val tag = if (downshifted) "fast->slow" else laneName
        return "#$stepNum $stepType $tag ${ms.coerceAtLeast(0)}ms $result"
    }

    /** F19: logs one compact line per executed step in a lane run and returns that line. */
    fun recordStep(
        actionId: Long,
        stepNum: Int,
        stepType: String,
        laneName: String,
        ms: Long,
        result: String,
        downshifted: Boolean = false,
    ): String {
        val safeMs = ms.coerceAtLeast(0)
        val tag = if (downshifted) "fast->slow" else laneName
        val summary = formatStepLine(stepNum, stepType, laneName, safeMs, result, downshifted)
        synchronized(lock) {
            if (!enabled) return summary
            val now = clock()
            if (runId.isEmpty() || now - lastAt > RUN_GAP_MS) { newRun(now); step = 0 }
            lastAt = now
            val act = if (actionId > 0L) actionId else action
            append(
                Entry(
                    t = now,
                    run = runId,
                    action = act,
                    step = stepNum,
                    stage = Stage.STEP,
                    ms = safeMs,
                    lane = tag,
                    screen = screen,
                    result = result.take(24),
                    brain = brain,
                    note = Redact.text(summary).take(NOTE_MAX),
                )
            )
        }
        return summary
    }

    /** F19: returns the compact per-step lines recorded for [run] (defaults to the current run). */
    fun stepLines(run: String = currentRun()): List<String> = synchronized(lock) {
        buf.filter { it.run == run && it.stage == Stage.STEP }.mapNotNull { it.note }
    }

    /** Records one stage. A negative [ms] is stored as 0. */
    fun record(stage: String, ms: Long, result: String? = null) = synchronized(lock) {
        if (!enabled) return@synchronized
        val now = clock()
        if (runId.isEmpty() || now - lastAt > RUN_GAP_MS) { newRun(now); step = 0 }
        lastAt = now
        append(Entry(now, runId, action, step, stage, ms.coerceAtLeast(0), lane, screen, result?.take(24), brain))
    }

    /** Times [block] and records it as [stage]; the time is recorded even when [block] throws. */
    suspend inline fun <T> measure(stage: String, resultOf: (T) -> String? = { null }, block: () -> T): T {
        val t0 = System.nanoTime()
        var res: String? = null
        try {
            val v = block()
            res = resultOf(v)
            return v
        } catch (e: Throwable) {
            res = if (e is kotlinx.coroutines.CancellationException) "CANCELLED" else "FAILED"
            throw e
        } finally {
            record(stage, (System.nanoTime() - t0) / 1_000_000, res)
        }
    }

    private fun append(e: Entry) {
        buf.addLast(e)
        while (buf.size > MAX_ENTRIES) buf.removeFirst()
        val f = file ?: return
        runCatching {
            if (f.length() > MAX_FILE_BYTES) { val old = File(f.path + ".1"); old.delete(); f.renameTo(old) }
            f.appendText(json.encodeToString(e) + "\n")
        }
    }

    /** The JSON line for [e] (what goes in the file and the export). */
    fun line(e: Entry): String = json.encodeToString(e)

    fun entries(): List<Entry> = synchronized(lock) { buf.toList() }

    /** Sum of ms per stage for one run (the "total" stage is not added into the others), the lane, the result of the last total and the brain. */
    data class RunSummary(val run: String, val sums: Map<String, Long>, val lane: String, val result: String?, val brain: String?)

    fun runSummary(run: String): RunSummary? {
        val es = entries().filter { it.run == run && it.stage != Stage.RUN && it.stage != Stage.STEP }
        if (es.isEmpty()) return null
        val sums = LinkedHashMap<String, Long>()
        for (st in Stage.ALL) { val s = es.filter { it.stage == st }.sumOf { it.ms }; if (es.any { it.stage == st }) sums[st] = s }
        return RunSummary(run, sums, es.last().lane, es.lastOrNull { it.stage == Stage.TOTAL }?.result, es.firstNotNullOfOrNull { it.brain })
    }

    /** Nearest-rank percentile of a sorted list. */
    fun percentile(sorted: List<Long>, p: Int): Long {
        if (sorted.isEmpty()) return 0
        val rank = Math.ceil(p / 100.0 * sorted.size).toInt().coerceIn(1, sorted.size)
        return sorted[rank - 1]
    }

    /** p50 and p95 per stage over the last [lastRuns] runs. */
    fun report(lastRuns: Int = 50): List<StageStat> {
        val es = entries().filter { it.stage != Stage.RUN && it.stage != Stage.STEP }
        val runs = es.map { it.run }.distinct().takeLast(lastRuns).toSet()
        val inRuns = es.filter { it.run in runs }
        return Stage.ALL.mapNotNull { st ->
            val v = inRuns.filter { it.stage == st }.map { it.ms }.sorted()
            if (v.isEmpty()) null else StageStat(st, v.size, percentile(v, 50), percentile(v, 95))
        }
    }

    /** Plain text for the Settings "Speed report". */
    fun reportText(lastRuns: Int = 50): String {
        val r = report(lastRuns)
        if (r.isEmpty()) return "No timings yet. Use Vani for a few requests, then open this again."
        val runs = entries().filter { it.stage != Stage.RUN && it.stage != Stage.STEP }.map { it.run }.distinct().takeLast(lastRuns).size
        val sb = StringBuilder("Last $runs runs (ms)\n")
        sb.append("stage".padEnd(11)).append("n".padStart(5)).append("p50".padStart(7)).append("p95".padStart(7)).append('\n')
        r.forEach { sb.append(it.stage.padEnd(11)).append(it.n.toString().padStart(5)).append(it.p50.toString().padStart(7)).append(it.p95.toString().padStart(7)).append('\n') }
        return sb.toString().trimEnd()
    }

    /** All stored lines, one JSON object per line, for export. */
    fun exportLines(): String = entries().joinToString("\n") { line(it) }
}