package com.metrowin.keyboard

import android.app.Application
import android.content.Context
import com.metrowin.keyboard.clipboard.ClipboardStore
import com.metrowin.keyboard.engine.LanguageEngine
import com.metrowin.keyboard.layout.LayoutRegistry
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** The things the input method, the settings and the services share. Created once with the process. */
class KeyboardApp : Application() {
    val prefs by lazy { Prefs(this) }
    val rules by lazy { AppRules(prefs) }
    val profiles by lazy { Profiles(prefs, File(filesDir, "profiles.json")) }
    val stats by lazy { Stats(prefs) }
    val layouts by lazy { LayoutRegistry(this) }
    val clipboard by lazy { ClipboardStore(File(filesDir, "clipboard"), { prefs.clipboardMax }, expireHours = { prefs.clipExpireHours }, writer = { clipWriter.execute(it) }) }
    private val clipWriter = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "clip-writer").apply { isDaemon = true } }
    private val engines = ConcurrentHashMap<String, LanguageEngine>()

    /** Until when (time since start-up) the clipboard and the learned words stay open after the phone's own check. */
    var unlockedUntil = 0L

    /** True while they are locked. A phone with no screen lock has nothing to check with, so nothing is locked. */
    fun locked() = prefs.lockPrivate && android.os.SystemClock.elapsedRealtime() >= unlockedUntil &&
        getSystemService(android.app.KeyguardManager::class.java).isDeviceSecure

    fun unlockIntent(c: Context) = android.content.Intent(c, com.metrowin.keyboard.settings.HelperActivity::class.java)
        .putExtra(com.metrowin.keyboard.settings.HelperActivity.EXTRA_MODE, com.metrowin.keyboard.settings.HelperActivity.MODE_UNLOCK)

    override fun onCreate() {
        super.onCreate()
        val next = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, e -> ErrorLog.add(this, e); next?.uncaughtException(thread, e) }
        runCatching { com.metrowin.keyboard.update.UpdateScheduler.sync(this) }
        runCatching { com.metrowin.keyboard.backup.AutoBackup.sync(this) }
    }

    /** The engine of [id], loading its dictionary on first use. Call from a background thread: a big dictionary takes a moment. */
    fun engine(id: String): LanguageEngine = engines.getOrPut(id) {
        LanguageEngine.load(this, layouts.get(id) ?: layouts.fallback(), prefs.customBlocked)
    }

    fun cachedEngine(id: String): LanguageEngine? = engines[id]

    /** Forget loaded engines (after a dictionary import or a change of the blocked words); they are rebuilt on next use. */
    fun reloadEngines() { engines.values.forEach { it.save() }; engines.clear() }

    fun saveEngines() { engines.values.forEach { it.save() } }

    fun saveAll() { saveEngines(); stats.save() }

    fun clearLearned() {
        engines.values.forEach { it.user.clear() }
        File(filesDir, "user").listFiles()?.forEach { it.delete() }
        File(filesDir, "history").deleteRecursively()
    }

    companion object {
        fun of(c: Context) = c.applicationContext as KeyboardApp
    }
}
