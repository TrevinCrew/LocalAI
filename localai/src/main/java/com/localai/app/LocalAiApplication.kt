package com.localai.app

import android.app.Application
import android.content.ComponentCallbacks2
import com.localai.app.engine.LocalInferenceEngine
import com.localai.app.safety.SystemSafetyGuard

/**
 * Application-level fail-safe hooks:
 * - Immediately kills llama-server on Android low-memory / trim-memory callbacks.
 * - Installs an uncaught-exception fail-safe that force-kills llama-server so no
 *   native process can ever stay orphaned holding RAM if an exception occurs.
 */
class LocalAiApplication : Application() {

    override fun onCreate() {
        super.onCreate()

        val prevHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                LocalInferenceEngine.emergencyKillSync(
                    context = this,
                    reason = "Uncaught app error (${throwable.javaClass.simpleName}) — force-unloaded model."
                )
            }
            prevHandler?.uncaughtException(thread, throwable)
        }
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
            level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE
        ) {
            if (LocalInferenceEngine.isModelLoaded()) {
                LocalInferenceEngine.emergencyKillSync(
                    context = this,
                    reason = "Android requested urgent memory trim (level $level) — unloaded model immediately."
                )
            }
        }
    }

    override fun onLowMemory() {
        super.onLowMemory()
        if (LocalInferenceEngine.isModelLoaded()) {
            LocalInferenceEngine.emergencyKillSync(
                context = this,
                reason = "Android onLowMemory() triggered — unloaded model immediately to protect device."
            )
        }
    }
}
