package com.vani.app.executor

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.SpannableString
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.ColorUtils
import androidx.core.graphics.PathParser
import com.vani.app.VaniApp
import com.vani.app.data.Prefs
import org.json.JSONObject

/**
 * Floating overlays: status pill (with Stop), recorder bubble, floating mic button and the main Live card.
 *
 * The Live card is ONE window. It holds two interchangeable faces in the same spot:
 *  - talk face : orb + live YOU / VANI caption (shown while Vani listens, speaks or works)
 *  - timer face: compact timer / stopwatch with thin-stroke SVG controls (shown when idle and a timer exists)
 * Uses TYPE_ACCESSIBILITY_OVERLAY while the accessibility service is connected (no overlay permission needed);
 * otherwise TYPE_APPLICATION_OVERLAY if "Display over other apps" is granted.
 */

/** Look of the Live-mode card; set in Settings > Overlay. */
data class OverlayStyle(
    val opacity: Int = 96, val bg: String = "#FFFFFF", val text: Float = 14.5f,
    val radius: Int = 20, val orb: Int = 60, val outline: Boolean = false,
) {
    companion object {
        fun from(p: Prefs) = OverlayStyle(p.overlayOpacity, p.overlayBg, p.overlayText, p.overlayRadius, p.overlayOrb, p.overlayOutline)
    }
}

/** Timer / caption look from Settings > Widgets (the `widgets` JSON), shared with blackout.html. */
private data class WidgetLook(val time: Int, val label: Int, val size: Float, val cap: Int, val dark: Boolean = false) {
    companion object {
        const val DEFAULT_SIZE = 32f
        fun from(json: String): WidgetLook {
            val o = runCatching { JSONObject(json) }.getOrNull()
            val dark = o?.optBoolean("appDark", o.optBoolean("bdark", false)) ?: false
            fun col(k: String, d: String) = runCatching { Color.parseColor(o?.optString(k, d) ?: d) }.getOrDefault(Color.parseColor(d))
            val size = (o?.optDouble("size", DEFAULT_SIZE.toDouble()) ?: DEFAULT_SIZE.toDouble()).toFloat().coerceIn(18f, 56f)
            return WidgetLook(col("time", if (dark) "#FFFFFF" else "#111827"), col("label", if (dark) "#787E8A" else "#64748B"), size, col("cap", if (dark) "#F2F4F8" else "#111827"), dark)
        }
    }
}

/** Soft accent glow along all four screen edges; caches shaders on bounds change for zero per-frame allocations. */
private class EdgeGlowDrawable(color: Int, private val depth: Float) : Drawable() {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pos = floatArrayOf(0f, 0.2f, 0.4f, 0.6f, 0.8f, 1f)
    private val cols = IntArray(6) {
        val fall = floatArrayOf(1f, 0.5f, 0.22f, 0.08f, 0.02f, 0f)
        ColorUtils.setAlphaComponent(color, (0x2A * fall[it]).toInt())
    }
    private var topShader: LinearGradient? = null
    private var bottomShader: LinearGradient? = null
    private var leftShader: LinearGradient? = null
    private var rightShader: LinearGradient? = null
    private var lastW = -1
    private var lastH = -1

    private fun ensureShaders(b: Rect) {
        if (b.width() == lastW && b.height() == lastH && topShader != null) return
        lastW = b.width(); lastH = b.height()
        val l = b.left.toFloat(); val t = b.top.toFloat(); val r = b.right.toFloat(); val bt = b.bottom.toFloat()
        val clamp = Shader.TileMode.CLAMP
        topShader = LinearGradient(0f, t, 0f, t + depth, cols, pos, clamp)
        bottomShader = LinearGradient(0f, bt, 0f, bt - depth, cols, pos, clamp)
        leftShader = LinearGradient(l, 0f, l + depth, 0f, cols, pos, clamp)
        rightShader = LinearGradient(r, 0f, r - depth, 0f, cols, pos, clamp)
    }

    override fun onBoundsChange(bounds: Rect) {
        super.onBoundsChange(bounds)
        if (!bounds.isEmpty) ensureShaders(bounds)
    }

    override fun draw(c: Canvas) {
        val b = bounds; if (b.isEmpty) return
        ensureShaders(b)
        val l = b.left.toFloat(); val t = b.top.toFloat(); val r = b.right.toFloat(); val bt = b.bottom.toFloat()
        p.shader = topShader; c.drawRect(l, t, r, t + depth, p)
        p.shader = bottomShader; c.drawRect(l, bt - depth, r, bt, p)
        p.shader = leftShader; c.drawRect(l, t, l + depth, bt, p)
        p.shader = rightShader; c.drawRect(r - depth, t, r, bt, p)
    }

    override fun setAlpha(alpha: Int) { p.alpha = alpha; invalidateSelf() }
    override fun setColorFilter(cf: ColorFilter?) { p.colorFilter = cf; invalidateSelf() }
    @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
}

/** 24x24 vector icon (solid or stroke); caches scaled Path outside onDraw. */
internal class SvgIconView(c: Context, d: String, private val filled: Boolean = false) : View(c) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = if (filled) Paint.Style.FILL else Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    var tint: Int
        get() = paint.color
        set(v) { paint.color = v; invalidate() }
    private var currentData = d
    private var rawPath: Path = (PathParser.createPathFromPathData(d) ?: Path()).apply {
        if (filled) fillType = Path.FillType.EVEN_ODD
    }
    private val mtx = Matrix()
    private val scaled = Path()
    private var ready = false

    fun setColor(c: Int) {
        if (paint.color != c) {
            paint.color = c
            invalidate()
        }
    }

    fun setPath(d: String) {
        if (d == currentData) return
        currentData = d
        rawPath = (PathParser.createPathFromPathData(d) ?: Path()).apply {
            if (filled) fillType = Path.FillType.EVEN_ODD
        }
        rebuildPath()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildPath()
    }

    override fun setPadding(left: Int, top: Int, right: Int, bottom: Int) {
        super.setPadding(left, top, right, bottom)
        rebuildPath()
    }

    private fun rebuildPath() {
        val w = (width - paddingLeft - paddingRight).coerceAtLeast(0).toFloat()
        val h = (height - paddingTop - paddingBottom).coerceAtLeast(0).toFloat()
        if (w <= 0f || h <= 0f) { ready = false; return }
        val sz = minOf(w, h)
        val s = sz / 24f
        mtx.reset()
        mtx.setScale(s, s)
        mtx.postTranslate(paddingLeft + (w - sz) / 2f, paddingTop + (h - sz) / 2f)
        rawPath.transform(mtx, scaled)
        if (filled) scaled.fillType = Path.FillType.EVEN_ODD
        else paint.strokeWidth = (1.85f * s).coerceAtLeast(1.4f)
        ready = true
    }

    override fun onDraw(canvas: Canvas) {
        if (ready) canvas.drawPath(scaled, paint)
    }
}

class OverlayManager(private val ctx: Context) {
    companion object {
        const val ORB_IDLE = 0; const val ORB_LISTENING = 1; const val ORB_SPEAKING = 2; const val ORB_WORKING = 3
        private const val SVG_PAUSE = "M7.5,4.5 H9.3 A1,1 0 0 1 10.3,5.5 V18.5 A1,1 0 0 1 9.3,19.5 H7.5 A1,1 0 0 1 6.5,18.5 V5.5 A1,1 0 0 1 7.5,4.5 Z M14.7,4.5 H16.5 A1,1 0 0 1 17.5,5.5 V18.5 A1,1 0 0 1 16.5,19.5 H14.7 A1,1 0 0 1 13.7,18.5 V5.5 A1,1 0 0 1 14.7,4.5 Z"
        private const val SVG_PLAY = "M8,4.6 L19.2,11.4 A0.7,0.7 0 0 1 19.2,12.6 L8,19.4 A0.7,0.7 0 0 1 7,18.8 V5.2 A0.7,0.7 0 0 1 8,4.6 Z"
        private const val SVG_RESTART = "M4,4 A1.1,1.1 0 0 1 5.1,5.1 V7.2 A8.5,8.5 0 1 1 3.7,13.8 A1.1,1.1 0 1 1 5.85,13.35 A6.3,6.3 0 1 0 6.8,8.7 H9 A1.1,1.1 0 1 1 9,10.9 H4 A1.1,1.1 0 0 1 2.9,9.8 V5.1 A1.1,1.1 0 0 1 4,4 Z"
        private const val SVG_STOP = "M6.3,6.3 A1.2,1.2 0 0 1 8,6.3 L12,10.3 L16,6.3 A1.2,1.2 0 1 1 17.7,8 L13.7,12 L17.7,16 A1.2,1.2 0 0 1 16,17.7 L12,13.7 L8,17.7 A1.2,1.2 0 0 1 6.3,16 L10.3,12 L6.3,8 A1.2,1.2 0 0 1 6.3,6.3 Z"
        private const val SVG_BLACKOUT = "M20.3,14.6 A8.6,8.6 0 0 1 9.4,3.7 A8.8,8.8 0 1 0 20.3,14.6 Z"
        private const val SVG_MIC = "M12 3a3 3 0 0 0-3 3v5a3 3 0 0 0 6 0V6a3 3 0 0 0-3-3zM5.5 11.5a6.5 6.5 0 0 0 13 0M12 18v3M9 21h6"
        private const val TAP_WINDOW_MS = 600L
        private const val TAPS_FOR_BLACKOUT = 4
        private val EASE_OUT = PathInterpolator(0.16f, 1f, 0.3f, 1f)
    }

    private val main = Handler(Looper.getMainLooper())
    private var svc: VaniAccessibilityService? = null
    private var pill: View? = null
    private var bubble: View? = null
    private var bubbleText: TextView? = null
    private var floatBtn: View? = null
    private var card: LiveCard? = null
    private var dragTarget: FrameLayout? = null
    private var dragBtn: TextView? = null

    // What the card should show. Kept here (not in the card) so a re-created card restores it at once.
    private var timerModeOn = false
    private var liveTalking = false
    private var lastLiveMode = ORB_IDLE
    private var lastTimer = TimerFace("", "", false, false)
    private data class TimerFace(val label: String, val clock: String, val paused: Boolean, val done: Boolean)

    @Volatile private var accentLight = Color.parseColor("#64748B")
    @Volatile private var liveAccent = Color.parseColor("#18181B")
    @Volatile private var lastAccentHex = ""

    private val idleToTimer = Runnable { liveTalking = false; syncSlot() }

    fun attach(s: VaniAccessibilityService) { svc = s }
    fun detach() { BlackoutOverlay.close(); main.post { hideAll(); svc = null } }

    private fun wm(): WindowManager? = (svc ?: ctx).getSystemService(Context.WINDOW_SERVICE) as? WindowManager
    private fun canDraw() = svc != null || Settings.canDrawOverlays(ctx)
    private fun overlayType() = if (svc != null) WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY else WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
    private fun isCalm() = true
    private fun dur(ms: Long) = 0L

    /** Lets the overlay draw above the lock screen (honoured by most devices for accessibility overlays). */
    @Suppress("DEPRECATION") private val SHOW_LOCKED = WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED

    private fun lp(gravity: Int, y: Int) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or SHOW_LOCKED, PixelFormat.TRANSLUCENT
    ).apply { this.gravity = gravity; this.y = y }

    private fun dp(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()
    private fun applyShadow(v: View, elevDp: Int = 9) {
        v.elevation = dp(elevDp).toFloat()
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            v.outlineAmbientShadowColor = 0x240F172A
            v.outlineSpotShadowColor = 0x360F172A
        }
    }
    private fun shadowWrap(child: View, padH: Int = 12, padTop: Int = 10, padBot: Int = 14): FrameLayout =
        FrameLayout(child.context).apply {
            clipChildren = false; clipToPadding = false
            setPadding(dp(padH), dp(padTop), dp(padH), dp(padBot))
            addView(child, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }
    private fun chip(text: String, bg: Int = Color.parseColor("#111827"), fg: Int = Color.WHITE) = TextView(svc ?: ctx).apply {
        this.text = text; setTextColor(fg); textSize = 12.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setPadding(dp(14), dp(7), dp(14), dp(7))
        background = GradientDrawable().apply { cornerRadius = dp(999).toFloat(); setColor(bg) }
    }

    // ------------------------------------------------------------------ pill / recorder / floating button

    private fun fadeRemove(v: View?, ms: Long = 380L) {
        if (v == null) return
        v.animate().cancel()
        val d = dur(ms)
        if (d == 0L) { runCatching { wm()?.removeView(v) }; return }
        v.animate().alpha(0f).scaleX(0.94f).scaleY(0.94f).setDuration(d).setInterpolator(EASE_OUT)
            .withEndAction { runCatching { wm()?.removeView(v) } }.start()
    }

    private fun isDarkThemeNow(): Boolean = WidgetLook.from(VaniApp.get(ctx).latestPrefs.widgets).dark

    /** Pass null to hide. Shows text and a Stop control that aborts the running action immediately. */
    fun showPill(text: String?) = main.post {
        val prev = pill; pill = null
        if (text == null || !canDraw()) { fadeRemove(prev); return@post }
        prev?.let { it.animate().cancel(); runCatching { wm()?.removeView(it) } }
        val dark = isDarkThemeNow()
        val surfBg = if (dark) Color.BLACK else Color.WHITE
        val inkFg = if (dark) Color.parseColor("#F2F4F8") else Color.parseColor("#111827")
        val row = LinearLayout(svc ?: ctx).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(999).toFloat(); setColor(surfBg) }
            if (!dark) applyShadow(this, 9)
            setPadding(dp(6), dp(5), dp(6), dp(5))
            addView(TextView(context).apply {
                this.text = text.take(40); setTextColor(inkFg); textSize = 13f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setPadding(dp(12), 0, dp(10), 0)
            })
            addView(chip("Stop", bg = if (dark) Color.parseColor("#181A20") else Color.parseColor("#111827"), fg = Color.WHITE).apply { setOnClickListener { VaniApp.get(ctx).controller.stop() } })
        }
        val wrap = shadowWrap(row)
        val d = dur(500L)
        if (d > 0L) { wrap.alpha = 0f; wrap.scaleX = 0.95f; wrap.scaleY = 0.95f; wrap.translationY = -dp(12).toFloat() }
        if (runCatching { wm()?.addView(wrap, lp(Gravity.TOP or Gravity.CENTER_HORIZONTAL, dp(38))) }.isSuccess) {
            pill = wrap
            if (d > 0L) wrap.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(d).setInterpolator(EASE_OUT).start()
        }
    }

    /** Recorder bubble: draggable, tap to finish recording. */
    fun showRecorder(onStop: () -> Unit, countText: () -> String) = main.post {
        bubble?.let { it.animate().cancel(); runCatching { wm()?.removeView(it) } }; bubble = null; bubbleText = null
        if (!canDraw()) return@post
        val dark = isDarkThemeNow()
        val tv = chip("● ${countText()} · Tap to stop", bg = if (dark) Color.BLACK else Color.WHITE, fg = if (dark) Color.parseColor("#F2F4F8") else Color.parseColor("#111827")).apply {
            if (!dark) applyShadow(this, 9)
        }
        val wrap = shadowWrap(tv)
        val p = lp(Gravity.TOP or Gravity.END, dp(112)).apply { x = dp(4) }
        var sx = 0f; var sy = 0f; var ox = 0; var oy = 0; var moved = false
        wrap.setOnTouchListener { _, e ->
            when (e.action) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; ox = p.x; oy = p.y; moved = false }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - sx).toInt(); val dy = (e.rawY - sy).toInt()
                    if (kotlin.math.abs(dx) + kotlin.math.abs(dy) > 12) moved = true
                    val nx = ox - dx; val ny = oy + dy
                    if (nx != p.x || ny != p.y) { p.x = nx; p.y = ny; runCatching { wm()?.updateViewLayout(wrap, p) } }
                }
                MotionEvent.ACTION_UP -> if (!moved) onStop()
            }; true
        }
        val d = dur(480L)
        if (d > 0L) { wrap.alpha = 0f; wrap.scaleX = 0.92f; wrap.scaleY = 0.92f }
        if (runCatching { wm()?.addView(wrap, p) }.isSuccess) {
            bubble = wrap; bubbleText = tv
            if (d > 0L) wrap.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(d).setInterpolator(EASE_OUT).start()
        }
    }
    fun updateRecorder(text: String) = main.post { bubbleText?.text = "● $text · Tap to stop" }
    fun hideRecorder() = main.post { val prev = bubble; bubble = null; bubbleText = null; fadeRemove(prev) }

    /** Persistent floating mic button trigger. */
    fun showFloatingButton(on: Boolean) = main.post {
        val prev = floatBtn; floatBtn = null
        if (!on || !canDraw()) { fadeRemove(prev); return@post }
        prev?.let { it.animate().cancel(); runCatching { wm()?.removeView(it) } }
        val c = svc ?: ctx
        val dark = isDarkThemeNow()
        val btn = FrameLayout(c).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(if (dark) Color.BLACK else Color.WHITE) }
            if (!dark) applyShadow(this, 9)
            addView(SvgIconView(c, SVG_MIC).apply {
                setColor(if (dark) Color.WHITE else Color.parseColor("#111827"))
                setPadding(dp(12), dp(12), dp(12), dp(12))
            }, FrameLayout.LayoutParams(dp(48), dp(48)))
            setOnClickListener { VaniApp.get(ctx).live.trigger("Floating button") }
        }
        val wrap = shadowWrap(btn, 10, 10, 12)
        val p = lp(Gravity.CENTER_VERTICAL or Gravity.END, 0).apply { x = dp(4) }
        val d = dur(500L)
        if (d > 0L) { wrap.alpha = 0f; wrap.scaleX = 0.88f; wrap.scaleY = 0.88f }
        if (runCatching { wm()?.addView(wrap, p) }.isSuccess) {
            floatBtn = wrap
            if (d > 0L) wrap.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(d).setInterpolator(EASE_OUT).start()
        }
    }

    // ------------------------------------------------------------------ the Live card

    /**
     * One window, one touch handler, two faces. Dragging works from anywhere on the card (orb, caption, timer).
     * A single tap toggles the timer controls (timer face) or the caption (talk face); four quick taps open blackout.
     * FLAG_NOT_TOUCHABLE is never set at creation; it is only added temporarily by [setGesturePassThrough].
     */
    private inner class LiveCard(
        c: Context,
        private val onEnd: () -> Unit,
        val timerOnly: Boolean,
    ) : FrameLayout(c) {
        private val pad = dp(8)
        private val shH = dp(12)
        private val shTop = dp(10)
        private val shBot = dp(14)
        private val surface = LinearLayout(c)
        val orb = OrbView(c).apply { liveActive = true }
        val tv = TextView(c)
        val cap = LinearLayout(c)
        private val talkRow = LinearLayout(c)
        private val tBox = LinearLayout(c)
        private val tDial = LinearLayout(c)
        private val tLabel = TextView(c)
        private val tClock = TextView(c)
        private val tBtns = LinearLayout(c)
        private val tIcons = ArrayList<SvgIconView>()
        private val tPauseIcon: SvgIconView
        private val tPauseWrap: FrameLayout
        private val tStopIcon: SvgIconView
        private val bg = GradientDrawable()
        private val tSweep = object : Drawable() {
            private val dotP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            private val headP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            private val haloP = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            private val dotCount = 36
            private val amberLight = Color.parseColor("#D97706")
            private val amberDark = Color.parseColor("#FBBF24")
            var progress: Float = 0f
                set(v) {
                    val cl = v.coerceIn(0f, 1f)
                    if (kotlin.math.abs(cl - field) >= 0.002f) { field = cl; invalidateSelf() }
                }
            var onLight: Boolean = true
            override fun draw(c: Canvas) {
                val b = bounds; if (b.isEmpty) return
                val cx = b.exactCenterX(); val cy = b.exactCenterY()
                val radius = (minOf(b.width(), b.height()) * 0.44f).coerceAtLeast(1f)
                val baseR = (radius * 0.017f).coerceAtLeast(1.5f)
                val dimCol = if (onLight) 0x330F172A else 0x30FFFFFF
                val onCol = if (onLight) 0xA8111827.toInt() else 0xA8FFFFFF.toInt()
                val startCol = if (onLight) 0xCC111827.toInt() else 0xCCFFFFFF.toInt()
                val hiCol = if (onLight) amberLight else amberDark
                val act = (progress * dotCount).toInt().coerceIn(0, dotCount)
                val headIdx = if (act <= 0) 0 else (act - 1).coerceIn(0, dotCount - 1)
                val twoPi = 2.0 * kotlin.math.PI
                val halfPi = kotlin.math.PI * 0.5
                var hx = cx; var hy = cy - radius
                for (i in 0 until dotCount) {
                    val a = (i.toDouble() / dotCount) * twoPi - halfPi
                    val x = cx + (kotlin.math.cos(a) * radius).toFloat()
                    val y = cy + (kotlin.math.sin(a) * radius).toFloat()
                    if (i == headIdx) { hx = x; hy = y }
                    val isStart = i == 0
                    val isOn = i < act
                    dotP.color = when {
                        isStart -> startCol
                        isOn -> onCol
                        else -> dimCol
                    }
                    val r = when {
                        isStart -> baseR * 1.3f
                        isOn -> baseR * 1.15f
                        else -> baseR
                    }
                    c.drawCircle(x, y, r, dotP)
                }
                haloP.color = ColorUtils.setAlphaComponent(hiCol, if (onLight) 0x36 else 0x44)
                c.drawCircle(hx, hy, baseR * 4.4f, haloP)
                headP.color = hiCol
                c.drawCircle(hx, hy, baseR * 1.9f, headP)
            }
            override fun setAlpha(alpha: Int) { dotP.alpha = alpha; headP.alpha = alpha; haloP.alpha = alpha; invalidateSelf() }
            override fun setColorFilter(cf: ColorFilter?) { dotP.colorFilter = cf; headP.colorFilter = cf; haloP.colorFilter = cf; invalidateSelf() }
            @Deprecated("Deprecated in Java") override fun getOpacity() = PixelFormat.TRANSLUCENT
        }
        private val want = HashMap<View, Boolean>()
        var isLightSurface = true
        val params: WindowManager.LayoutParams = lp(Gravity.TOP or Gravity.START, 0).apply { x = dp(10) - shH; y = dp(84) - shTop }

        // touch state
        private var downX = 0f; private var downY = 0f; private var startX = 0; private var startY = 0
        private var dragging = false; private var targetHot = false
        private var tapCount = 0; private var lastTapMs = 0L

        init {
            clipChildren = false; clipToPadding = false
            setPadding(shH, shTop, shH, shBot)

            surface.orientation = LinearLayout.HORIZONTAL; surface.gravity = Gravity.CENTER_VERTICAL
            surface.setPadding(pad, pad, pad, pad)
            surface.background = bg
            applyShadow(surface, 10)

            tv.apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                ellipsize = TextUtils.TruncateAt.END; maxLines = 8
                setLineSpacing(0f, 1.28f); letterSpacing = 0.005f; includeFontPadding = false
                setPadding(dp(8), dp(5), dp(10), dp(5))
            }
            cap.addView(tv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            want[cap] = true

            talkRow.orientation = LinearLayout.HORIZONTAL; talkRow.gravity = Gravity.CENTER_VERTICAL
            talkRow.addView(orb, LinearLayout.LayoutParams(dp(40), dp(40)))
            talkRow.addView(cap, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(2) })

            tLabel.apply {
                maxLines = 1; ellipsize = TextUtils.TruncateAt.END; visibility = GONE
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL); includeFontPadding = false
                setTextSize(TypedValue.COMPLEX_UNIT_DIP, 10.5f); letterSpacing = 0.03f; alpha = 0.78f
                maxWidth = dp(104)
            }
            tClock.apply { typeface = Typeface.create("sans-serif-medium", Typeface.BOLD); fontFeatureSettings = "tnum"; includeFontPadding = false; letterSpacing = -0.025f; maxLines = 1 }
            tPauseIcon = SvgIconView(c, SVG_PAUSE, filled = true)
            tPauseWrap = FrameLayout(c).apply {
                contentDescription = "Pause"
                layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { marginStart = dp(4); marginEnd = dp(4) }
                addView(tPauseIcon, FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER))
                setOnClickListener { BlackoutOverlay.togglePause() }
            }
            fun circleIconBtn(path: String, desc: String, trackColor: Boolean = true, onClick: () -> Unit): Pair<FrameLayout, SvgIconView> {
                val iv = SvgIconView(c, path, filled = true)
                if (trackColor) tIcons.add(iv)
                val wrap = FrameLayout(c).apply {
                    contentDescription = desc
                    layoutParams = LinearLayout.LayoutParams(dp(30), dp(30)).apply { marginStart = dp(4); marginEnd = dp(4) }
                    addView(iv, FrameLayout.LayoutParams(dp(14), dp(14), Gravity.CENTER))
                    setOnClickListener { onClick() }
                }
                return wrap to iv
            }
            val (resetBtn, _) = circleIconBtn(SVG_RESTART, "Reset") { BlackoutOverlay.restartTimer() }
            val (blkBtn, _) = circleIconBtn(SVG_BLACKOUT, "Blackout") { BlackoutOverlay.enterBlackoutFromMain() }
            val (stopBtn, stopIv) = circleIconBtn(SVG_STOP, "Cancel", trackColor = false) { BlackoutOverlay.close() }
            tStopIcon = stopIv

            tBtns.orientation = LinearLayout.HORIZONTAL; tBtns.gravity = Gravity.CENTER_VERTICAL; tBtns.visibility = GONE
            tBtns.addView(tPauseWrap)
            tBtns.addView(resetBtn)
            tBtns.addView(blkBtn)
            tBtns.addView(stopBtn)
            want[tBtns] = false

            tDial.orientation = LinearLayout.VERTICAL; tDial.gravity = Gravity.CENTER
            tDial.minimumWidth = dp(148); tDial.minimumHeight = dp(148)
            tDial.setPadding(dp(22), dp(22), dp(22), dp(22))
            tDial.background = tSweep
            tDial.addView(tClock, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            tDial.addView(tLabel, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(2) })

            tBox.orientation = LinearLayout.VERTICAL; tBox.gravity = Gravity.CENTER_HORIZONTAL; tBox.visibility = GONE
            tBox.setPadding(dp(6), dp(4), dp(6), dp(6))
            tBox.addView(tDial, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            tBox.addView(tBtns, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(6) })

            val slot = FrameLayout(c)
            slot.addView(talkRow, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER_VERTICAL or Gravity.START))
            slot.addView(tBox, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
            surface.addView(slot, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(surface, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        }

        /** One code path for first build and live Settings changes. */
        private var extra: View? = null
        fun setPanel(v: View?) {
            extra?.let { surface.removeView(it) }; extra = v
            if (v == null) return
            surface.orientation = LinearLayout.VERTICAL
            surface.addView(v, LinearLayout.LayoutParams(dp(280), LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        fun applyLook(style: OverlayStyle, look: WidgetLook) {
            val base = runCatching { Color.parseColor(style.bg) }.getOrDefault(Color.WHITE)
            val baseLum = ColorUtils.calculateLuminance(base)
            val isLight = baseLum > 0.35
            isLightSurface = isLight
            orb.onLight = isLight
            orb.deepBlack = false
            val a = style.opacity.coerceIn(0, 100) * 255 / 100
            bg.shape = GradientDrawable.RECTANGLE
            bg.cornerRadius = dp(style.radius.coerceIn(0, 34)).toFloat()
            bg.setColor(Color.argb(a, Color.red(base), Color.green(base), Color.blue(base)))
            if (style.outline) bg.setStroke(dp(1), ColorUtils.setAlphaComponent(liveAccent, 0x55)) else bg.setStroke(0, Color.TRANSPARENT)
            surface.elevation = if (a > 24 && isLight) dp(10).toFloat() else 0f
            val orbPx = dp(style.orb.coerceIn(44, 100)) * 3 / 4
            (orb.layoutParams as? LinearLayout.LayoutParams)?.let {
                if (it.width != orbPx || it.height != orbPx) { it.width = orbPx; it.height = orbPx; orb.layoutParams = it }
            }
            val dm = ctx.resources.displayMetrics
            val capMax = minOf(dm.widthPixels - orbPx - dp(34) - pad * 2 - shH * 2, dp(VaniApp.get(ctx).latestPrefs.overlayWidth.coerceIn(120, 260)))
            tv.maxWidth = capMax.coerceAtLeast(dp(80))
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, style.text.coerceIn(10f, 34f) * 0.85f)
            val capLum = ColorUtils.calculateLuminance(look.cap)
            val lblLum = ColorUtils.calculateLuminance(look.label)
            val timeLum = ColorUtils.calculateLuminance(look.time)
            val capColor = when {
                isLight && capLum > 0.65 -> Color.parseColor("#111827")
                !isLight && capLum < 0.20 -> Color.parseColor("#F2F4F8")
                else -> look.cap
            }
            val lblColor = when {
                isLight && lblLum > 0.65 -> Color.parseColor("#64748B")
                !isLight && lblLum < 0.12 -> Color.parseColor("#787E8A")
                else -> look.label
            }
            val timeColor = when {
                isLight && timeLum > 0.65 -> Color.parseColor("#111827")
                !isLight && timeLum < 0.20 -> Color.WHITE
                else -> look.time
            }
            val iconColor = if (isLight) Color.parseColor("#111827") else Color.WHITE
            tv.setTextColor(capColor)
            tLabel.setTextColor(lblColor)
            tClock.setTextColor(timeColor)
            tClock.setTextSize(TypedValue.COMPLEX_UNIT_DIP, look.size)
            tPauseIcon.setColor(iconColor)
            tIcons.forEach { it.setColor(ColorUtils.setAlphaComponent(iconColor, 0xCC)) }
            tStopIcon.setColor(if (isLight) Color.parseColor("#DC2626") else Color.parseColor("#9A5B5B"))
            invalidate()
        }

        fun setTimerProgress(p: Float) {
            tSweep.onLight = isLightSurface
            tSweep.progress = p
        }

        fun setTimer(f: TimerFace) {
            val clean = f.label.trim()
            tLabel.text = clean
            tLabel.visibility = if (clean.isEmpty()) GONE else VISIBLE
            tClock.text = if (f.clock.length == 4 && f.clock[1] == ':') "0${f.clock}" else f.clock
            tPauseIcon.setPath(if (f.paused) SVG_PLAY else SVG_PAUSE)
            tPauseWrap.contentDescription = if (f.paused) "Resume" else "Pause"
            tPauseWrap.visibility = if (f.done) GONE else VISIBLE
            tSweep.onLight = isLightSurface
        }

        /** Cross-fade between talk and timer faces. Supports immediate setup before addView so there is no first-frame flash. */
        fun showFace(timerFace: Boolean, immediate: Boolean = false) {
            animatePresence(tBox, timerFace, immediate = immediate, scale = true)
            animatePresence(talkRow, !timerFace, immediate = immediate, scale = true)
        }

        /** Intent-guarded GPU visibility transition so rapid toggles can never strand an invisible clickable view. */
        private fun animatePresence(v: View, show: Boolean, immediate: Boolean = false, scale: Boolean = false, slideY: Float = 0f) {
            if (!immediate && want[v] == show && ((v.visibility == VISIBLE) == show)) return
            want[v] = show
            v.animate().cancel()
            val d = if (immediate) 0L else dur(if (show) 520L else 420L)
            if (d == 0L) {
                settle(v)
                return
            }
            if (show) {
                if (v.visibility != VISIBLE) {
                    v.alpha = 0f
                    if (scale) { v.scaleX = 0.96f; v.scaleY = 0.96f }
                    if (slideY != 0f) v.translationY = slideY
                    v.visibility = VISIBLE
                }
                v.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f)
                    .setDuration(d).setInterpolator(EASE_OUT)
                    .withEndAction { settle(v) }.start()
            } else if (v.visibility == VISIBLE) {
                val anim = v.animate().alpha(0f).setDuration(d).setInterpolator(EASE_OUT)
                if (scale) anim.scaleX(0.96f).scaleY(0.96f)
                if (slideY != 0f) anim.translationY(slideY)
                anim.withEndAction { settle(v) }.start()
            } else {
                settle(v)
            }
        }

        private fun settle(v: View) {
            v.scaleX = 1f; v.scaleY = 1f; v.translationY = 0f
            if (want[v] == true) { v.alpha = 1f; v.visibility = VISIBLE } else { v.visibility = GONE; v.alpha = 1f }
        }

        fun timerFaceShowing() = want[tBox] == true

        // ---- touch: one handler for the whole card ----
        private fun begin(e: MotionEvent) {
            downX = e.rawX; downY = e.rawY; startX = params.x; startY = params.y; dragging = false
        }
        private fun beyondSlop(e: MotionEvent) = kotlin.math.abs(e.rawX - downX) + kotlin.math.abs(e.rawY - downY) > dp(6)

        override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
            // Scrolls and taps inside the panel belong to the panel, not to card dragging.
            extra?.let { x ->
                val at = IntArray(2); x.getLocationOnScreen(at)
                if (e.rawX >= at[0] && e.rawX <= at[0] + x.width && e.rawY >= at[1] && e.rawY <= at[1] + x.height) return false
            }
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> begin(e)
                MotionEvent.ACTION_MOVE -> if (!dragging && beyondSlop(e)) { startDrag(); return true }
            }
            return dragging
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { begin(e); return true }
                MotionEvent.ACTION_MOVE -> {
                    if (!dragging && beyondSlop(e)) startDrag()
                    if (dragging) dragTo(e)
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { endTouch(e.actionMasked); return true }
            }
            return super.onTouchEvent(e)
        }

        private fun startDrag() {
            dragging = true
            tapCount = 0
            showDragTarget()
        }

        private fun dragTo(e: MotionEvent) {
            val dm = ctx.resources.displayMetrics
            val maxX = (dm.widthPixels - width.coerceAtLeast(dp(60))).coerceAtLeast(0)
            val maxY = (dm.heightPixels - height.coerceAtLeast(dp(70))).coerceAtLeast(0)
            val nx = (startX + (e.rawX - downX).toInt()).coerceIn(0, maxX)
            val ny = (startY + (e.rawY - downY).toInt()).coerceIn(0, maxY)
            if (nx != params.x || ny != params.y) {
                params.x = nx; params.y = ny
                runCatching { wm()?.updateViewLayout(this, params) }
            }
            val tx = dm.widthPixels / 2f; val ty = (dm.heightPixels - dp(56) - dp(30)).toFloat()
            val hot = kotlin.math.hypot(e.rawX - tx, e.rawY - ty) < (if (targetHot) dp(64) else dp(52)).toFloat()
            if (hot != targetHot) { targetHot = hot; setTargetHot(hot); shrinkToTarget(hot) }
        }

        private fun shrinkToTarget(on: Boolean) {
            pivotX = (downX - startX).coerceIn(0f, width.coerceAtLeast(1).toFloat())
            pivotY = (downY - startY).coerceIn(0f, height.coerceAtLeast(1).toFloat())
            val sc = if (on) (dp(48).toFloat() / maxOf(width, height).coerceAtLeast(dp(48))).coerceIn(0.24f, 0.55f) else 1f
            val al = if (on) 0.88f else 1f
            animate().cancel()
            val d = dur(420L)
            if (d > 0L) animate().scaleX(sc).scaleY(sc).alpha(al).setDuration(d).setInterpolator(EASE_OUT).start()
            else { scaleX = sc; scaleY = sc; alpha = al }
        }

        private fun endTouch(action: Int) {
            val wasDragging = dragging; val close = wasDragging && targetHot && action == MotionEvent.ACTION_UP
            dragging = false; targetHot = false
            removeDragTarget()
            if (close) { onEnd(); return }
            if (scaleX != 1f || scaleY != 1f || alpha != 1f) shrinkToTarget(false)
            if (wasDragging || action != MotionEvent.ACTION_UP) return
            val now = SystemClock.uptimeMillis()
            tapCount = if (now - lastTapMs <= TAP_WINDOW_MS) tapCount + 1 else 1
            lastTapMs = now
            when {
                tapCount >= TAPS_FOR_BLACKOUT -> { tapCount = 0; BlackoutOverlay.enterBlackoutFromMain() }
                tapCount == 1 -> singleTap()
            }
        }

        private fun singleTap() {
            if (timerFaceShowing()) {
                animatePresence(tBtns, want[tBtns] != true, slideY = -dp(4).toFloat())
            } else {
                animatePresence(cap, want[cap] != true)
            }
        }
    }

    // ---- drag-to-close target (a separate, never-touchable window) ----
    private fun showDragTarget() {
        if (dragTarget != null) return
        val t = TextView(svc ?: ctx).apply {
            text = "✕"; gravity = Gravity.CENTER; setTextColor(Color.parseColor("#111827")); textSize = 20f
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
            }
            applyShadow(this, 10)
            layoutParams = FrameLayout.LayoutParams(dp(56), dp(56))
        }
        val wrap = FrameLayout(svc ?: ctx).apply {
            clipChildren = false; clipToPadding = false
            setPadding(dp(14), dp(12), dp(14), dp(16))
            addView(t)
        }
        val tp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or SHOW_LOCKED, PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL; y = dp(42) }
        val d = dur(440L)
        if (d > 0L) { wrap.alpha = 0f; wrap.scaleX = 0.86f; wrap.scaleY = 0.86f; wrap.translationY = dp(18).toFloat() }
        if (runCatching { wm()?.addView(wrap, tp) }.isSuccess) {
            dragTarget = wrap
            dragBtn = t
            if (d > 0L) wrap.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(d).setInterpolator(EASE_OUT).start()
        }
    }
    private fun setTargetHot(on: Boolean) {
        val t = dragBtn ?: return
        (t.background as? GradientDrawable)?.setColor(if (on) Color.parseColor("#FEE2E2") else Color.WHITE)
        t.setTextColor(if (on) Color.parseColor("#DC2626") else Color.parseColor("#111827"))
        val d = dur(360L)
        val sc = if (on) 1.09f else 1f
        t.animate().cancel()
        if (d > 0L) t.animate().scaleX(sc).scaleY(sc).setDuration(d).setInterpolator(EASE_OUT).start() else { t.scaleX = sc; t.scaleY = sc }
    }
    private fun removeDragTarget() { val prev = dragTarget; dragTarget = null; dragBtn = null; fadeRemove(prev, 320L) }

    // ---- creating / removing the card ----
    private fun addCard(style: OverlayStyle, onEnd: () -> Unit, timerOnly: Boolean) {
        removeLiveNow()
        if (!canDraw()) return
        val prefs = VaniApp.get(ctx).latestPrefs
        val acc = runCatching { Color.parseColor(prefs.accent) }.getOrDefault(Color.parseColor("#18181B"))
        accentLight = ColorUtils.blendARGB(acc, Color.WHITE, 0.25f); liveAccent = acc; lastAccentHex = prefs.accent
        val v = LiveCard(svc ?: ctx, onEnd, timerOnly)
        v.orb.accent = acc
        v.tv.text = if (timerOnly) "" else "Connecting…"
        v.applyLook(style, WidgetLook.from(prefs.widgets))
        v.setTimer(lastTimer)
        v.showFace(timerOnly || (timerModeOn && !forceOrbOverTimer), immediate = true)
        val d = if (BlackoutOverlay.black) 0L else dur(540L)
        if (d > 0L) { v.alpha = 0f; v.scaleX = 0.94f; v.scaleY = 0.94f; v.translationY = dp(8).toFloat() }
        if (!runCatching { wm()?.addView(v, v.params) }.isSuccess) return
        card = v
        if (BlackoutOverlay.black) v.visibility = View.INVISIBLE
        else if (d > 0L) v.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(d).setInterpolator(EASE_OUT).start()
    }

    @Volatile private var forceOrbOverTimer = false

    /** Explicitly switch between orb overlay and timer overlay while a timer is active. */
    fun setOverlayFace(showOrb: Boolean) = main.post {
        forceOrbOverTimer = showOrb
        syncSlot()
    }

    fun updateTimerProgress(progress: Float) = main.post {
        card?.setTimerProgress(progress)
    }

    /** Timer / stopwatch with no Live session running: a timer-only card (same look, same place, same drag). */
    fun ensureMainOverlayForTimer(onEnd: () -> Unit) = main.post {
        if (card == null) addCard(OverlayStyle.from(VaniApp.get(ctx).latestPrefs), onEnd, timerOnly = true)
    }

    /** Live-mode card: orb + live caption, or pinned timer while a timer is active unless orb is explicitly requested. */
    fun showLive(style: OverlayStyle = OverlayStyle(), onEnd: () -> Unit) = main.post {
        liveTalking = false
        addCard(style, onEnd, timerOnly = false)
    }

    private var floating: View? = null

    fun canMorph() = canDraw()
    fun hasCard() = card != null

    /** Puts a panel inside the orb card, or in the middle of the blackout screen. null removes it. */
    /** Pop-ups are their own window, placed directly under the main overlay card. With no card (or blackout) they sit mid-screen. */
    fun morph(panel: View?, wide: Boolean = false) {
        floating?.let { runCatching { wm()?.removeView(it) } }; floating = null
        card?.setPanel(null)
        if (!BlackoutOverlay.black) card?.visibility = View.VISIBLE
        if (panel == null || !canDraw()) return
        val dm = ctx.resources.displayMetrics
        val w = if (panel.tag == "compact") dp(220) else if (wide) dm.widthPixels - dp(24) else dp(300)
        val p = lp(Gravity.TOP or Gravity.START, 0).apply { width = w }
        val c = card
        if (c != null && !BlackoutOverlay.black && c.height > 0) {
            val loc = IntArray(2); c.getLocationOnScreen(loc)
            p.y = loc[1] + c.height - dp(6)
            p.x = (loc[0] + c.width / 2 - w / 2).coerceIn(dp(12), (dm.widthPixels - w - dp(12)).coerceAtLeast(dp(12)))
        } else { p.gravity = Gravity.CENTER; p.y = 0 }
        if (runCatching { wm()?.addView(panel, p) }.isSuccess) floating = panel
    }

    private fun syncSlot() {
        card?.showFace(timerModeOn && !forceOrbOverTimer)
    }

    fun updateMainTimer(visible: Boolean, label: String, clock: String, paused: Boolean, done: Boolean) = main.post {
        val next = TimerFace(label, clock, paused, done)
        val c = card
        if (c != null && !visible && c.timerOnly) {
            timerModeOn = false; forceOrbOverTimer = false; lastTimer = next
            hideLiveView()
            return@post
        }
        if (visible == timerModeOn && next == lastTimer && c != null) return@post
        if (!visible) forceOrbOverTimer = false
        timerModeOn = visible
        lastTimer = next
        if (c == null) return@post
        c.setTimer(next)
        syncSlot()
    }

    /** Re-apply Settings (overlay look, widget colours, accent) to a card that is already on screen. */
    fun applyPrefs(p: Prefs) = main.post {
        if (p.accent != lastAccentHex) refreshAccent(p.accent)
        card?.applyLook(OverlayStyle.from(p), WidgetLook.from(p.widgets))
    }

    private fun removeLiveNow() {
        glowAnim?.cancel(); glowAnim = null; glowColor = 0; hideEdgeGlow(); removeDragTarget()
        main.removeCallbacks(idleToTimer)
        card?.let { v -> v.animate().cancel(); runCatching { wm()?.removeView(v) } }
        card = null
    }

    private fun hideLiveView() = main.post {
        val v = card ?: return@post
        val d = dur(460L)
        if (d == 0L) { removeLiveNow(); return@post }
        v.animate().alpha(0f).scaleX(0.94f).scaleY(0.94f).translationY(dp(6).toFloat()).setDuration(d).setInterpolator(EASE_OUT)
            .withEndAction { if (card === v) removeLiveNow() else runCatching { wm()?.removeView(v) } }.start()
    }

    /** Live session ended. A running timer keeps its card; otherwise the card fades away. */
    fun hideLive() {
        LiveStatus.text.value = ""; LiveStatus.mode.value = 0; BlackoutOverlay.ai("")
        main.post {
            liveTalking = false; main.removeCallbacks(idleToTimer); hideEdgeGlow(); glowAnim?.cancel(); glowAnim = null; glowColor = 0
            if (BlackoutOverlay.hasTimer && !BlackoutOverlay.black) {
                addCard(OverlayStyle.from(VaniApp.get(ctx).latestPrefs), { BlackoutOverlay.close() }, timerOnly = true)
            } else hideLiveView()
        }
    }

    fun hideAll() {
        removeLiveNow()
        pill?.let { runCatching { wm()?.removeView(it) } }; bubble?.let { runCatching { wm()?.removeView(it) } }; floatBtn?.let { runCatching { wm()?.removeView(it) } }
        pill = null; bubble = null; bubbleText = null; floatBtn = null
    }

    // ------------------------------------------------------------------ live text / modes

    /** Current live status line (what Vani is doing now); the Chat tab shows it as a working or loading bar. */
    fun updateLive(text: String) {
        LiveStatus.text.value = text; drawLive(text); BlackoutOverlay.ai(text)
        if (text.startsWith("You:") || text.startsWith("Vani:") || text.startsWith("▶")) {
            main.post {
                if (!timerModeOn || forceOrbOverTimer) {
                    liveTalking = true; syncSlot()
                    main.removeCallbacks(idleToTimer)
                    val holdMs = if (text.startsWith("Vani:")) maxOf(2800L, text.length * 65L) else 3000L
                    if (lastLiveMode != ORB_SPEAKING) main.postDelayed(idleToTimer, holdMs)
                }
            }
        }
    }

    fun blackoutChanged(on: Boolean) = main.post {
        if (on) hideEdgeGlow()
        val v = card ?: return@post
        v.animate().cancel()
        if (on) {
            v.visibility = View.INVISIBLE
        } else {
            val d = dur(500L)
            if (d == 0L) {
                v.alpha = 1f; v.scaleX = 1f; v.scaleY = 1f; v.translationY = 0f; v.visibility = View.VISIBLE
            } else {
                v.alpha = 0f; v.scaleX = 0.95f; v.scaleY = 0.95f; v.translationY = dp(6).toFloat(); v.visibility = View.VISIBLE
                v.animate().alpha(1f).scaleX(1f).scaleY(1f).translationY(0f).setDuration(d).setInterpolator(EASE_OUT).start()
            }
        }
    }

    private fun drawLive(text: String) = main.post {
        val c = card ?: return@post
        val tv = c.tv
        val you = text.startsWith("You:"); val vani = text.startsWith("Vani:")
        if (you || vani) {
            val who = if (you) "YOU" else "VANI"
            val n = who.length
            val sp = SpannableString(who + "\n" + text.substring(if (you) 4 else 5).trim())
            val labelCol = if (c.isLightSurface) {
                if (you) Color.parseColor("#64748B")
                else if (ColorUtils.calculateLuminance(liveAccent) > 0.65) Color.parseColor("#111827") else liveAccent
            } else {
                if (you) Color.parseColor("#787E8A") else Color.WHITE
            }
            sp.setSpan(ForegroundColorSpan(labelCol), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sp.setSpan(StyleSpan(Typeface.BOLD), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            sp.setSpan(RelativeSizeSpan(0.72f), 0, n, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            tv.text = sp
        } else tv.text = text
    }

    /** 0 connecting / idle, 1 listening, 2 speaking, 3 working. */
    fun setLiveMode(m: Int) {
        LiveStatus.mode.value = m; lastLiveMode = m
        card?.orb?.mode = m; BlackoutOverlay.mode(m); BlackoutOverlay.speaking(m == ORB_SPEAKING)
        main.post {
            if (!timerModeOn || forceOrbOverTimer) {
                if (m == ORB_SPEAKING || m == ORB_WORKING) {
                    liveTalking = true; main.removeCallbacks(idleToTimer); syncSlot()
                } else if (timerModeOn) {
                    main.removeCallbacks(idleToTimer); main.postDelayed(idleToTimer, 2200L)
                }
            }
            hideEdgeGlow()
        }
    }

    /** Audio level 0..1 from the microphone or Vani's voice, any thread. */
    fun pushLiveLevel(l: Float) { card?.orb?.push(l); BlackoutOverlay.level(l) }

    /** Recolour a running Live overlay when the accent changes in Settings. */
    fun refreshAccent(hex: String) = main.post {
        val c = runCatching { Color.parseColor(hex) }.getOrNull() ?: return@post
        lastAccentHex = hex
        accentLight = ColorUtils.blendARGB(c, Color.WHITE, 0.25f)
        liveAccent = c
        card?.orb?.accent = c
        LiveStatus.text.value.takeIf { it.isNotBlank() }?.let { drawLive(it) }
    }

    // ------------------------------------------------------------------ glow disabled for static minimalist theme

    private var glowAnim: ValueAnimator? = null
    private var glowColor = 0
    private fun orbGlow(on: Boolean) = main.post { card?.orb?.background = null }

    private var edgeGlow: View? = null
    private var edgeGlowAnim: ObjectAnimator? = null
    private fun showEdgeGlow() {}

    private fun hideEdgeGlow() {
        val v = edgeGlow ?: return
        edgeGlow = null
        edgeGlowAnim?.cancel(); edgeGlowAnim = null
        v.animate().cancel()
        runCatching { wm()?.removeView(v) }
    }

    // ------------------------------------------------------------------ gestures / screenshots

    private val passCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val hideCount = java.util.concurrent.atomic.AtomicInteger(0)
    private val savedVis = HashMap<View, Int>()
    private val passFailsafe = Runnable { passCount.set(0); applyPassThrough(false) }

    private fun runOnMainSync(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) { runCatching(block); return }
        val latch = java.util.concurrent.CountDownLatch(1)
        main.post { try { runCatching(block) } finally { latch.countDown() } }
        runCatching { latch.await(80, java.util.concurrent.TimeUnit.MILLISECONDS) }
    }

    private fun applyPassThrough(active: Boolean): Boolean {
        var changed = false
        listOfNotNull<View>(card, pill, bubble, floatBtn, BlackoutOverlay.view).forEach { v ->
            val p = v.layoutParams as? WindowManager.LayoutParams ?: return@forEach
            val had = (p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE) != 0
            if (had == active) return@forEach
            p.flags = if (active) p.flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else p.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
            if (runCatching { wm()?.updateViewLayout(v, p) }.isSuccess) changed = true
        }
        return changed
    }

    /**
     * Makes Vani's overlays non-touchable while an accessibility gesture runs so taps/drags land underneath.
     * A failsafe releases it after 15 s, so an unbalanced caller can never leave the card untouchable.
     */
    fun setGesturePassThrough(pass: Boolean): Boolean {
        val active = if (pass) passCount.incrementAndGet() > 0 else passCount.updateAndGet { maxOf(0, it - 1) } > 0
        var changed = false
        runOnMainSync {
            main.removeCallbacks(passFailsafe)
            if (active) main.postDelayed(passFailsafe, 15_000L)
            changed = applyPassThrough(active)
        }
        return changed
    }

    /** Temporarily hides Vani's own overlays during takeScreenshot() so the vision model sees an unobstructed app screen. */
    fun setHiddenForCapture(hide: Boolean) {
        val active = if (hide) hideCount.incrementAndGet() > 0 else hideCount.updateAndGet { maxOf(0, it - 1) } > 0
        runOnMainSync {
            val views = listOfNotNull<View>(card, edgeGlow, pill, bubble, floatBtn, BlackoutOverlay.view)
            if (active) {
                views.forEach { v -> if (v !in savedVis) savedVis[v] = v.visibility; v.visibility = View.INVISIBLE }
            } else {
                views.forEach { v -> v.visibility = savedVis.remove(v) ?: View.VISIBLE }
                savedVis.clear()
            }
        }
    }
}

/** The live status line as a flow, so the page can show progress while Vani works or loads (see MainActivity). */
object LiveStatus {
    val text = kotlinx.coroutines.flow.MutableStateFlow("")
    val mode = kotlinx.coroutines.flow.MutableStateFlow(0)
}