package com.vani.app.executor

import com.vani.app.ui.MainActivity
import android.util.Log
import android.os.SystemClock
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.Rect
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.vani.app.VaniApp
import kotlinx.coroutines.*
import kotlin.coroutines.resume

/** Wraps AccessibilityNodeInfo as UiNode. Children are read lazily. */
class RealNode(private val n: AccessibilityNodeInfo, private val ctx: Context? = null) : UiNode {
    override val viewId get() = n.viewIdResourceName
    override val text get() = n.text?.toString()
    override val contentDesc get() = n.contentDescription?.toString()
    override val bounds: Bounds get() { val r = Rect(); n.getBoundsInScreen(r); return Bounds(r.left, r.top, r.right, r.bottom) }
    override val editable get() = n.isEditable
    override val password get() = n.isPassword
    override val scrollable get() = n.isScrollable
    // Read once per snapshot: every getChild() is a call into the other app, and one step walks the tree many times.
    override val children: List<UiNode> by lazy(LazyThreadSafetyMode.PUBLICATION) { (0 until n.childCount).mapNotNull { n.getChild(it)?.let { c -> RealNode(c, ctx) } } }
    override val className get() = n.className?.toString()
    override val clickable get() = n.isClickable
        override val longClickable get() = n.isLongClickable
        override val checked: Boolean? get() = if (n.isCheckable) n.isChecked else null
        override val selected get() = n.isSelected
        override val focused get() = n.isFocused
        override val enabled get() = n.isEnabled
        override val visible get() = n.isVisibleToUser
        override val showingHint get() = Build.VERSION.SDK_INT >= 26 && n.isShowingHintText
        override val canScrollFwd get() = n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
        override val canScrollBack get() = n.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }
        override val canScrollUp get() = n.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id || it.id == AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD }
        override val canScrollDown get() = n.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id || it.id == AccessibilityNodeInfo.ACTION_SCROLL_FORWARD }
        override val canScrollLeft get() = n.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id }
        override val canScrollRight get() = n.actionList.any { it.id == AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id }
        override fun selectRange(start: Int, end: Int): Boolean {
            n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
            return n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start); putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end) })
        }
        override fun copy() = n.performAction(AccessibilityNodeInfo.ACTION_COPY)
        override fun cut() = n.performAction(AccessibilityNodeInfo.ACTION_CUT)
        override fun paste() = n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        private fun clickableAncestor(): AccessibilityNodeInfo? {
            var c: AccessibilityNodeInfo? = n
            while (c != null && !c.isClickable && c.actionList.none { it.id == AccessibilityNodeInfo.ACTION_CLICK }) c = c.parent
            return c
        }
        private fun longClickableAncestor(): AccessibilityNodeInfo? {
            var c: AccessibilityNodeInfo? = n
            while (c != null && !c.isLongClickable && c.actionList.none { it.id == AccessibilityNodeInfo.ACTION_LONG_CLICK }) c = c.parent
            return c
        }
        override fun click() = clickableAncestor()?.performAction(AccessibilityNodeInfo.ACTION_CLICK) ?: false
        override fun longClick() = (longClickableAncestor() ?: n).performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK)
    override fun setText(value: String): Boolean {
        n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        n.performAction(AccessibilityNodeInfo.ACTION_CLICK) // some fields (browser address bars) only accept text once tapped into
        val b = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value) }
        if (n.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)) return true
        // Fallback: clipboard paste, for fields that refuse ACTION_SET_TEXT.
        val c = ctx ?: return false
        if (!ClipboardPaste.copy(c, value)) return false
        n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                    putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, n.text?.length ?: 0)
                })
                return n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
            override fun pasteText(value: String): Boolean {
                val c = ctx ?: return false
                if (!ClipboardPaste.copy(c, value)) return false
                n.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
                n.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                val len = if (showingHint) 0 else (n.text?.length ?: 0)
                if (len > 0) {
                    n.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, len)
                    })
                }
                return n.performAction(AccessibilityNodeInfo.ACTION_PASTE)
            }
            override fun imeEnter(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && n.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
    override fun scroll(forward: Boolean) = n.performAction(if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        override fun scrollDir(direction: String): Boolean {
            val specific = when (direction.lowercase()) {
                "down" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_DOWN.id
                "up" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_UP.id
                "right" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_RIGHT.id
                "left" -> AccessibilityNodeInfo.AccessibilityAction.ACTION_SCROLL_LEFT.id
                else -> 0
            }
            if (specific != 0 && n.performAction(specific)) return true
            return scroll(direction.equals("down", true) || direction.equals("right", true))
        }
    }

    /** Merges multiple visible non-Vani windows (e.g. popup dialog / dropdown / split screen over the app) into one UiNode tree. */
    private class WindowCompositeNode(override val children: List<UiNode>, w: Int, h: Int) : WindowStack {
        override val viewId: String? = null
        override val text: String? = null
        override val contentDesc: String? = null
        override val bounds = Bounds(0, 0, w, h)
        override val editable = false
        override val password = false
        override val scrollable = false
        override fun click() = false
        override fun longClick() = false
        override fun setText(value: String) = false
        override fun scroll(forward: Boolean) = false
    }

    class VaniAccessibilityService : AccessibilityService() {
        companion object {
            @Volatile var instance: VaniAccessibilityService? = null
            val connected get() = instance != null
        }
        private var lastDown = 0L
        private var lastUpDownCombo = 0L
        @Volatile var lastUiEventMs: Long = 0L
        private var lastBeatMs = 0L
        @Volatile var recorder: ((AccessibilityEvent) -> Unit)? = null

        override fun onServiceConnected() { instance = this; VaniHealth.connected(this); VaniApp.get(this).overlay.attach(this) }
        override fun onUnbind(intent: Intent?): Boolean { instance = null; VaniHealth.stopped(this); VaniApp.get(this).overlay.detach(); return super.onUnbind(intent) }
        override fun onDestroy() { if (instance === this) instance = null; VaniHealth.stopped(this); super.onDestroy() }
        override fun onInterrupt() {}
        override fun onAccessibilityEvent(e: AccessibilityEvent) {
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastBeatMs >= 30_000L) {
                lastBeatMs = nowMs
                VaniHealth.beat(this)
            }
            if (e.packageName?.toString() != packageName && (e.eventType and (
                    AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                    AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or
                    AccessibilityEvent.TYPE_VIEW_SCROLLED or
                    AccessibilityEvent.TYPE_VIEW_CLICKED or
                    AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED or
                    AccessibilityEvent.TYPE_WINDOWS_CHANGED
                )) != 0) {
                lastUiEventMs = System.currentTimeMillis()
            }
            if (e.eventType == AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED && e.packageName?.toString() != packageName) runCatching {
                val src = e.source
                if (src != null && !src.isPassword) {
                    val t = src.text; val from = e.fromIndex; val to = e.toIndex
                    if (t != null && from >= 0 && to > from && to <= t.length) ClipWatcher.noteSelection(t.subSequence(from, to).toString())
                }
            }
            runCatching { recorder?.invoke(e) }
        }

    /** Volume-key triggers. Power button cannot be observed by any third-party app. */
    override fun onKeyEvent(ev: KeyEvent): Boolean {
        if (ev.action != KeyEvent.ACTION_DOWN) return false
        val app = VaniApp.get(this); val p = app.latestPrefs
        val now = System.currentTimeMillis()
        if (ev.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && p.volumeDoubleDown) {
            if (now - lastDown < 450) { lastDown = 0; app.live.trigger("Volume Down ×2"); return true }
            lastDown = now
        }
        if (p.volumeUpDown && (ev.keyCode == KeyEvent.KEYCODE_VOLUME_UP || ev.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (now - lastUpDownCombo < 350 && ev.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) { lastUpDownCombo = 0; app.live.trigger("Volume Up + Down"); return true }
            if (ev.keyCode == KeyEvent.KEYCODE_VOLUME_UP) lastUpDownCombo = now
        }
        return false
    }

    fun driver(): ScreenDriver = object : ScreenDriver {
            private fun realScreenSize(): Pair<Int, Int> {
                val wm = getSystemService(android.view.WindowManager::class.java)
                if (Build.VERSION.SDK_INT >= 30 && wm != null) {
                    val b = wm.currentWindowMetrics.bounds
                    if (b.width() > 0 && b.height() > 0) return b.width() to b.height()
                }
                val dm = android.util.DisplayMetrics()
                @Suppress("DEPRECATION") wm?.defaultDisplay?.getRealMetrics(dm)
                return if (dm.widthPixels > 0 && dm.heightPixels > 0) dm.widthPixels to dm.heightPixels
                else resources.displayMetrics.let { it.widthPixels to it.heightPixels }
            }

            private fun clampPt(x: Int, y: Int, w: Int, h: Int): Pair<Float, Float> =
                x.toFloat().coerceIn(1f, (w - 2).coerceAtLeast(1).toFloat()) to y.toFloat().coerceIn(1f, (h - 2).coerceAtLeast(1).toFloat())

            // Collect all visible non-Vani interactive windows (popups, dialogs, sheets, split-screen + app) topmost first; never drive Vani's own UI.
            override suspend fun root(): UiNode? {
                val (w, h) = realScreenSize()
                val roots = ArrayList<AccessibilityNodeInfo>()
                val active = rootInActiveWindow
                val winList = runCatching { windows }.getOrDefault(emptyList())
                val ordered = winList.filter { win ->
                    win.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION ||
                        win.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM
                }.sortedByDescending { it.layer }
                for (win in ordered) {
                    val r = runCatching {
                        if (Build.VERSION.SDK_INT >= 33) win.getRoot(AccessibilityNodeInfo.FLAG_PREFETCH_DESCENDANTS_HYBRID) else win.root
                    }.getOrNull() ?: continue
                    if (r.packageName?.toString() == packageName) continue
                    if (win.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_SYSTEM) {
                        val rb = Rect(); win.getBoundsInScreen(rb)
                        val isEdgeBar = (rb.top <= 4 || rb.bottom >= h - 4) && rb.height() < h * 0.12f
                        if (isEdgeBar) continue   // skip thin status/nav bars while keeping system dialogs & share/download sheets
                    }
                    roots += r
                }
                if (roots.isEmpty() && active != null && active.packageName?.toString() != packageName) roots += active
                VaniHealth.window(this@VaniAccessibilityService, active != null || winList.isNotEmpty())
                return when (roots.size) {
                    0 -> null
                    1 -> RealNode(roots[0], this@VaniAccessibilityService)
                    else -> WindowCompositeNode(roots.map { RealNode(it, this@VaniAccessibilityService) }, w, h)
                }
            }

            override suspend fun ownAppInFront(): Boolean =
                rootInActiveWindow?.packageName?.toString() == packageName && root() == null

            override suspend fun screenCovered(): Boolean =
                FileManagerOverlay.isOpen || BlackoutOverlay.black || ownAppInFront()

            override suspend fun currentPackage(): String? {
                val activePkg = rootInActiveWindow?.packageName?.toString()
                if (activePkg != null && activePkg != packageName) return activePkg
                val topApp = runCatching {
                    windows.filter { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_APPLICATION }
                        .sortedByDescending { it.layer }
                        .firstNotNullOfOrNull { it.root?.packageName?.toString()?.takeIf { p -> p != packageName } }
                }.getOrNull()
                return topApp ?: activePkg
            }

            override suspend fun screenSize(): Pair<Int, Int> = realScreenSize()
                        override fun lastUiEventMs(): Long = this@VaniAccessibilityService.lastUiEventMs
                        override suspend fun keyboardTop(): Int {
                            val kb = runCatching {
                                windows.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
                            }.getOrNull() ?: return Int.MAX_VALUE
                            val r = Rect(); kb.getBoundsInScreen(r)
                            return if (r.height() > 50 && r.top > 0) r.top else Int.MAX_VALUE
                        }

            override suspend fun tapAt(x: Int, y: Int): Boolean {
                val (w, h) = realScreenSize()
                val seed = HumanTap.freshSeed()
                val (jx, jy) = HumanTap.landing(x.toFloat(), y.toFloat(), seed)
                val (fx, fy) = clampPt(jx.toInt(), jy.toInt(), w, h)
                return gesture(Path().apply { moveTo(fx, fy) }, HumanTap.tapMs(seed))
            }

            override suspend fun doubleTapAt(x: Int, y: Int): Boolean {
                val (w, h) = realScreenSize()
                val seed = HumanTap.freshSeed()
                val (j1x, j1y) = HumanTap.landing(x.toFloat(), y.toFloat(), seed)
                val (j2x, j2y) = HumanTap.landing(j1x, j1y, seed + 1, 2f)   // the second tap lands within a pixel or two of the first
                val (fx, fy) = clampPt(j1x.toInt(), j1y.toInt(), w, h)
                val (gx, gy) = clampPt(j2x.toInt(), j2y.toInt(), w, h)
                return withPassThrough {
                    val s1 = GestureDescription.StrokeDescription(Path().apply { moveTo(fx, fy) }, 0, HumanTap.tapMs(seed).coerceAtMost(70))
                    if (!dispatchStrokesRaw(listOf(s1))) return@withPassThrough false
                    delay(HumanTap.doubleGapMs(seed))
                    val s2 = GestureDescription.StrokeDescription(Path().apply { moveTo(gx, gy) }, 0, HumanTap.tapMs(seed + 1).coerceAtMost(70))
                    dispatchStrokesRaw(listOf(s2))
                }
            }

            override suspend fun longPressAt(x: Int, y: Int): Boolean {
                val (w, h) = realScreenSize()
                val seed = HumanTap.freshSeed()
                val (jx, jy) = HumanTap.landing(x.toFloat(), y.toFloat(), seed)
                val (fx, fy) = clampPt(jx.toInt(), jy.toInt(), w, h)
                return gesture(Path().apply { moveTo(fx, fy) }, HumanTap.longMs(550, seed))
            }

            override suspend fun holdAt(x: Int, y: Int, durationMs: Long): Boolean {
                val (w, h) = realScreenSize()
                val (fx, fy) = clampPt(x, y, w, h)
                return gesture(Path().apply { moveTo(fx, fy) }, HumanTap.longMs(durationMs.coerceIn(200, 10_000), HumanTap.freshSeed()).coerceAtMost(10_000))
            }

            override suspend fun swipe(direction: String, gentle: Boolean): Boolean {
                val (w, h) = realScreenSize()
                // Stay inside safe margins: away from top pull-to-refresh, bottom home bar, and left/right edge-back zones.
                val aUp = if (gentle) .35f else .24f; val aDown = if (gentle) .36f else .28f
                val b = if (gentle) .65f else .76f
                val hL = if (gentle) .22f else .18f; val hR = if (gentle) .78f else .82f
                return when (direction) {
                    "up" -> swipeBy(w / 2, (h * b).toInt(), w / 2, (h * aUp).toInt(), 300)
                    "down" -> swipeBy(w / 2, (h * aDown).toInt(), w / 2, (h * b).toInt(), 300)
                    "left" -> swipeBy((w * hR).toInt(), h / 2, (w * hL).toInt(), h / 2, 300)
                    else -> swipeBy((w * hL).toInt(), h / 2, (w * hR).toInt(), h / 2, 300)
                }
            }

            override suspend fun back() = performGlobalAction(GLOBAL_ACTION_BACK)

            override suspend fun swipeBy(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
                val (w, h) = realScreenSize()
                val a = clampPt(x1, y1, w, h); val b = clampPt(x2, y2, w, h)
                val fx1 = a.first; var fy1 = a.second; val fx2 = b.first; var fy2 = b.second
                val vertical = kotlin.math.abs(fy2 - fy1) > kotlin.math.abs(fx2 - fx1)
                // A vertical swipe that starts on the open keyboard scrolls nothing: lift the whole swipe above the keyboard.
                if (vertical) {
                    val kb = keyboardTop()
                    if (kb < h) {
                        val lim = (kb - 24).toFloat()
                        val low = maxOf(fy1, fy2)
                        if (low > lim) { val up = low - lim; val top = h * 0.12f; fy1 = (fy1 - up).coerceAtLeast(top); fy2 = (fy2 - up).coerceAtLeast(top) }
                    }
                }
                val dist = kotlin.math.hypot(fx2 - fx1, fy2 - fy1)
                // A person flicks: about 70 ms + 0.2 ms per pixel, so a list or a recents card flies and a dismiss swipe is not a slow drag.
                // Only an explicit slow request (700 ms or more, e.g. "scroll a little") keeps its own time and the soft landing below.
                val precise = durationMs >= 700L
                val dur = if (precise) durationMs.coerceIn(60, 3500) else minOf(durationMs.coerceAtLeast(60), HumanGesture.flickMs(dist.toDouble()))
                val dy = fy2 - fy1
                if (precise && Build.VERSION.SDK_INT >= 26 && vertical && kotlin.math.abs(dy) > 72f) {
                    // Controlled vertical scroll: ends with a slow 24px tail (about 120px/s, below the fling threshold), so the list
                    // stops where the finger stops.
                    val t = 24f / kotlin.math.abs(dy)
                    val sx = fx2 - (fx2 - fx1) * t
                    val sy = fy2 - dy * t
                    return withPassThrough {
                        val move = GestureDescription.StrokeDescription(Path().apply { moveTo(fx1, fy1); lineTo(sx, sy) }, 0, dur, true)
                        if (!dispatchStrokesRaw(listOf(move))) return@withPassThrough false
                        val tail = move.continueStroke(Path().apply { moveTo(sx, sy); lineTo(fx2, fy2) }, 0, 200L, false)
                        dispatchStrokesRaw(listOf(tail))
                        true   // the list has already moved: never report failure, or the caller swipes a second time
                    }
                }
                // One unbroken stroke at full speed with a slight curve (a finger never moves on a ruler); it ends at speed, so it flings.
                val len = dist.coerceAtLeast(1f)
                val bow = minOf(10f, dist * 0.02f) * (if (((fx1.toInt() * 31 + fy1.toInt()) and 1) == 0) 1f else -1f)
                val cx = (fx1 + fx2) / 2f + (-(fy2 - fy1) / len) * bow
                val cy = (fy1 + fy2) / 2f + ((fx2 - fx1) / len) * bow
                val path = Path().apply { moveTo(fx1, fy1); if (dist >= 80f) quadTo(cx, cy, fx2, fy2) else lineTo(fx2, fy2) }
                return gesture(path, dur)
            }

            override suspend fun dragHold(x1: Int, y1: Int, x2: Int, y2: Int, holdMs: Long, moveMs: Long): Boolean =
                dragDrop(listOf(x1 to y1, x2 to y2), holdMs = holdMs, moveMs = moveMs, dropHoldMs = 220L)

            override suspend fun dragDrop(points: List<Pair<Int, Int>>, holdMs: Long, moveMs: Long, dropHoldMs: Long): Boolean {
                if (points.size < 2) return false
                val (w, h) = realScreenSize()
                val pts = points.map { (x, y) -> clampPt(x, y, w, h) }
                val moveDur = moveMs.coerceIn(120, 4000)
                // Plain drag/swipe with no lift-hold or drop-settle: dispatch as one smooth multi-point stroke.
                if (holdMs <= 0L && dropHoldMs <= 0L) {
                    // Human drag: eased speed and a slight arc, longer for a longer travel. Quick flicks (< 200 ms) stay plain flings.
                    val travel = HumanGesture.polylineLength(pts)
                    if (moveDur >= 200L && travel >= 120f &&
                        gestureFrames(HumanGesture.drag(pts, HumanGesture.dragDurationMs(travel.toDouble(), moveDur)))) return true
                    val p = Path().apply { moveTo(pts[0].first, pts[0].second); for (i in 1 until pts.size) lineTo(pts[i].first, pts[i].second) }
                    return gesture(p, moveDur)
                }
                val ov = runCatching { VaniApp.get(this@VaniAccessibilityService).overlay }.getOrNull()
                if (ov?.setGesturePassThrough(true) == true) delay(35)
                return try {
                    val sx = pts.first().first; val sy = pts.first().second
                    val ex = pts.last().first; val ey = pts.last().second
                    var prev: GestureDescription.StrokeDescription? = null
                    var curX = sx; var curY = sy
                    // Phase 1: Lift / Hold stationary (< 1px jitter so touch slop is never broken).
                    if (holdMs > 0L) {
                        val hx = (sx + 0.2f).coerceAtMost((w - 2).toFloat())
                        val hold = GestureDescription.StrokeDescription(Path().apply { moveTo(sx, sy); lineTo(hx, sy) }, 0, holdMs.coerceIn(150, 5000), true)
                        if (!dispatchStrokesRaw(listOf(hold))) return false
                        prev = hold; curX = hx; curY = sy
                    }
                    // Phase 2: Smooth Move through all waypoints.
                    val movePath = Path().apply {
                        moveTo(curX, curY)
                        for (i in 1 until pts.size) lineTo(pts[i].first, pts[i].second)
                    }
                    val keepForDrop = dropHoldMs > 0L
                    val move = if (prev != null) prev.continueStroke(movePath, 0, moveDur, keepForDrop)
                        else GestureDescription.StrokeDescription(movePath, 0, moveDur, keepForDrop)
                    if (!dispatchStrokesRaw(listOf(move))) return false
                    // Phase 3: Settle-Hold at destination so folders, drop slots and reorder lists lock in before finger lift.
                    if (keepForDrop) {
                        val dx = (ex + 0.2f).coerceAtMost((w - 2).toFloat())
                        val drop = move.continueStroke(Path().apply { moveTo(ex, ey); lineTo(dx, ey) }, 0, dropHoldMs.coerceIn(80, 2000), false)
                        if (!dispatchStrokesRaw(listOf(drop))) return false
                    }
                    true
                } finally {
                    ov?.setGesturePassThrough(false)
                }
            }
        override suspend fun strokeRuns(runs: List<StrokeRun>): Boolean {
            if (runs.isEmpty()) return false
            val (w, h) = realScreenSize()
            return withPassThrough {
                var previous: GestureDescription.StrokeDescription? = null
                runs.withIndex().all { (i, run) ->
                    val path = Path()
                    run.points.forEachIndexed { k, (x, y) ->
                        val (px, py) = clampPt(x, y, w, h)
                        if (k == 0) path.moveTo(px, py) else path.lineTo(px, py)
                    }
                    val more = i < runs.lastIndex
                    val stroke = previous?.continueStroke(path, 0, run.ms, more) ?: GestureDescription.StrokeDescription(path, 0, run.ms, more)
                    previous = stroke
                    dispatchStrokesRaw(listOf(stroke))
                }
            }
        }
        override suspend fun pinch(zoomIn: Boolean, cx: Int, cy: Int, span: Int, durationMs: Long): Boolean {
            val far = span / 2f; val near = (span * 0.08f).coerceAtLeast(24f)
            return if (zoomIn) pinchRadii(cx, cy, near.toInt(), far.toInt(), durationMs) else pinchRadii(cx, cy, far.toInt(), near.toInt(), durationMs)
        }
        /** F21: the two fingers stay exactly opposite and equally far from the centre (see [PinchMeasure.fit]); nothing is clamped per finger. */
        override suspend fun pinchRadii(cx: Int, cy: Int, r0: Int, r1: Int, durationMs: Long): Boolean {
            val (w, h) = screenSize()
            val f = PinchMeasure.fit(cx, cy, r0.toDouble(), r1.toDouble(), w, h)
            val (ax0, ay0) = f.startA(); val (ax1, ay1) = f.endA(); val (bx0, by0) = f.startB(); val (bx1, by1) = f.endB()
            // Human pinch: slow start, fast middle, slow end, a small arc, and longer for a longer travel.
            val travel = kotlin.math.abs(f.r1 - f.r0).toDouble()
            if (gestureFrames(HumanGesture.pinch(f.cx, f.cy, f.r0, f.r1, HumanGesture.pinchDurationMs(travel, durationMs)))) return true
            val a = Path().apply { moveTo(ax0, ay0); lineTo(ax1, ay1) }
            val b = Path().apply { moveTo(bx0, by0); lineTo(bx1, by1) }
            return gestureMulti(listOf(a, b), durationMs.coerceIn(150, 2000))
        }
        override suspend fun global(action: String): Boolean {
            val a = when (action.trim().lowercase().replace(' ', '_')) {
                "home" -> GLOBAL_ACTION_HOME; "back" -> GLOBAL_ACTION_BACK; "recents" -> GLOBAL_ACTION_RECENTS
                "notifications" -> GLOBAL_ACTION_NOTIFICATIONS; "quick_settings" -> GLOBAL_ACTION_QUICK_SETTINGS; "power_dialog" -> GLOBAL_ACTION_POWER_DIALOG
                "split_screen" -> GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
                "lock_screen", "screen_off" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_LOCK_SCREEN else return false
                "screenshot" -> if (Build.VERSION.SDK_INT >= 28) GLOBAL_ACTION_TAKE_SCREENSHOT else return false
                "dismiss_shade" -> if (Build.VERSION.SDK_INT >= 31) GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE else return false
                "all_apps" -> if (Build.VERSION.SDK_INT >= 32) GLOBAL_ACTION_ACCESSIBILITY_ALL_APPS else return false
                else -> return false
            }
            return performGlobalAction(a)
        }
        override suspend fun system(key: String, value: String) = SystemControl.run(this@VaniAccessibilityService, this, key, value)
        override suspend fun ocrLines(): List<OcrLine> { val bmp = ScreenOcr.screenshot(this@VaniAccessibilityService) ?: return emptyList(); return ScreenOcr.lines(bmp) }
        override suspend fun deviceInfo(): String {
            val pm = getSystemService(android.os.PowerManager::class.java); val km = getSystemService(android.app.KeyguardManager::class.java)
            val kb = windows.any { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD }
            val bat = getSystemService(android.os.BatteryManager::class.java)?.getIntProperty(android.os.BatteryManager.BATTERY_PROPERTY_CAPACITY)
            // No per-window root fetch here: this line is built for every screen read and each fetch is a slow cross-process call.
            return "screen=${if (pm.isInteractive) "on" else "off"} locked=${if (km.isKeyguardLocked) "yes" else "no"} keyboard=${if (kb) "open" else "closed"} battery=${bat ?: "?"}%"
        }
        override suspend fun launch(packageName: String): Boolean {
            if (packageName.startsWith("shortcut:")) return com.vani.app.assistant.AppShortcuts.launch(this@VaniAccessibilityService, packageName)
            val i = packageManager.getLaunchIntentForPackage(packageName) ?: return false
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
            return runCatching { startActivity(i); true }.getOrDefault(false)
        }
        override suspend fun launchAlt(packageName: String): Boolean {
            val i = packageManager.getLaunchIntentForPackage(packageName) ?: return false
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            return runCatching {
                val pi = android.app.PendingIntent.getActivity(this@VaniAccessibilityService, 0, i, android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT)
                if (Build.VERSION.SDK_INT >= 34) {
                    val o = android.app.ActivityOptions.makeBasic().setPendingIntentBackgroundActivityStartMode(android.app.ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED)
                    pi.send(this@VaniAccessibilityService, 0, null, null, null, null, o.toBundle())
                } else pi.send()
                true
            }.getOrDefault(false)
        }
        override suspend fun pause(ms: Long) = delay(ms)
        override val turbo: Boolean get() = VaniApp.get(this@VaniAccessibilityService).latestPrefs.turboSteps
        override suspend fun settle(ms: Long) = if (turbo) delay((ms / 5).coerceAtLeast(20)) else delay((ms * 7 / 10).coerceAtLeast(20))

        override suspend fun submit(): Boolean {
            val root = rootInActiveWindow ?: return tapKeyboardAction()
            // 1) the keyboard's own Enter/Search action on the focused field
            val field = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            if (field != null && RealNode(field, this@VaniAccessibilityService).imeEnter()) return true
            // 2) an on-screen non-editable Search / Go / Done button (never click the EditText itself)
            val labels = listOf("Search", "Go", "Done")
            for (l in labels) {
                val hit = root.findAccessibilityNodeInfosByText(l)?.firstOrNull {
                    !it.isEditable && it.parent?.isEditable != true &&
                        (it.isClickable || it.parent?.isClickable == true) &&
                        (it.text?.toString().equals(l, true) || it.contentDescription?.toString().equals(l, true))
                }
                if (hit != null && RealNode(hit, this@VaniAccessibilityService).click()) return true
            }
            // 3) last resort: tap where the keyboard's action key normally sits
            return tapKeyboardAction()
        }
        override suspend fun submitFallback(): Boolean = tapKeyboardAction()
        override suspend fun openUrl(url: String, packageName: String?) = IntentBypass.openUrl(this@VaniAccessibilityService, url, packageName)
        override suspend fun webSearch(query: String, packageName: String?) = IntentBypass.searchWeb(this@VaniAccessibilityService, query, packageName)
        override suspend fun ocrFind(label: String) = ScreenOcr.find(this@VaniAccessibilityService, label)
        override suspend fun visionBlocked(): Boolean {
            val pkg = rootInActiveWindow?.packageName?.toString().orEmpty()
            VisionState.known(pkg)?.let { return it }
            ScreenOcr.screenshot(this@VaniAccessibilityService)   // records the verdict
            return VisionState.known(pkg) == true
        }
        override suspend fun tellUser(message: String) {
            VaniApp.get(this@VaniAccessibilityService).overlay.updateLive("Vani: $message")
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(this@VaniAccessibilityService, message, android.widget.Toast.LENGTH_LONG).show()
            }
        }
        override suspend fun regionThumb(x: Int, y: Int): String? {
            val (w, h) = screenSize()
            val bmp = ScreenOcr.screenshot(this@VaniAccessibilityService) ?: return null
            return runCatching {
                val r = RegionThumb.region(x, y, w, h)
                val kx = bmp.width.toFloat() / w; val ky = bmp.height.toFloat() / h
                val cw = ((r.r - r.l) * kx).toInt().coerceAtLeast(1); val ch = ((r.b - r.t) * ky).toInt().coerceAtLeast(1)
                val crop = android.graphics.Bitmap.createBitmap(bmp, (r.l * kx).toInt().coerceIn(0, bmp.width - cw), (r.t * ky).toInt().coerceIn(0, bmp.height - ch), cw, ch)
                val small = android.graphics.Bitmap.createScaledBitmap(crop, RegionThumb.SIDE, RegionThumb.SIDE, true)
                val px = IntArray(RegionThumb.SIDE * RegionThumb.SIDE)
                small.getPixels(px, 0, RegionThumb.SIDE, 0, 0, RegionThumb.SIDE, RegionThumb.SIDE)
                RegionThumb.encode(px)
            }.getOrNull()
        }

        private suspend fun tapKeyboardAction(): Boolean {
            // Only when a keyboard is really on screen; otherwise this blind tap lands on the app's bottom-right (tabs, reload, nav buttons).
            val kbWin = runCatching { windows.firstOrNull { it.type == android.view.accessibility.AccessibilityWindowInfo.TYPE_INPUT_METHOD } }.getOrNull()
                ?: return false
            if (visionBlocked()) return false   // F24: never a guessed tap on a screen that cannot be seen
            val kbRoot = runCatching { kbWin.root }.getOrNull()
            if (kbRoot != null) {
                val keys = listOf("Search", "Go", "Done", "Enter", "Send", "Next")
                for (k in keys) {
                    val hit = runCatching {
                        kbRoot.findAccessibilityNodeInfosByText(k)?.firstOrNull { n ->
                            n.isVisibleToUser && (n.text?.toString().equals(k, true) || n.contentDescription?.toString().equals(k, true))
                        }
                    }.getOrNull()
                    if (hit != null) {
                        val r = Rect(); hit.getBoundsInScreen(r)
                        if (r.width() > 0 && r.height() > 0 && tapAt(r.centerX(), r.centerY())) return true
                        if (RealNode(hit, this@VaniAccessibilityService).click()) return true
                    }
                }
            }
            val kbRect = Rect(); kbWin.getBoundsInScreen(kbRect)
            if (kbRect.width() > 50 && kbRect.height() > 50) {
                return tapAt((kbRect.left + kbRect.width() * 0.91f).toInt(), (kbRect.top + kbRect.height() * 0.84f).toInt())
            }
            val (w, h) = screenSize()
            return tapAt((w * 0.91f).toInt(), (h * 0.92f).toInt())
        }
    }

    private suspend fun dispatchStrokesRaw(strokes: List<GestureDescription.StrokeDescription>): Boolean = suspendCancellableCoroutine { c ->
            val b = GestureDescription.Builder(); strokes.forEach { b.addStroke(it) }
            val ok = dispatchGesture(b.build(), object : GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { if (c.isActive) c.resume(true) }
                override fun onCancelled(d: GestureDescription?) { if (c.isActive) c.resume(false) }
            }, null)
            if (!ok && c.isActive) c.resume(false)
        }

        private suspend fun withPassThrough(block: suspend () -> Boolean): Boolean {
            val ov = runCatching { VaniApp.get(this).overlay }.getOrNull()
            if (ov?.setGesturePassThrough(true) == true) delay(20)
            return try { block() } finally { ov?.setGesturePassThrough(false) }
        }

        /**
         * Human-like gesture: chained slices (continued strokes), one stroke per finger. False only when the very first slice is
         * refused (nothing moved, the caller may use the plain gesture); once it has started, the result is true, because a
         * second attempt on top of a half-done gesture would do more harm than good.
         */
        private suspend fun gestureFrames(frames: List<HumanGesture.Frame>): Boolean = withPassThrough {
            if (Build.VERSION.SDK_INT < 26 || frames.isEmpty()) return@withPassThrough false
            var prev: List<GestureDescription.StrokeDescription>? = null
            for ((i, fr) in frames.withIndex()) {
                val more = i < frames.lastIndex
                val strokes = fr.fingers.mapIndexed { k, pts ->
                    val path = Path().apply { moveTo(pts[0].first, pts[0].second); for (j in 1 until pts.size) lineTo(pts[j].first, pts[j].second) }
                    prev?.get(k)?.continueStroke(path, 0, fr.ms, more) ?: GestureDescription.StrokeDescription(path, 0, fr.ms, more)
                }
                if (!dispatchStrokesRaw(strokes)) return@withPassThrough i > 0
                prev = strokes
            }
            true
        }

        private suspend fun gestureMulti(paths: List<Path>, durMs: Long): Boolean = withPassThrough {
            dispatchStrokesRaw(paths.map { GestureDescription.StrokeDescription(it, 0, durMs) })
        }

        /** Dispatches ready-made strokes as one gesture (used for continued strokes). */
        private suspend fun gestureStrokes(strokes: List<GestureDescription.StrokeDescription>): Boolean = withPassThrough {
            dispatchStrokesRaw(strokes)
        }

        private suspend fun gesture(path: Path, durMs: Long): Boolean = withPassThrough {
            dispatchStrokesRaw(listOf(GestureDescription.StrokeDescription(path, 0, durMs)))
        }
}
