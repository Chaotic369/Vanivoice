package com.vani.app.executor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import androidx.core.graphics.ColorUtils
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sin

/**
 * Sculpted liquid-core orb with smooth orbital rings for the floating Live overlay:
 * morphs seamlessly between Idle, Listening, Working, and Speaking states.
 */
class OrbView(ctx: Context) : View(ctx) {
    var accent = 0xFF18181B.toInt()
        set(v) {
            if (field != v) {
                field = v
                postInvalidate()
            }
        }

    var onLight = true
        set(v) {
            if (field != v) {
                field = v
                postInvalidate()
            }
        }

    var deepBlack = false
        set(v) {
            if (field != v) {
                field = v
                postInvalidate()
            }
        }

    /** 0 idle, 1 listening, 2 speaking, 3 working. */
    @Volatile var mode = 0
        set(v) {
            if (field != v) {
                field = v
                postInvalidate()
            }
        }

    @Volatile var liveActive = false
    @Volatile var strokeMul = 1f
    @Volatile private var level = 0f
    fun push(l: Float) { if (l > level) level = l.coerceIn(0f, 1f) }

    private val still = false
    private val darkInk = Color.parseColor("#111827")
    private val lightInk = Color.parseColor("#F2F4F8")
    private val corePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val auraPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val sheenPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL; color = Color.WHITE }
    private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val idleTick = Runnable { if (isAttachedToWindow && visibility == VISIBLE) invalidate() }

    private val segCount = 44
    private val bx = FloatArray(segCount)
    private val by = FloatArray(segCount)
    private val blobPath = Path()
    private val arcRect = RectF()
    private val sheenRect = RectF(-7.2f, -3.7f, 7.2f, 3.7f)
    private val gradStops = floatArrayOf(0f, 0.58f, 1f)
    private val auraStops = floatArrayOf(0f, 1f)

    private var lastInk = 0
    private var lastActiveInk = 0
    private var lastLight = true
    private var lastAuraAlpha = -1

    private var t = 0f
    private var last = 0L
    private var wL = 0f
    private var wS = 0f
    private var wW = 0f

    override fun onDraw(c: Canvas) {
        val size = min(width, height).toFloat()
        if (size <= 0f) return
        val now = System.nanoTime()
        val dt = if (last == 0L) 0.016f else min(0.05f, (now - last) / 1_000_000_000f)
        last = now
        if (!still) t += dt
        level *= exp(-dt * 3.4f)

        val k = min(1f, dt * 3.0f)
        wL += ((if (mode == 1) 1f else 0f) - wL) * k
        wS += ((if (mode == 2) 1f else 0f) - wS) * k
        wW += ((if (mode == 3) 1f else 0f) - wW) * k
        val wI = (1f - wL - wS - wW).coerceAtLeast(0f)
        val act = (wL + wS + wW).coerceIn(0f, 1f)

        val baseInk = when {
            onLight && deepBlack -> Color.BLACK
            onLight -> darkInk
            else -> lightInk
        }
        val acLum = (Color.red(accent) * 299 + Color.green(accent) * 587 + Color.blue(accent) * 114) / 1000
        val activeInk = if ((onLight && acLum > 155) || (!onLight && acLum < 85)) baseInk else accent
        val ink = ColorUtils.blendARGB(baseInk, activeInk, act * (if (onLight && deepBlack) 0.45f else if (onLight) 0.72f else 0.48f))

        val s = size / 100f
        val cx = 50f + sin(t * 0.7f) * 1.0f
        val cy = 50f + cos(t * 0.6f) * 1.0f

        c.save()
        c.translate((width - size) / 2f, (height - size) / 2f)
        c.scale(s, s)

        // ambient halo
        val auraAl = (((if (onLight) 0.10f else 0.16f) + act * 0.18f + level * 0.12f).coerceIn(0f, 0.55f) * 255).toInt()
        if (activeInk != lastActiveInk || auraAl != lastAuraAlpha || onLight != lastLight) {
            lastActiveInk = activeInk; lastAuraAlpha = auraAl
            auraPaint.shader = RadialGradient(
                50f, 50f, 48f,
                intArrayOf(ColorUtils.setAlphaComponent(activeInk, auraAl), Color.TRANSPARENT),
                auraStops, Shader.TileMode.CLAMP
            )
        }
        c.drawCircle(cx, cy, 48f, auraPaint)

        // orbital track & counter-rotating arcs
        val rOrb = 38.5f + sin(t * 1.6f) * 0.8f + wS * 2.0f + wL * 1.2f + level * 3.0f
        ringPaint.strokeWidth = 1.4f * strokeMul
        ringPaint.color = ColorUtils.setAlphaComponent(ink, ((0.12f + act * 0.10f) * 255).toInt())
        c.drawCircle(cx, cy, rOrb, ringPaint)

        val sp1 = 34f + wL * 50f + wW * 140f + wS * 80f
        val a1 = (t * sp1 - 52f) % 360f
        val sw1 = 68f + act * 32f + wS * 26f
        arcRect.set(cx - rOrb, cy - rOrb, cx + rOrb, cy + rOrb)
        ringPaint.strokeWidth = 2.3f * strokeMul
        ringPaint.color = ColorUtils.setAlphaComponent(activeInk, ((0.48f + act * 0.44f) * 255).toInt())
        c.drawArc(arcRect, a1, sw1, false, ringPaint)

        val rIn = rOrb - 4.8f
        val a2 = (-t * sp1 * 0.72f + 125f) % 360f
        val sw2 = 42f + act * 26f
        arcRect.set(cx - rIn, cy - rIn, cx + rIn, cy + rIn)
        ringPaint.strokeWidth = 1.5f * strokeMul
        ringPaint.color = ColorUtils.setAlphaComponent(ink, ((0.24f + act * 0.30f) * 255).toInt())
        c.drawArc(arcRect, a2, sw2, false, ringPaint)

        // sculpted organic liquid core
        val baseR = 26.2f + sin(t * 1.4f) * 0.75f * wI + wL * (1.3f + level * 3.0f) + wS * (1.9f + sin(t * 6.6f) * 1.2f + level * 3.2f)
        val twoPi = (2.0 * PI).toFloat()
        for (i in 0 until segCount) {
            val a = (i.toFloat() / segCount) * twoPi
            val dI = sin(a * 2f + t * 1.1f) * 0.9f + cos(a * 3f - t * 0.85f) * 0.55f
            val dL = sin(a * 3f - t * 3.6f) * (2.0f + level * 2.6f) + cos(a * 2f + t * 2.4f) * 1.2f
            val dW = sin(a * 4f - t * 4.4f) * 2.5f + cos(a * 2f + t * 3.1f) * 1.3f
            val dS = sin(a * 3f + t * 5.0f) * (3.0f + level * 2.8f) + cos(a * 5f - t * 3.6f) * 1.5f
            val r = baseR + dI * wI + dL * wL + dW * wW + dS * wS
            bx[i] = cx + cos(a) * r
            by[i] = cy + sin(a) * r
        }
        blobPath.reset()
        blobPath.moveTo((bx[segCount - 1] + bx[0]) * 0.5f, (by[segCount - 1] + by[0]) * 0.5f)
        for (i in 0 until segCount) {
            val j = (i + 1) % segCount
            blobPath.quadTo(bx[i], by[i], (bx[i] + bx[j]) * 0.5f, (by[i] + by[j]) * 0.5f)
        }
        blobPath.close()

        if (ink != lastInk || onLight != lastLight) {
            lastInk = ink; lastLight = onLight
            val c0 = when {
                onLight && deepBlack -> ColorUtils.blendARGB(ink, Color.parseColor("#282C34"), 0.24f)
                onLight -> ColorUtils.blendARGB(ink, Color.WHITE, 0.22f)
                else -> Color.WHITE
            }
            val c2 = if (onLight) ColorUtils.blendARGB(ink, Color.BLACK, 0.25f) else ColorUtils.blendARGB(ink, Color.parseColor("#2A2E38"), 0.28f)
            corePaint.shader = RadialGradient(42f, 41f, 36f, intArrayOf(c0, ink, c2), gradStops, Shader.TileMode.CLAMP)
        }
        c.drawPath(blobPath, corePaint)

        // glossy top-left sheen
        c.save()
        c.translate(cx - 7.8f, cy - 8.4f)
        c.rotate(-33f)
        sheenPaint.alpha = ((when {
            onLight && deepBlack -> 0.06f
            onLight -> 0.22f + act * 0.14f
            else -> 0.48f
        }) * 255).toInt()
        c.drawOval(sheenRect, sheenPaint)
        c.restore()

        c.restore()
        if (!still && isAttachedToWindow && visibility == VISIBLE) {
            removeCallbacks(idleTick)
            if (mode == 0 && level < 0.01f && wL < 0.02f && wS < 0.02f && wW < 0.02f) {
                postDelayed(idleTick, 33L)
            } else {
                postInvalidateOnAnimation()
            }
        }
    }

    override fun onDetachedFromWindow() {
        removeCallbacks(idleTick)
        super.onDetachedFromWindow()
    }
}