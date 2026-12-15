package io.github.xixka.qbittorrent

import android.app.Application
import io.github.xixka.qbittorrent.data.ServiceLocator
import io.github.xixka.qbittorrent.qbt.LocalEngineManager
import io.github.xixka.qbittorrent.qbt.LocalEngineService
import io.github.xixka.qbittorrent.util.LocaleUtils
import io.github.xixka.qbittorrent.util.ThemeUtils

class QBApp : Application() {
    override fun onCreate() {
        super.onCreate()
        val prefs = ServiceLocator.prefs(this)
        // Day/night mode from the appearance settings (default: follow system).
        ThemeUtils.applyThemeMode(prefs.themeMode)
        // Interface language from the appearance settings — applied before any
        // activity exists so nothing is inflated in the wrong locale. An empty
        // preference means "follow the system", which is already the default
        // and must not override a choice made in the Android 13+ system picker.
        if (prefs.appLanguage != LocaleUtils.TAG_SYSTEM) LocaleUtils.apply(prefs.appLanguage)

        // Cold-start fast path: kick off the bundled
        // engine BEFORE any activity inflates its layout, so process spawn
        // and UI construction run in parallel with the engine boot instead
        // of serially. LocalEngineService is idempotent (a STARTING/RUNNING
        // engine is never restarted by a second start request) and the
        // process is only ever created for a visible activity launch here,
        // which is an allowed foreground-service start. MainActivity keeps
        // its own call as a fallback for exotic launch paths.
        if (LocalEngineManager.isSupported(this) &&
            !LocalEngineManager.isRunning() &&
            LocalEngineManager.state != LocalEngineManager.State.STARTING
        ) {
            runCatching { LocalEngineService.start(this) }
        }
    }
}
