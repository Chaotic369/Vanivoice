package com.vani.app.executor

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.*
import com.vani.app.VaniApp
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.coroutines.launch

/** The orb card grows into a setting, file or browser panel. In blackout the panel takes the orb's place. */
object MorphPanel {
    private val main = Handler(Looper.getMainLooper())
    private var view: View? = null
    private val closer = Runnable { close() }
    private var keepMs = 4000L

    private fun arg(a: JsonObject, k: String) = (a[k] as? JsonPrimitive)?.contentOrNull.orEmpty()
    private fun kind(name: String) = when {
        name == "system_action" || name == "system_control" -> "setting"
        "file" in name || name == "organizer" -> "files"
        else -> null
    }

    fun start(app: VaniApp, name: String, a: JsonObject) {
        val k = kind(name) ?: return
        main.post {
            val what = arg(a, "action").ifBlank { arg(a, "key") }.ifBlank { arg(a, "query") }.ifBlank { name }
            show(app, what.replace('_', ' '), label(app, "Working…"), LinearLayout.LayoutParams.WRAP_CONTENT, 12_000L)
        }
    }

    fun done(app: VaniApp, name: String, a: JsonObject, ok: Boolean, note: String) {
        val k = kind(name) ?: return
        main.post {
            val title = arg(a, "action").ifBlank { arg(a, "key") }.ifBlank { arg(a, "query") }.ifBlank { name }.replace('_', ' ')
            val body = LinearLayout(app).apply { orientation = LinearLayout.VERTICAL }
            if (k == "setting" && ok && arg(a, "key").ifBlank { arg(a, "action") }.lowercase() in TOGGLES) body.tag = "compact"
            val paths = if (k == "files") Regex("(?m)^(.+?) \\([^)]*\\):").findAll(note).map { it.groupValues[1] }.take(5).toList() else emptyList()
            val key = arg(a, "key").ifBlank { arg(a, "action") }.lowercase()
            val on = if (k == "setting") state(app, key) ?: fromText(arg(a, "value"), note) else null
            if (k == "setting" && ok && key in TOGGLES && on != null) {
                body.addView(toggleRow(app, key, title, on))
            } else if (k == "setting") {
                body.addView(LinearLayout(app).apply {
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    addView(iconView(app, key), LinearLayout.LayoutParams(dp(app, 30), dp(app, 30)))
                    addView(label(app, (if (ok) "" else "✕ ") + note.removePrefix("VERIFIED: ").take(90)), LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(app, 12) })
                })
            } else if (paths.isEmpty()) {
                body.addView(label(app, (if (ok) "✓ " else "✕ ") + note.removePrefix("VERIFIED: ").take(120)))
            }
            paths.forEach { p ->
                body.addView(label(app, "📄 " + p.substringAfterLast('/')).apply {
                    setPadding(0, dp(app, 10), 0, dp(app, 10))
                    setOnClickListener { stay(); runCatching { FileTools.run(app, "open") { key -> if (key == "path") p else "" } } }
                })
            }
            show(app, if (body.childCount == 1 && k == "setting" && key in TOGGLES && on != null) "" else title, body, LinearLayout.LayoutParams.WRAP_CONTENT, if (k == "setting") 1500L else 20_000L)
        }
    }

    fun close() {
        main.removeCallbacks(closer)
        val v = view ?: return
        view = null
        VaniApp.get(v.context).overlay.morph(null)
        BlackoutOverlay.panelMode(false, false)
    }

    fun show(app: VaniApp, title: String, body: View, height: Int, ms: Long, wide: Boolean = false) {
        close()
        val dark = BlackoutOverlay.black
        val box = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(app, 14), dp(app, 10), dp(app, 14), dp(app, 10))
            background = GradientDrawable().apply { cornerRadius = dp(app, 26).toFloat(); setColor(Color.parseColor(if (ink(app) == Color.parseColor("#111827")) "#FFFFFF" else "#15171C")); setStroke(dp(app, 1), Color.parseColor("#22FFFFFF")) }
        }
        if (title.isNotBlank()) box.addView(label(app, title.replaceFirstChar { it.uppercase() }).apply {
            textSize = 15f; setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(0, 0, 0, dp(app, 8))
        })
        box.addView(body, LinearLayout.LayoutParams(-1, height))
        val compact = body.tag == "compact"
        if (compact) {
            box.tag = "compact"
            box.setPadding(dp(app, 10), dp(app, 4), dp(app, 10), dp(app, 4))
        }
        view = box
        keepMs = ms
        BlackoutOverlay.panelMode(true, true)
        app.overlay.morph(box, wide)
        stay()
    }

    private val TOGGLES = setOf("wifi", "bluetooth", "airplane", "hotspot", "flashlight", "torch", "dnd", "rotation")

    /** The phone's real state where Android lets an app read it, otherwise null. */
    private fun state(c: Context, key: String): Boolean? = runCatching {
        val cr = c.contentResolver
        when (key) {
            "wifi" -> c.getSystemService(android.net.wifi.WifiManager::class.java).isWifiEnabled
            "bluetooth" -> android.provider.Settings.Global.getInt(cr, "bluetooth_on") != 0
            "airplane" -> android.provider.Settings.Global.getInt(cr, "airplane_mode_on") != 0
            "rotation" -> android.provider.Settings.System.getInt(cr, "accelerometer_rotation") != 0
            "dnd" -> c.getSystemService(android.app.NotificationManager::class.java).currentInterruptionFilter > 1
            else -> null
        }
    }.getOrNull()

    private fun fromText(value: String, note: String): Boolean? {
        val t = if (value.lowercase() in listOf("on", "off", "true", "false")) value.lowercase() else note.lowercase()
        return when {
            t == "true" || Regex("\\bon\\b").containsMatchIn(t) -> true
            t == "false" || Regex("\\boff\\b").containsMatchIn(t) -> false
            else -> null
        }
    }

    // Line icons on a 24 x 24 grid.
    private val ICONS = mapOf(
        "wifi" to "M5 12.5a10 10 0 0 1 14 0M8.5 16a5 5 0 0 1 7 0M2 9a15 15 0 0 1 20 0M12 20h.01",
        "bluetooth" to "M7 7l10 10l-5 5V2l5 5L7 17",
        "airplane" to "M17.8 19.2L16 11l3.5-3.5C21 6 21.5 4 21 3c-1-.5-3 0-4.5 1.5L13 8L4.8 6.2c-.5-.1-.9.1-1.1.5l-.3.5c-.2.5-.1 1 .3 1.3L9 12l-2 3H4l-1 1l3 2l2 3l1-1v-3l3-2l3.5 5.3c.3.4.8.5 1.3.3l.5-.2c.4-.3.6-.7.5-1.2z",
        "hotspot" to "M12 12h.01M8.5 15.5a5 5 0 0 1 0-7M15.5 8.5a5 5 0 0 1 0 7M5.6 18.4a9 9 0 0 1 0-12.8M18.4 5.6a9 9 0 0 1 0 12.8",
        "flashlight" to "M7 3h10v4l-2.5 4v9a1 1 0 0 1-1 1h-3a1 1 0 0 1-1-1v-9L7 7zM7 7h10M12 13v2",
        "dnd" to "M12 3a9 9 0 1 0 0 18a9 9 0 1 0 0-18M8 12h8",
        "rotation" to "M3 12a9 9 0 0 1 15.5-6.2L21 8M21 3v5h-5M21 12a9 9 0 0 1-15.5 6.2L3 16M3 21v-5h5",
        "brightness" to "M12 8a4 4 0 1 0 0 8a4 4 0 1 0 0-8M12 2v2M12 20v2M2 12h2M20 12h2M4.9 4.9l1.4 1.4M17.7 17.7l1.4 1.4M4.9 19.1l1.4-1.4M17.7 6.3l1.4-1.4",
        "volume" to "M11 5L6 9H3v6h3l5 4zM15.5 8.5a5 5 0 0 1 0 7M19 5a10 10 0 0 1 0 14",
        "media" to "M9 18V5l12-2v13M6 15a3 3 0 1 0 0 6a3 3 0 1 0 0-6M18 13a3 3 0 1 0 0 6a3 3 0 1 0 0-6",
        "other" to "M4 6h10M18 6h2M16 4v4M4 12h2M10 12h10M8 10v4M4 18h12M20 18h0M18 16v4",
    )

    private fun iconView(c: Context, key: String): View {
        val name = if (key == "torch") "flashlight" else key
        return SvgIconView(c, ICONS[name] ?: ICONS.getValue("other"), filled = false).apply {
            setPadding(dp(c, 4), dp(c, 4), dp(c, 4), dp(c, 4))
            tint = ink(c)
        }
    }

    private fun round(color: Int, r: Float) = GradientDrawable().apply { setColor(color); cornerRadius = r }

    /** Icon, name, On/Off and a switch. Tapping anywhere on the row changes the real setting. */
    private fun toggleRow(app: VaniApp, key: String, title: String, start: Boolean): View {
        var on = start
        val accent = runCatching { Color.parseColor(app.latestPrefs.accent) }.getOrDefault(Color.parseColor("#7C5CFF"))
            .let { if (androidx.core.graphics.ColorUtils.calculateLuminance(it) < 0.08) Color.parseColor("#3B82F6") else it }
        val grey = Color.parseColor("#59808691")
        val icon = iconView(app, key)
        val sub = label(app, "").apply { textSize = 11f; alpha = 0.65f }
        val track = FrameLayout(app)
        val thumb = View(app).apply { background = round(Color.WHITE, dp(app, 9).toFloat()); elevation = dp(app, 2).toFloat() }
        track.addView(thumb, FrameLayout.LayoutParams(dp(app, 18), dp(app, 18)).apply { leftMargin = dp(app, 3); topMargin = dp(app, 3) })
        fun paint() {
            sub.text = if (on) "On" else "Off"; sub.setTextColor(if (on) accent else ink(app)); sub.alpha = if (on) 1f else 0.55f
            track.background = round(if (on) accent else grey, dp(app, 12).toFloat())
            thumb.translationX = if (on) dp(app, 16).toFloat() else 0f
        }
        paint()
        val names = LinearLayout(app).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(app, title.replaceFirstChar { it.uppercase() }).apply { textSize = 13f; setTypeface(typeface, android.graphics.Typeface.BOLD) })
            addView(sub)
        }
        return LinearLayout(app).apply {
            gravity = android.view.Gravity.CENTER_VERTICAL
            setPadding(dp(app, 2), dp(app, 2), dp(app, 2), dp(app, 2))
            addView(icon, LinearLayout.LayoutParams(dp(app, 30), dp(app, 30)))
            addView(names, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = dp(app, 12) })
            addView(track, LinearLayout.LayoutParams(dp(app, 40), dp(app, 24)))
            setOnClickListener {
                isEnabled = false; on = !on; paint(); stay()
                app.live.scope.launch {
                    app.live.runLocalTool("system_action", kotlinx.serialization.json.buildJsonObject {
                        put("key", kotlinx.serialization.json.JsonPrimitive(key))
                        put("value", kotlinx.serialization.json.JsonPrimitive(if (on) "on" else "off"))
                    })
                    main.post { stay() }
                }
            }
        }
    }

    fun stay() { main.removeCallbacks(closer); main.postDelayed(closer, keepMs) }
    private fun ink(c: Context) = if (BlackoutOverlay.black || (c.applicationContext as VaniApp).latestPrefs.overlayBg.lowercase() != "#ffffff")
        Color.parseColor("#F2F4F8") else Color.parseColor("#111827")
    private fun label(c: Context, s: String) = TextView(c).apply { text = s; textSize = 13f; setTextColor(ink(c)) }
    private fun dp(c: Context, v: Int) = (v * c.resources.displayMetrics.density).toInt()
}
