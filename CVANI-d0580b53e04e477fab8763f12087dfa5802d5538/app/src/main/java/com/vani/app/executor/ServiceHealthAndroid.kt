package com.vani.app.executor

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/** F25: the Android side of [ServiceHealth]: phone storage, settings lookups, and safe one-line calls for the service. */
object VaniHealth {
    private class PrefsStore(ctx: Context) : HealthStore {
        private val p = ctx.applicationContext.getSharedPreferences("vani_service_health", Context.MODE_PRIVATE)
        override fun read(): String = p.getString("s", "") ?: ""
        override fun write(text: String) { p.edit().putString("s", text).apply() }
    }

    @Volatile private var h: ServiceHealth? = null

    fun get(ctx: Context): ServiceHealth = h ?: synchronized(this) { h ?: ServiceHealth(PrefsStore(ctx)).also { h = it } }

    /** True when Android lists Vani's accessibility service as switched on (whether or not it is running). */
    fun enabledInSettings(ctx: Context): Boolean = runCatching {
        val on = Settings.Secure.getInt(ctx.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
        val list = Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: ""
        on && list.split(':').any { it.startsWith(ctx.packageName + "/") }
    }.getOrDefault(false)

    fun batteryExempt(ctx: Context): Boolean = runCatching {
        (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(ctx.packageName)
    }.getOrDefault(false)

    private fun screenOnAndUnlocked(ctx: Context): Boolean = runCatching {
        val on = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        val locked = (ctx.getSystemService(Context.KEYGUARD_SERVICE) as android.app.KeyguardManager).isKeyguardLocked
        on && !locked
    }.getOrDefault(false)

    // Calls from the service. Each one is wrapped so that the health log can never break the service.
    fun connected(ctx: Context) { runCatching { get(ctx).onConnected() } }
    fun stopped(ctx: Context) { runCatching { get(ctx).onStopped(enabledInSettings(ctx)) } }
    fun beat(ctx: Context) { runCatching { get(ctx).heartbeat() } }
    fun window(ctx: Context, available: Boolean) {
        runCatching { if (!available) get(ctx).onWindow(false, screenOnAndUnlocked(ctx)) else get(ctx).onWindow(true, true) }
    }

    fun report(ctx: Context): ServiceHealth.Report = get(ctx).report(
        connected = VaniAccessibilityService.connected,
        enabledInSettings = enabledInSettings(ctx),
        batteryExempt = batteryExempt(ctx),
        manufacturer = Build.MANUFACTURER ?: ""
    )

    /** The message for "the service is off" with the right hint. */
    fun offMessage(ctx: Context): String = ServiceHealth.offMessage(enabledInSettings(ctx))
}
