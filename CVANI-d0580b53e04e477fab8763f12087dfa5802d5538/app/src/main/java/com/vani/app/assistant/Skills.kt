package com.vani.app.assistant

import android.content.Context
import com.vani.app.VaniApp
import com.vani.app.data.*
import com.vani.app.executor.AlreadyDone
import com.vani.app.executor.LaneProfile
import com.vani.app.executor.ScreenDriver
import com.vani.app.executor.StepEvent
import com.vani.app.executor.StepExecutor
import kotlinx.serialization.encodeToString

object SkillStore {
    private val lock = Any()
    private fun file(c: Context) = java.io.File(c.filesDir, "live_skills.json")
    fun load(c: Context): List<SkillMeta> = synchronized(lock) { runCatching { AppJson.decodeFromString<List<SkillMeta>>(file(c).readText()) }.onFailure { keepBad(file(c)) }.getOrDefault(emptyList()) }
    private fun write(c: Context, l: List<SkillMeta>) { runCatching { file(c).writeText(AppJson.encodeToString(l)) } }
    /** [changed] = the steps were learned or edited again (score starts over); false = only renamed. */
    fun learned(c: Context, id: Long, name: String, changed: Boolean = true) = synchronized(lock) {
        val all = load(c); val old = all.firstOrNull { it.actionId == id }
        val upd = when {
            old == null -> SkillMeta(id, name, System.currentTimeMillis(), test = "untested")
            changed -> old.relearned(name)
            else -> old.copy(name = name)
        }
        write(c, all.filter { it.actionId != id } + upd)
    }
    fun get(c: Context, id: Long): SkillMeta? = load(c).firstOrNull { it.actionId == id }
    fun isDisabled(c: Context, id: Long) = get(c, id)?.grade == SkillGrade.DISABLED
    fun ran(c: Context, id: Long, ok: Boolean, ms: Long, err: String) = synchronized(lock) {
        val all = load(c); val m = all.firstOrNull { it.actionId == id } ?: return@synchronized
        write(c, all.filter { it.actionId != id } + m.afterRun(ok, ms, err, System.currentTimeMillis()))
    }
    fun testState(c: Context, id: Long, state: String, err: String) = synchronized(lock) {
        val all = load(c); val m = all.firstOrNull { it.actionId == id } ?: return@synchronized
        write(c, all.filter { it.actionId != id } + m.copy(test = state, lastError = err.take(160)))
    }
    fun forget(c: Context, id: Long) = synchronized(lock) { write(c, load(c).filter { it.actionId != id }) }
    /** F12: the user marked a run of this skill wrong (on = true) or took the mark back. A wrong run no longer counts as a success. */
    fun flagWrong(c: Context, id: Long, on: Boolean) = synchronized(lock) {
        if (id <= 0L) return@synchronized
        val all = load(c); val m = all.firstOrNull { it.actionId == id } ?: return@synchronized
        val upd = if (on) m.copy(wrong = m.wrong + 1, lastWrong = System.currentTimeMillis(), ok = maxOf(0, m.ok - 1), lastError = "Marked wrong by you")
        else m.copy(wrong = maxOf(0, m.wrong - 1), ok = minOf(m.runs, m.ok + 1), lastError = if (m.lastError == "Marked wrong by you") "" else m.lastError)
        write(c, all.filter { it.actionId != id } + upd)
    }
}

/** How often the model solved each sentence (kept on disk so "twice" also counts across sessions). */
object RepeatStore {
    private val lock = Any()
    private fun file(c: Context) = java.io.File(c.filesDir, "live_repeats.json")
    fun bump(c: Context, key: String): Int = synchronized(lock) {
        val saved: Map<String, Int> = runCatching {
            val decoded: Map<String, Int> = AppJson.decodeFromString(file(c).readText())
            decoded
        }.onFailure { keepBad(file(c)) }.getOrDefault(emptyMap())
        val counter = RepeatCounter(saved)
        val n = counter.bump(key)
        runCatching { file(c).writeText(AppJson.encodeToString(counter.snapshot())) }
        n
    }
}

object SkillCompiler {
    private val launcherLike = Regex("launcher|systemui|home", RegexOption.IGNORE_CASE)
    private val tapTypes = setOf(StepType.TAP, StepType.LONG_PRESS)
    private val idleTypes = setOf(StepType.SCROLL, StepType.SWIPE, StepType.WAIT, StepType.WAIT_UNTIL)
    private fun isBack(s: Step) = s.type == StepType.BACK || (s.type == StepType.GLOBAL && s.value.equals("back", true))

    /** Removes repeats and no-ops so replay is short and deterministic. */
    fun compact(raw: List<Step>, startPkg: String?): List<Step> {
        val out = ArrayList<Step>()
        for (s in raw) {
            // A wrong turn: a tap opened something, the user went back out. Neither the tap nor what was done in
            // between (scrolling, waiting) belongs in the skill. Typing or another tap in between means it was not a dead end.
            if (isBack(s)) {
                var i = out.lastIndex
                while (i >= 0 && out[i].type in idleTypes) i--
                if (i >= 0 && out[i].type in tapTypes) { while (out.lastIndex >= i) out.removeAt(out.lastIndex); continue }
            }
            val last = out.lastOrNull()
            if (s.type == StepType.LAUNCH && last?.type == StepType.LAUNCH && last.value == s.value) continue
            if (s.type == StepType.SET_TEXT && last?.type == StepType.SET_TEXT && last.target == s.target && !s.mode.equals("append", true)) { out[out.lastIndex] = s; continue }
            out += s
        }
        val tidy = SkillTidy.tidy(out)
        out.clear(); out.addAll(tidy)
        if (out.firstOrNull()?.type != StepType.LAUNCH && !startPkg.isNullOrBlank() && !launcherLike.containsMatchIn(startPkg))
            out.add(0, Step(StepType.LAUNCH, value = startPkg, timeoutMs = 8000, retries = 0))
        return out
    }

    /** Replaces the literal values used in this run by {name} placeholders, so the skill works for other inputs. */
    fun templatize(steps: List<Step>, vars: Map<String, String>): List<Step> {
        val pairs = vars.filter { it.key.isNotBlank() && it.value.isNotBlank() }.entries.sortedByDescending { it.value.length }
        fun sub(s: String?): String? {
            var t = s ?: return null
            for ((k, v) in pairs) {
                val name = "{${k.trim()}}"
                t = if (v.length < 3) { if (t.equals(v, ignoreCase = true)) name else t }
                else Regex("(?<![\\p{L}\\p{N}])" + Regex.escape(v) + "(?![\\p{L}\\p{N}])", RegexOption.IGNORE_CASE).replace(t) { name }
            }
            return t
        }
        return steps.map { st ->
            st.copy(value = if (st.type == StepType.LAUNCH) st.value else sub(st.value), expect = sub(st.expect),
                target = st.target?.let { t ->
                    val text = sub(t.text); val desc = sub(t.contentDesc)
                    // once the label is an input, the place number counted for this run's label no longer means anything
                    t.copy(text = text, contentDesc = desc, nth = if (text != t.text || desc != t.contentDesc) null else t.nth)
                })
        }
    }
}

class SkillRun(
    val ok: Boolean,
    val note: String,
    val failedStep: Int = -1,
    val ms: Long = 0,
    /** F15: the steps that were already done, as "n. why". */
    val skipped: List<String> = emptyList(),
    /** F15: true when something other than opening the app was skipped, so that part was not exercised. */
    val untried: Boolean = false,
    /** F19: true when another action was already running and this start was refused. */
    val busy: Boolean = false,
    /** F19: true when the run failed in Slow (or after acting) and marked the action as needing attention. */
    val needsAttention: Boolean = false,
)

/** Saves what Live mode just did as a reusable action, finds it again by name or phrase, and replays it locally. */
class SkillEngine(private val app: VaniApp) {
    private fun norm(s: String) = s.lowercase().replace(Regex("[^\\p{L}\\p{N}{} ]"), " ").replace(Regex("\\s+"), " ").trim()

    @Volatile private var lastSavedId = 0L

    private fun draftName(r: TaskRecord): String {
        val time = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault()).format(java.util.Date(r.startedAt.takeIf { it > 0 } ?: System.currentTimeMillis()))
        val base = r.goal.trim().take(32).ifBlank { r.pkg?.substringAfterLast('.')?.replaceFirstChar { it.uppercase() }?.let { "$it task" } ?: "Task" }
        return "$base ($time)"
    }

    /** Saves the task right away. An empty name saves a draft; the model then asks the user for a name and calls rename(). */
    suspend fun save(name: String, phrases: List<String>, vars: Map<String, String>, trace: SkillTrace): String {
        val rec = trace.recall() ?: return "Nothing to save: no successful screen actions have been recorded yet."
        val draft = name.isBlank()
        val clean = if (draft) draftName(rec) else name.trim()
        val steps = SkillQuality.dropInputThumbs(SkillCompiler.templatize(SkillCompiler.compact(rec.steps, rec.pkg), vars))
        if (steps.isEmpty()) return "Nothing to save: no confirmed screen actions were recorded for this task."
        if (steps.all { it.type == StepType.LAUNCH }) return "Nothing to save: only opening the app was recorded, and opening an app already works by voice."
        val pkg = steps.firstOrNull { it.type == StepType.LAUNCH }?.value ?: rec.pkg ?: "android"
        val (apps, actions, _) = app.repo.snapshot()
        if (apps.none { it.packageName == pkg } && app.repo.isInstalled(pkg))
            app.repo.addApp(pkg, app.repo.installedApps().firstOrNull { it.packageName == pkg }?.label ?: pkg, false)
        val existing = actions.firstOrNull { norm(it.name) == norm(clean) }
        val ph = (phrases + if (draft) emptyList() else listOf(clean)).map { it.trim() }.filter { it.isNotEmpty() }
        val id = app.repo.saveAction(ActionDef(id = existing?.id ?: 0, packageName = existing?.packageName ?: pkg, name = clean, steps = steps,
            phrases = ((existing?.phrases.orEmpty()) + ph).distinctBy { norm(it) }))
        SkillStore.learned(app, id, clean)
        lastSavedId = id
        app.live.refreshCatalog()
        val contact = rec.contact.ifBlank { vars.entries.firstOrNull { k -> listOf("contact", "name", "person", "to").any { k.key.contains(it, true) } }?.value.orEmpty() }
        trace.markSaved(rec, clean, id, contact)
        trace.clear()
        val vs = InputTemplate.variablesIn(steps)
        val info = "${steps.size} steps" + (if (vs.isNotEmpty()) "; inputs: ${vs.joinToString()}" else "")
        val lint = SkillLint.check(steps)
        // A weak teaching is said out loud now, while the user still remembers the task, not after it fails on a busy morning.
        val warn = lint.text().let { if (it.isEmpty()) "" else if (lint.fragile) " $it Tell the user plainly, and offer to teach it again more carefully (tap named buttons, let each step finish before the next)." else " $it" }
        return if (draft) "Saved right away as \"$clean\" ($info), not tested yet. Now ask the user out loud what to call this action, then call rename_skill with the name they say.$warn"
        else (if (existing != null) "Updated" else "Saved") + " skill \"$clean\" ($info). It is not tested yet.$warn"
    }

    /**
     * Local mode, after the model solved [sentence]: the second time the same sentence works with real screen steps it is saved as a skill
     * named and phrased exactly like the sentence, so the next time the matcher replays it with no model call (and no screen read).
     * Returns a line for the log when something was saved.
     */
    suspend fun learnRepeat(sentence: String, trace: SkillTrace): String? {
        val rec = trace.current() ?: return null
        val steps = SkillCompiler.compact(rec.steps, rec.pkg)
        if (!RepeatPolicy.eligible(sentence, steps)) return null
        val n = RepeatStore.bump(app, RepeatPolicy.key(sentence))
        if (n < RepeatPolicy.AFTER) return null
        val r = save(sentence.trim(), listOf(sentence.trim()), emptyMap(), trace)
        if (!(r.startsWith("Saved") || r.startsWith("Updated"))) return null
        return "Learned \"${sentence.trim().take(60)}\" (not tested yet): next time it runs with no model call."
    }

    /**
     * After a skill ran correctly for [said], remembers those words as another way to ask for it. Only skills in good standing
     * learn, so a skill that is flagged or disabled does not spread. Returns the phrase that was added, or null.
     */
    suspend fun learnPhrase(a: ActionDef, said: String, inputs: Map<String, String>): String? {
        if (a.id == 0L) return null
        val m = SkillStore.get(app, a.id)
        if (m != null && (m.grade == SkillGrade.FLAGGED || m.grade == SkillGrade.DISABLED)) return null
        val (_, actions, _) = app.repo.snapshot()
        val cur = actions.firstOrNull { it.id == a.id } ?: return null
        val p = PhraseLearn.candidate(said, cur.name, cur.phrases, inputs) ?: return null
        app.repo.saveAction(cur.copy(phrases = cur.phrases + p))
        app.live.refreshCatalog()
        return p
    }

    /** Gives a saved action (empty name = the one saved last) the name the user just said. */
    suspend fun rename(oldName: String, newName: String): String {
        val n = newName.trim()
        if (n.isEmpty()) return "rename_skill needs the new name."
        val (_, actions, _) = app.repo.snapshot()
        val target = (if (oldName.isBlank()) {
            val id = lastSavedId.takeIf { it != 0L } ?: TaskJournal.load(app).filter { it.actionId != 0L }.maxByOrNull { maxOf(it.endedAt, it.startedAt) }?.actionId
            actions.firstOrNull { it.id == id }
        } else find(oldName)) ?: return "No saved action to rename. Save one first."
        if (actions.any { it.id != target.id && norm(it.name) == norm(n) }) return "An action named \"$n\" already exists. Ask for a different name."
        val phrases = (target.phrases.filter { norm(it) != norm(target.name) } + n).distinctBy { norm(it) }
        app.repo.saveAction(target.copy(name = n, phrases = phrases))
        SkillStore.learned(app, target.id, n, changed = false)
        TaskJournal.rename(app, target.id, n)
        lastSavedId = target.id
        app.live.refreshCatalog()
        return "Saved as \"$n\". You can now say \"$n\" any time."
    }

    /** A task from the journal (newest, or the one matching [q]) that has not been turned into an action. */
    fun recentTask(q: String): TaskRecord? = if (q.isBlank()) TaskJournal.load(app).firstOrNull { it.steps.isNotEmpty() } else TaskJournal.find(app, q)

    suspend fun catalog(): String {
        val (_, actions, _) = app.repo.snapshot()
        val meta = SkillStore.load(app).associateBy { it.actionId }
        val usable = actions.filter { it.isDefined }.sortedByDescending { meta[it.id]?.lastRun ?: 0 }.take(60)
        if (usable.isEmpty()) return ""
        return usable.joinToString("\n") { a ->
            val m = meta[a.id]
            val attn = if (Lanes.state(app, a.id).needsAttention) " [needs attention]" else ""
            "- ${a.name}" + (if (a.inputs.isNotEmpty()) " (inputs: ${a.inputs.joinToString()})" else "") +
                (a.phrases.filter { norm(it) != norm(a.name) }.take(3).takeIf { it.isNotEmpty() }?.let { " | also: " + it.joinToString(" / ") } ?: "") +
                (if (a.risky) " [asks confirmation]" else "") + (m?.let { " [${SkillQuality.label(it)}]" } ?: "") + attn
        }
    }

    suspend fun find(q: String): ActionDef? {
        val (apps, actions, aliases) = app.repo.snapshot()
        val n = norm(q)
        actions.firstOrNull { norm(it.name) == n }?.let { return it }
        actions.firstOrNull { a -> a.phrases.any { norm(it) == n } }?.let { return it }
        (IntentMatcher(apps, actions, aliases).match(q) as? LocalIntent.RunAction)?.let { return it.action }
        // loose match only when it is long enough and points at exactly one action
        if (n.length <= 3) return null
        return actions.filter { norm(it.name).contains(n) || (n.contains(norm(it.name)) && norm(it.name).length > 3) }.singleOrNull()
    }

    suspend fun run(a: ActionDef, inputs: Map<String, String>, driver: ScreenDriver, onStep: (String) -> Unit): SkillRun {
        val r = replay(a, inputs, driver, onStep, requireProof = false)
        // Refusing a second concurrent run does not count as a failure of the skill itself.
        if (!r.busy) SkillStore.ran(app, a.id, r.ok, r.ms, if (r.ok) "" else r.note)
        val already = if (r.skipped.isEmpty()) "" else " Already done, so not repeated: ${r.skipped.joinToString("; ")}"
        return if (r.ok) SkillRun(true, "Skill \"${a.name}\" finished in ${r.ms} ms (${r.note}).$already", ms = r.ms, skipped = r.skipped, untried = r.untried) else r
    }

    /** Instant mode: the steps from number [from] on, after the model did the failed one itself. Not counted in the skill's statistics. */
    suspend fun resume(a: ActionDef, from: Int, inputs: Map<String, String>, driver: ScreenDriver, onStep: (String) -> Unit): SkillRun {
        if (from > a.steps.size) return SkillRun(true, "Skill \"${a.name}\" has no steps left.")
        val r = replay(a.copy(id = 0, steps = a.steps.drop(from - 1)), inputs, driver, onStep, requireProof = false)
        return if (r.ok) SkillRun(true, "Skill \"${a.name}\" finished from step $from in ${r.ms} ms.", ms = r.ms)
        else SkillRun(false, r.note, if (r.failedStep < 0) -1 else r.failedStep + from - 1, r.ms, busy = r.busy)
    }

    /**
     * F14: the one replay right after the user saves. It only happens when doing the task again is harmless; the returned
     * sentence says honestly whether the skill passed, failed or could not be tested.
     */
    suspend fun testSaved(saved: String, inputs: Map<String, String>, driver: ScreenDriver, onStep: (String) -> Unit): String {
        val result = testSavedCore(saved, inputs, driver, onStep)
        if (!(saved.startsWith("Saved") || saved.startsWith("Updated"))) return result
        // The teaching check is part of the answer the model reads out, whatever the test replay said.
        val (_, actions, _) = app.repo.snapshot()
        val lint = actions.firstOrNull { it.id == lastSavedId }?.let { SkillLint.check(it.steps) } ?: return result
        val line = lint.text()
        return if (line.isEmpty()) result else if (lint.fragile) "$result $line Tell the user plainly, and offer to teach it again more carefully (tap named buttons, let each step finish before the next)." else "$result $line"
    }

    private suspend fun testSavedCore(saved: String, inputs: Map<String, String>, driver: ScreenDriver, onStep: (String) -> Unit): String {
        if (!(saved.startsWith("Saved") || saved.startsWith("Updated"))) return saved
        val (_, actions, _) = app.repo.snapshot()
        val a = actions.firstOrNull { it.id == lastSavedId } ?: return saved
        val ask = if (saved.startsWith("Saved right away")) " Now ask the user out loud what to call this action, then call rename_skill with the name they say." else ""
        val head = "Skill \"${a.name}\" (${a.steps.size} steps)"
        SkillQuality.testBlocker(a.name, a.steps, inputs)?.let {
            SkillStore.testState(app, a.id, "untested", "")
            return "UNCONFIRMED: $head is stored but NOT tested, because $it. Tell the user it is not proven yet; its first real run is the test.$ask"
        }
        val r = replay(a, inputs, driver, onStep, requireProof = true)
        if (r.busy) {
            SkillStore.testState(app, a.id, "untested", r.note)
            return "UNCONFIRMED: $head is stored but NOT tested yet because ${r.note}$ask"
        }
        if (!r.ok && SkillQuality.neverStarted(a.steps, r.failedStep, r.note)) {
            SkillStore.testState(app, a.id, "untested", "Test could not start from this screen")
            return "UNCONFIRMED: $head is stored but NOT tested: the screen was not where the task starts. Tell the user to go to the start screen and run it once.$ask"
        }
        // A step that was skipped was not tried, so this cannot count as the test.
        if (r.ok && r.untried) {
            SkillStore.testState(app, a.id, "untested", "")
            return "UNCONFIRMED: $head is stored but NOT fully tested, because some of it was already done (${r.skipped.joinToString("; ")}). Tell the user it is not proven yet.$ask"
        }
        SkillStore.ran(app, a.id, r.ok, r.ms, if (r.ok) "" else r.note)
        return if (r.ok) "VERIFIED: $head is saved. It was replayed once and passed in ${r.ms} ms.$ask"
        else "FAILED: $head is NOT saved as working: the test replay stopped at step ${r.failedStep + 1} (${r.note}). It is kept as a draft. Tell the user, and offer to teach it again.$ask"
    }

    private suspend fun replay(a: ActionDef, inputs: Map<String, String>, driver: ScreenDriver, onStep: (String) -> Unit, requireProof: Boolean): SkillRun {
        val t0 = System.currentTimeMillis()
        var failed = -1; val total = a.steps.size
        val skipped = ArrayList<String>(); var untried = false
        var lane = ""
        var busy = false
        val make = { drv: ScreenDriver, profile: LaneProfile, onSecure: () -> Unit ->
            StepExecutor(
                driver = drv,
                pollMs = profile.pollMs,
                settleStableMs = profile.settleStableMs,
                failOnNoEffect = true,
                secretProvider = { app.settings.savedPassword() },
                softExpect = true,
                strict = true,
                requireProof = requireProof,
                laneProfile = profile,
                onSecureScreen = onSecure,
            )
        }
        val bound = com.vani.app.executor.IntentBypass.bind(app, a.steps, a.packageName)
        val onEvent: (StepEvent) -> Unit = { e ->
            when (e) {
                is StepEvent.Started -> onStep("â–¶ ${a.name} ${e.index + 1}/$total")
                is StepEvent.Failed -> failed = e.index
                is StepEvent.Done -> if (e.note.startsWith(AlreadyDone.PREFIX)) {
                    skipped += "${e.index + 1}. ${e.note.removePrefix(AlreadyDone.PREFIX)}"
                    if (a.steps.getOrNull(e.index)?.type != StepType.LAUNCH) untried = true
                    onStep("âœ“ ${a.name} ${e.index + 1}/$total already done")
                }
                else -> {}
            }
        }
        // The F14 test replay is always careful (Slow + single-run guarded); every other run goes through Lanes.
        val err = if (requireProof) {
            Lanes.withSingleRunGuard(app, a, onBusy = { busy = true; it }) {
                make(driver, LaneProfile.SLOW) {}.run(bound, inputs, onEvent)
            }
        } else {
            Lanes.runWithProfile(app, a, bound, inputs, driver, make, onEvent) { lane = it }.also { msg ->
                if (msg != null && lane.isEmpty() && msg.startsWith("Another action (")) busy = true
            }
        }
        val ms = System.currentTimeMillis() - t0
        val needsAttention = err != null && !busy && Lanes.state(app, a.id).needsAttention
        return if (err == null) SkillRun(true, lane, ms = ms, skipped = skipped, untried = untried)
        else SkillRun(false, if (lane.isEmpty()) err else "$err ($lane)", failed, ms, busy = busy, needsAttention = needsAttention)
    }
}