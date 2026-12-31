package com.localai.app.safety

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.StatFs
import java.io.File

data class DeviceHealthSnapshot(
    val totalRamBytes: Long,
    val availRamBytes: Long,
    val isLowMemory: Boolean,
    val thermalStatus: Int,
    val thermalLabel: String,
    val batteryPercent: Int,
    val isCharging: Boolean,
    val freeStorageBytes: Long
) {
    val totalRamGb: Double get() = totalRamBytes / (1024.0 * 1024.0 * 1024.0)
    val availRamGb: Double get() = availRamBytes / (1024.0 * 1024.0 * 1024.0)
    val freeStorageGb: Double get() = freeStorageBytes / (1024.0 * 1024.0 * 1024.0)

    fun summaryBadge(): String {
        val ramStr = String.format("%.1f/%.1fGB free", availRamGb, totalRamGb)
        val batStr = if (batteryPercent >= 0) "$batteryPercent%${if (isCharging) "⚡" else ""}" else "?"
        return "🛡 $ramStr • $thermalLabel • Bat $batStr"
    }
}

data class SafetyVerdict(
    val allowed: Boolean,
    val reason: String
)

/**
 * Multi-layer hardware & OS fail-safe guard for LocalAI.
 *
 * Protects the phone from OOM pressure, thermal overheating, low-battery shutdowns,
 * disk exhaustion, and crash loops during local llama.cpp inference.
 */
object SystemSafetyGuard {

    // Minimum free system RAM required while llama-server is running before auto-kill triggers
    const val RUNTIME_KILL_MIN_AVAIL_RAM_BYTES: Long = 1_536L * 1024L * 1024L // 1.5 GiB

    // Minimum free storage headroom required beyond any model download size
    const val MIN_STORAGE_HEADROOM_BYTES: Long = 4L * 1024L * 1024L * 1024L // 4.0 GiB

    // Minimum battery % (when unplugged) to allow heavy local LLM inference
    const val MIN_UNPLUGGED_BATTERY_LOAD: Int = 12
    const val MIN_UNPLUGGED_BATTERY_RUNTIME_KILL: Int = 8

    // Idle timeout after which llama-server is auto-unloaded to free RAM & stay cool
    const val IDLE_AUTO_UNLOAD_MS: Long = 10L * 60L * 1000L // 10 minutes

    private const val PREFS_NAME = "localai_safety_guard"
    private const val KEY_DIRTY_ENGINE = "engine_dirty_running"
    private const val KEY_LAST_FAILSAFE = "last_failsafe_reason"

    fun readHealth(context: Context, storageDir: File? = null): DeviceHealthSnapshot {
        val appCtx = context.applicationContext
        val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)

        val pm = appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager
        val thermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching { pm.currentThermalStatus }.getOrDefault(PowerManager.THERMAL_STATUS_NONE)
        } else {
            0
        }
        val thermalLabel = when (thermal) {
            PowerManager.THERMAL_STATUS_NONE -> "Cool"
            PowerManager.THERMAL_STATUS_LIGHT -> "Warm"
            PowerManager.THERMAL_STATUS_MODERATE -> "Moderate"
            PowerManager.THERMAL_STATUS_SEVERE -> "HOT (Severe)"
            PowerManager.THERMAL_STATUS_CRITICAL -> "CRITICAL"
            PowerManager.THERMAL_STATUS_EMERGENCY -> "EMERGENCY"
            PowerManager.THERMAL_STATUS_SHUTDOWN -> "SHUTDOWN"
            else -> "OK"
        }

        val batteryIntent = runCatching {
            appCtx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val pct = if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else -1
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL

        val dir = storageDir ?: (appCtx.getExternalFilesDir(null) ?: appCtx.filesDir)
        val freeBytes = runCatching {
            val stat = StatFs(dir.absolutePath)
            stat.availableBytes
        }.getOrDefault(0L)

        return DeviceHealthSnapshot(
            totalRamBytes = mi.totalMem,
            availRamBytes = mi.availMem,
            isLowMemory = mi.lowMemory,
            thermalStatus = thermal,
            thermalLabel = thermalLabel,
            batteryPercent = pct,
            isCharging = charging,
            freeStorageBytes = freeBytes
        )
    }

    /**
     * Pre-flight check before launching llama-server for a given GGUF file.
     */
    fun checkCanLoadModel(
        health: DeviceHealthSnapshot,
        modelFileBytes: Long,
        contextSize: Int
    ): SafetyVerdict {
        if (health.isLowMemory) {
            return SafetyVerdict(false, "Fail-safe blocked load: Android reports LOW MEMORY right now. Close background apps first.")
        }

        if (health.thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            return SafetyVerdict(false, "Fail-safe blocked load: Device temperature is ${health.thermalLabel}. Let the phone cool down first.")
        }

        if (health.batteryPercent in 0..MIN_UNPLUGGED_BATTERY_LOAD && !health.isCharging) {
            return SafetyVerdict(
                false,
                "Fail-safe blocked load: Battery is ${health.batteryPercent}% (unplugged). Plug in or charge above $MIN_UNPLUGGED_BATTERY_LOAD%."
            )
        }

        val modelGb = modelFileBytes / (1024.0 * 1024.0 * 1024.0)

        // Hard total-RAM ceiling so oversized models cannot thrash smaller devices
        if (modelGb >= 7.2 && health.totalRamGb < 11.5) {
            return SafetyVerdict(
                false,
                String.format(
                    "Fail-safe blocked load: %.1f GiB model is too large for %.1f GB total RAM. Use an 8B model instead.",
                    modelGb, health.totalRamGb
                )
            )
        }

        // Require enough currently available RAM for safe mmap working set + KV cache + OS headroom
        val minAvailGb = when {
            modelGb >= 7.2 -> 3.5 // 14B model
            modelGb >= 6.0 -> 3.0 // 12B model
            else -> 2.5           // 8B/9B model
        }
        if (health.availRamGb < minAvailGb) {
            return SafetyVerdict(
                false,
                String.format(
                    "Fail-safe blocked load: Only %.1f GB RAM currently free (need %.1f GB free for %.1f GiB model). Close other apps first.",
                    health.availRamGb, minAvailGb, modelGb
                )
            )
        }

        // Guard against extreme context window on 14B models
        if (modelGb >= 7.2 && contextSize > 6144) {
            return SafetyVerdict(
                false,
                "Fail-safe blocked load: Context $contextSize is too high for a 14B model on 16 GB RAM. Lower context to 4096 in the Engine tab."
            )
        }

        return SafetyVerdict(true, "Hardware check passed")
    }

    /**
     * Continuous runtime watchdog check called periodically while llama-server is alive.
     * Returns a non-null trigger reason if llama-server MUST be killed immediately.
     */
    fun checkRuntimeTripReason(health: DeviceHealthSnapshot): String? {
        if (health.isLowMemory) {
            return "Android entered Low Memory state — unloaded model to protect your phone."
        }
        if (health.availRamBytes in 1L until RUNTIME_KILL_MIN_AVAIL_RAM_BYTES) {
            return String.format(
                "Free RAM dropped to %.2f GB (below 1.5 GB safety floor) — unloaded model automatically.",
                health.availRamGb
            )
        }
        if (health.thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            return "Phone temperature reached ${health.thermalLabel} — unloaded model to prevent overheating."
        }
        if (health.batteryPercent in 0..MIN_UNPLUGGED_BATTERY_RUNTIME_KILL && !health.isCharging) {
            return "Battery dropped to ${health.batteryPercent}% (unplugged) — unloaded model to prevent phone shutdown."
        }
        return null
    }

    /**
     * Pre-flight storage check before downloading or importing a GGUF file.
     */
    fun checkCanStoreBytes(health: DeviceHealthSnapshot, neededBytes: Long): SafetyVerdict {
        val safeNeed = neededBytes.coerceAtLeast(0L) + MIN_STORAGE_HEADROOM_BYTES
        if (health.freeStorageBytes > 0L && health.freeStorageBytes < safeNeed) {
            val needGb = safeNeed / (1024.0 * 1024.0 * 1024.0)
            return SafetyVerdict(
                false,
                String.format(
                    "Fail-safe blocked download: Need %.1f GB free storage (includes 4 GB OS safety buffer), only %.1f GB available.",
                    needGb, health.freeStorageGb
                )
            )
        }
        return SafetyVerdict(true, "Storage headroom OK")
    }

    // === Crash-Loop / Unclean-Exit Circuit Breaker ===

    fun markEngineRunning(context: Context, running: Boolean) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_DIRTY_ENGINE, running)
            .commit()
    }

    fun consumeUncleanShutdownFlag(context: Context): Boolean {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val wasDirty = prefs.getBoolean(KEY_DIRTY_ENGINE, false)
        if (wasDirty) {
            prefs.edit().putBoolean(KEY_DIRTY_ENGINE, false).apply()
        }
        return wasDirty
    }

    fun recordFailSafeEvent(context: Context, reason: String) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_LAST_FAILSAFE, reason)
            .apply()
    }

    fun consumeLastFailSafeEvent(context: Context): String? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val msg = prefs.getString(KEY_LAST_FAILSAFE, null)
        if (msg != null) {
            prefs.edit().remove(KEY_LAST_FAILSAFE).apply()
        }
        return msg
    }
}
