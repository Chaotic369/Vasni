package com.vani.app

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
        CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                    var wakeStarted = false
                    settings.prefs.collect {
                        latestPrefs = it
                        // Keep Vani always listening (also with the screen off) when the wake word is enabled.
                        if (it.wakeEnabled && !wakeStarted) { wakeStarted = true; runCatching { WakeControl.start(this@VaniApp, it.wakeEngine) } }
                    }
                }
        controller.onStatus = { overlay.showPill(it) }
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { runCatching { repo.installedApps() } }   // warm the app list so the first "open X" is fast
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
