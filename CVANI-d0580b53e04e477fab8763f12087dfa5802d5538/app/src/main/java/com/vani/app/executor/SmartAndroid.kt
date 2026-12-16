package com.vani.app.executor

import android.app.AppOpsManager
import android.app.role.RoleManager
import android.app.usage.StorageStatsManager
import android.app.usage.UsageStatsManager
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.FileObserver
import android.os.Process
import android.provider.Settings
import android.telecom.Call
import android.telecom.CallScreeningService
import com.vani.app.assistant.ClipHistory
import com.vani.app.assistant.CopyCapture
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Item 7: records what the user copies. The clipboard listener catches the copy; Android 10+ often refuses background apps the text,
 * so the text selected on screen a moment earlier (reported by the accessibility service) is the fallback, see [CopyCapture].
 */
object ClipWatcher {
    @Volatile private var started = false
    @Volatile private var lastSel: String? = null
    @Volatile private var lastSelAt = 0L

    /** Called by the accessibility service when text is selected in another app. Never called for password fields. */
    fun noteSelection(text: String?) {
        if (text.isNullOrBlank()) return
        lastSel = text.take(ClipHistory.MAX_CHARS); lastSelAt = System.currentTimeMillis()
    }

    @Synchronized fun start(c: Context) {
        if (started) return
        val app = c.applicationContext
        val cm = app.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.addPrimaryClipChangedListener { runCatching { onChanged(app, cm) } }
        started = true
    }

    private fun onChanged(app: Context, cm: ClipboardManager) {
        val clip = runCatching { cm.primaryClip }.getOrNull()
        val label = clip?.description?.label?.toString().orEmpty()
        if (label.startsWith("vani_")) return   // Vani's own paste helper and "copy it again" must not be recorded
        if (Build.VERSION.SDK_INT >= 33 && clip?.description?.extras?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE) == true) return   // password managers
        val text = if (clip != null && clip.itemCount > 0) runCatching { clip.getItemAt(0).coerceToText(app)?.toString() }.getOrNull() else null
        val pick = CopyCapture.pick(text, lastSel, lastSelAt, System.currentTimeMillis()) ?: return
        SmartStores.clips(app).add(pick.take(ClipHistory.MAX_CHARS))
    }
}

/**
 * Item 10: runs the auto-organizer rules by itself. Watches every rule's source folder; a short while after something lands
 * (so a download can finish) one pass applies all rules. A slow timer is the safety net. Works while Vani's process is running.
 */
object OrganizerWatcher {
    private val observers = ArrayList<FileObserver>()
    private val io = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "vani-organizer").apply { isDaemon = true } }
    @Volatile private var pending: ScheduledFuture<*>? = null
    @Volatile private var ctx: Context? = null
    @Volatile private var timer = false
    @Volatile var lastRun: String = "not run yet"

    @Synchronized fun refresh(c: Context) {
        ctx = c.applicationContext
        observers.forEach { runCatching { it.stopWatching() } }; observers.clear()
        val fo = FileTools.opsOrNull(c) ?: return
        val dirs = SmartStores.rules(c).load().filter { it.enabled }.map { it.from }.distinct().map { File(fo.root, it) }.filter { it.isDirectory }
        for (d in dirs) {
            @Suppress("DEPRECATION")
            val o = object : FileObserver(d.path, FileObserver.CLOSE_WRITE or FileObserver.MOVED_TO or FileObserver.CREATE) { override fun onEvent(event: Int, path: String?) { if (path != null) schedule() } }
            o.startWatching(); observers += o
        }
        if (!timer && dirs.isNotEmpty()) { timer = true; io.scheduleWithFixedDelay(Runnable { runCatching { runNow(null) } }, 5, 5, TimeUnit.MINUTES) }
        if (dirs.isNotEmpty()) schedule()
    }

    private fun schedule() { pending?.cancel(false); pending = io.schedule(Runnable { runCatching { runNow(null) } }, 20, TimeUnit.SECONDS) }

    /** One pass over all rules. Null when All files access is not granted. */
    fun runNow(c: Context?): OrganizerRun? {
        val app = c?.applicationContext ?: ctx ?: return null
        val fo = FileTools.opsOrNull(app) ?: return null
        val rules = SmartStores.rules(app).load()
        if (rules.none { it.enabled }) return OrganizerRun(emptyList(), emptyList(), 0)
        val r = synchronized(this) { Organizer(fo, fo.root).apply(rules) }
        if (r.pending > 0) schedule()
        lastRun = java.text.SimpleDateFormat("d MMM h:mm a", java.util.Locale.getDefault()).format(java.util.Date()) + ": moved ${r.moved.size}" + (if (r.failed.isEmpty()) "" else ", ${r.failed.size} failed")
        return r
    }
}

/** Item 8: installed apps as numbers for [AppRules]. */
object AppInventory {
    class Inventory(val rows: List<AppUsage>, val statsOk: Boolean)

    fun hasUsageAccess(c: Context): Boolean = runCatching {
        val ops = c.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        val mode = if (Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName)
            else @Suppress("DEPRECATION") ops.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName)
        mode == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    fun openUsageAccess(c: Context) { runCatching { c.startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } }

    fun installed(c: Context, pkg: String): Boolean = runCatching { c.packageManager.getPackageInfo(pkg, 0); true }.getOrDefault(false)

    fun load(c: Context): Inventory {
        val pm = c.packageManager
        val access = hasUsageAccess(c)
        val last = HashMap<String, Long>()
        if (access) runCatching {
            val usm = c.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val now = System.currentTimeMillis()
            usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, now - 365L * 86_400_000L, now)?.forEach { u -> if (u.lastTimeUsed > (last[u.packageName] ?: 0L)) last[u.packageName] = u.lastTimeUsed }
        }
        val ss = if (access) c.getSystemService(Context.STORAGE_STATS_SERVICE) as? StorageStatsManager else null
        val me = Process.myUserHandle()
        var statsOk = access
        val rows = pm.getInstalledApplications(0).map { ai ->
            val label = runCatching { pm.getApplicationLabel(ai).toString() }.getOrDefault(ai.packageName)
            val system = ai.flags and ApplicationInfo.FLAG_SYSTEM != 0
            val installedAt = runCatching { pm.getPackageInfo(ai.packageName, 0).firstInstallTime }.getOrDefault(0L)
            var bytes = runCatching { File(ai.sourceDir).length() }.getOrDefault(0L); var cache = 0L
            if (ss != null) {
                try { val st = ss.queryStatsForPackage(ai.storageUuid, ai.packageName, me); bytes = st.appBytes + st.dataBytes; cache = st.cacheBytes }
                catch (e: SecurityException) { statsOk = false } catch (e: Exception) { }
            }
            AppUsage(ai.packageName, label, bytes, last[ai.packageName] ?: 0L, system, installedAt, cache)
        }
        return Inventory(rows, statsOk)
    }
}

/** Item 9: the call-screening role that lets Vani reject calls from the block list. */
object ScreenerRole {
    fun held(c: Context): Boolean = Build.VERSION.SDK_INT >= 29 && runCatching { (c.getSystemService(Context.ROLE_SERVICE) as RoleManager).isRoleHeld(RoleManager.ROLE_CALL_SCREENING) }.getOrDefault(false)

    /** Opens Android's "set Vani as call screening app" prompt. False when this phone cannot offer it. */
    fun request(c: Context): Boolean = Build.VERSION.SDK_INT >= 29 && runCatching {
        val rm = c.getSystemService(Context.ROLE_SERVICE) as RoleManager
        if (!rm.isRoleAvailable(RoleManager.ROLE_CALL_SCREENING)) false
        else { c.startActivity(rm.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); true }
    }.getOrDefault(false)
}

/** Rejects incoming calls from numbers on Vani's block list. Active once the user gives Vani the call screening role. */
class VaniCallScreener : CallScreeningService() {
    override fun onScreenCall(details: Call.Details) {
        val incoming = Build.VERSION.SDK_INT < 29 || details.callDirection == Call.Details.DIRECTION_INCOMING
        val number = details.handle?.schemeSpecificPart
        val block = incoming && runCatching { SmartStores.blocklist(this).has(number) }.getOrDefault(false)
        val r = CallScreeningService.CallResponse.Builder()
        if (block) r.setDisallowCall(true).setRejectCall(true).setSkipNotification(true)
        respondToCall(details, r.build())
    }
}
