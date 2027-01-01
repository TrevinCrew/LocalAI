package com.localai.app

import android.app.Application
import android.content.ComponentCallbacks2
import com.localai.app.engine.LocalInferenceEngine
import com.localai.app.safety.SystemSafetyGuard

/**
 * Application-level fail-safe hooks:
 * - Only kills llama-server on genuine critical low-memory OS callbacks
 *   (TRIM_MEMORY_COMPLETE = 80 or onLowMemory), NEVER on normal backgrounding
 *   (TRIM_MEMORY_UI_HIDDEN = 20 / TRIM_MEMORY_BACKGROUND = 40).
 * - Force-kills llama-server on uncaught exceptions so no native child process leaks.
 */
class LocalAiApplication : Application() {

    override fun onCreate() {
        super.onCreate()

        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                LocalInferenceEngine.emergencyKillSync(
                    context = this,
                    reason = "Uncaught app error (${throwable.javaClass.simpleName}) — force-unloaded model.",
                    recordBanner = true
                )
            }
            prevHandler?.uncaughtException(thread, throwable)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        // IMPORTANT: Do NOT use `>= TRIM_MEMORY_RUNNING_CRITICAL (15)` because
        // TRIM_MEMORY_UI_HIDDEN (20) and TRIM_MEMORY_BACKGROUND (40) are > 15!
        @Suppress("DEPRECATION")
        if (level == ComponentCallbacks2.TRIM_MEMORY_COMPLETE) {
            if (LocalInferenceEngine.isModelLoaded()) {
                val health = SystemSafetyGuard.readHealth(this)
                if (health.availRamBytes in 1L until (384L * 1024L * 1024L)) {
                    LocalInferenceEngine.emergencyKillSync(
                        context = this,
                        reason = "Android reached critical system memory pressure (< 384 MB avail) — unloaded model to protect device.",
                        recordBanner = true
                    )
                }
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (LocalInferenceEngine.isModelLoaded()) {
            val health = SystemSafetyGuard.readHealth(this)
            if (health.isLowMemory || health.availRamBytes in 1L until (384L * 1024L * 1024L)) {
                LocalInferenceEngine.emergencyKillSync(
                    context = this,
                    reason = "Android onLowMemory() triggered (< 384 MB avail) — unloaded model immediately to protect device.",
                    recordBanner = true
                )
            }
        }
    }
}
