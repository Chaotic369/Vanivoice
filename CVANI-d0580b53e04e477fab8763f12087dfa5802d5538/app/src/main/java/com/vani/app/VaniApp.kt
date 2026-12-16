package com.vani.app

import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import android.app.Application
import android.content.Context
import com.vani.app.assistant.*
import com.vani.app.data.*
import com.vani.app.executor.OverlayManager
import com.vani.app.gemini.GeminiClient
import com.vani.app.recorder.Recorder
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.HiltAndroidApp
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import javax.inject.Inject
import javax.inject.Singleton

@HiltAndroidApp
class VaniApp : Application() {
    @Inject lateinit var settings: SettingsRepo
    @Inject lateinit var controller: Controller
    @Inject lateinit var overlay: OverlayManager
    @Inject lateinit var recorder: Recorder
    @Inject lateinit var repo: Repo
    @Inject lateinit var gemini: com.vani.app.gemini.GeminiClient
    @Volatile var latestPrefs: Prefs = Prefs()
        val live: LiveSession by lazy { LiveSession(this) }

    override fun onCreate() {
        super.onCreate()
        runCatching { com.vani.app.assistant.MicFx.init(this) }   // saved noise / echo cleaning level
        runCatching { com.vani.app.data.SpeedLog.attachFile(java.io.File(filesDir, "speed_log.jsonl")) }   // F18
        com.vani.app.executor.ScreenRules.provider = { settings.userRulesCache }
        com.vani.app.executor.SelfHeal.known = { pkg -> com.vani.app.assistant.AppCatalog.known(this, pkg) }
        com.vani.app.executor.SelfHeal.onHealed = { pkg, old, fixed ->   // save the repaired target into every task of that app that used the old one
            CoroutineScope(Dispatchers.IO).launch {
                runCatching {
                    repo.snapshot().second.filter { it.packageName == pkg && it.steps.any { s -> s.target == old } }.forEach { a ->
                        repo.saveAction(a.copy(steps = a.steps.map { s -> if (s.target == old) s.copy(target = fixed) else s }))
                    }
                }
            }
        }
        com.vani.app.executor.ScreenIndex.onRead = { pkg, nodes -> CoroutineScope(Dispatchers.IO).launch { runCatching { com.vani.app.assistant.AppCatalog.learn(this@VaniApp, pkg, nodes) } } }   // node search in the task editor   // "ON <text> => TAP <label>" rules, enforced by the step executor
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                    var wakeStarted = false
                    settings.prefs.collect {
                        latestPrefs = it
                        // Keep Vani always listening (also with the screen off) when the wake word is enabled.
                        if (it.wakeEnabled && !wakeStarted) { wakeStarted = true; runCatching { WakeControl.start(this@VaniApp, it.wakeEngine) } }
                    }
                }
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch { com.vani.app.assistant.Understand.warmUp() }   // Hindi / Hinglish vocabulary + regexes, started first so no spoken command waits for it
        // Rewrite vani_memory.json whenever a rule or saved action changes (and once at start).
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            combine(settings.prefs.map { it.userRules }, repo.actions) { rules, actions -> rules to actions }
                .distinctUntilChanged()
                .collect { (rules, actions) -> runCatching { com.vani.app.data.MemoryFile.write(this@VaniApp, rules, actions) } }
        }
        com.vani.app.data.CloudSync.start(this)
        controller.onStatus = { overlay.showPill(it) }
        runCatching { com.vani.app.executor.ClipWatcher.start(this) }                 // clipboard history (item 7)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { runCatching { com.vani.app.executor.OrganizerWatcher.refresh(this@VaniApp) } }   // auto-organizer rules (item 10)
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            runCatching { repo.installedApps() }                                       // app list
            runCatching { repo.warm() }                                                // saved actions, shortcuts, phone contacts
            runCatching { repo.matcher().match("open warm up") }                       // compiles the ~40 control patterns and the matcher before the first real command
            runCatching { if (!settings.geminiKey().isNullOrBlank()) gemini.preconnect() }
            runCatching { com.vani.app.executor.ScreenOcr.warm() }
        }   // everything the first command would otherwise build, built now, off the main thread
    }
    companion object { fun get(c: Context) = c.applicationContext as VaniApp }
}

@Module @InstallIn(SingletonComponent::class)
object AppModule {
    @Provides @Singleton fun db(@ApplicationContext c: Context) = VaniDb.build(c)
    @Provides @Singleton fun settings(@ApplicationContext c: Context) = SettingsRepo(c)
    @Provides @Singleton fun repo(@ApplicationContext c: Context, db: VaniDb) = Repo(c, db.dao())
    @Provides @Singleton fun gemini(s: SettingsRepo) = GeminiClient(s)
    @Provides @Singleton fun controller(@ApplicationContext c: Context, r: Repo, s: SettingsRepo, g: GeminiClient) = Controller(c, r, s, g)
    @Provides @Singleton fun overlay(@ApplicationContext c: Context) = OverlayManager(c)
    @Provides @Singleton fun recorder(@ApplicationContext c: Context) = Recorder(c.packageName)
}
