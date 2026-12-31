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
        val ramStr = String.format("%.1f/%.1fGB avail", availRamGb, totalRamGb)
        val batStr = if (batteryPercent >= 0) "$batteryPercent%${if (isCharging) "⚡" else ""}" else "?"
        return "🛡 $ramStr • $thermalLabel • Bat $batStr"
    }
}

data class SafetyVerdict(
    val allowed: Boolean,
    val reason: String
)

/**
 * Calibrated hardware & OS fail-safe guard for LocalAI on Android.
 *
 * Tuned for real Android memory behavior (where cached background apps keep
 * ActivityManager.MemoryInfo.availMem around 2-4 GB until reclaimed on demand)
 * while still protecting against genuine OOM, critical overheating, 0% battery
 * shutdowns, disk exhaustion, and crash loops.
 */
object SystemSafetyGuard {

    // Emergency runtime RAM floor: only trips when OS is genuinely starved (< 512 MiB)
    const val RUNTIME_KILL_MIN_AVAIL_RAM_BYTES: Long = 512L * 1024L * 1024L // 512 MiB

    // Pre-flight minimum available RAM before starting llama-server
    const val PREFLIGHT_MIN_AVAIL_RAM_GB: Double = 0.75

    // Storage safety buffer kept free beyond any downloaded model file (1.5 GiB)
    const val MIN_STORAGE_HEADROOM_BYTES: Long = 1_536L * 1024L * 1024L // 1.5 GiB

    // Only block/unload on critically low unplugged battery
    const val MIN_UNPLUGGED_BATTERY_LOAD: Int = 5
    const val MIN_UNPLUGGED_BATTERY_RUNTIME_KILL: Int = 4

    // Grace period after llama-server launch while Linux reclaims cached background apps
    const val STARTUP_GRACE_PERIOD_MS: Long = 20_000L

    // Consecutive 2-second watchdog samples required before triggering an auto-kill
    const val WATCHDOG_CONSECUTIVE_TRIPS_REQUIRED: Int = 3

    // Idle timeout after which llama-server is auto-unloaded to save RAM & battery
    const val IDLE_AUTO_UNLOAD_MS: Long = 15L * 60L * 1000L // 15 minutes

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
            PowerManager.THERMAL_STATUS_SEVERE -> "Warm+"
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
     * Pre-flight check before launching llama-server.
     * Allows normal Android cached RAM levels while blocking genuinely unsafe conditions.
     */
    fun checkCanLoadModel(
        health: DeviceHealthSnapshot,
        modelFileBytes: Long,
        contextSize: Int
    ): SafetyVerdict {
        if (health.isLowMemory) {
            return SafetyVerdict(false, "Fail-safe blocked load: Android reports critical LOW MEMORY. Close heavy apps first.")
        }

        if (health.thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL) {
            return SafetyVerdict(false, "Fail-safe blocked load: Device temperature is ${health.thermalLabel}. Let the phone cool briefly.")
        }

        if (health.batteryPercent in 0..MIN_UNPLUGGED_BATTERY_LOAD && !health.isCharging) {
            return SafetyVerdict(
                false,
                "Fail-safe blocked load: Battery is critically low (${health.batteryPercent}%, unplugged). Plug in first."
            )
        }

        val modelGb = modelFileBytes / (1024.0 * 1024.0 * 1024.0)

        // Hard total-RAM ceiling: 14B (~7.5-9 GiB) requires a 12-16 GB class phone
        if (modelGb >= 7.2 && health.totalRamGb < 11.0) {
            return SafetyVerdict(
                false,
                String.format(
                    "Fail-safe blocked load: %.1f GiB 14B model requires 12–16 GB total RAM (device has %.1f GB). Use an 8B model instead.",
                    modelGb, health.totalRamGb
                )
            )
        }

        // Only block if system is nearly exhausted right now (< 0.75 GB avail)
        if (health.availRamBytes > 0L && health.availRamGb < PREFLIGHT_MIN_AVAIL_RAM_GB) {
            return SafetyVerdict(
                false,
                String.format(
                    "Fail-safe blocked load: Only %.2f GB RAM free right now (need at least %.2f GB). Close a few apps and retry.",
                    health.availRamGb, PREFLIGHT_MIN_AVAIL_RAM_GB
                )
            )
        }

        // Prevent accidental 16K context OOM on a 14B model
        if (modelGb >= 7.2 && contextSize > 8192) {
            return SafetyVerdict(
                false,
                "Fail-safe blocked load: Context $contextSize is too large for a 14B model. Set Context to 4096 or 6144 in the Engine tab."
            )
        }

        return SafetyVerdict(true, "Hardware check passed")
    }

    /**
     * Continuous runtime watchdog check called every 2 seconds while llama-server is running.
     * Caller debounces this over WATCHDOG_CONSECUTIVE_TRIPS_REQUIRED consecutive checks.
     */
    fun checkRuntimeTripReason(health: DeviceHealthSnapshot): String? {
        if (health.isLowMemory) {
            return "Android entered Low Memory state — unloaded model to protect your phone."
        }
        if (health.availRamBytes in 1L until RUNTIME_KILL_MIN_AVAIL_RAM_BYTES) {
            return String.format(
                "Available RAM stayed under 512 MB (%.2f GB) — unloaded model automatically.",
                health.availRamGb
            )
        }
        if (health.thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL) {
            return "Phone temperature reached ${health.thermalLabel} — unloaded model to prevent overheating."
        }
        if (health.batteryPercent in 0..MIN_UNPLUGGED_BATTERY_RUNTIME_KILL && !health.isCharging) {
            return "Battery dropped to ${health.batteryPercent}% (unplugged) — unloaded model to save power."
        }
        return null
    }

    /**
     * Pre-flight storage check before downloading or importing a GGUF file.
     * Keeps a 1.5 GiB OS safety buffer so phone storage cannot fill to 0 bytes.
     */
    fun checkCanStoreBytes(health: DeviceHealthSnapshot, neededBytes: Long): SafetyVerdict {
        val safeNeed = neededBytes.coerceAtLeast(0L) + MIN_STORAGE_HEADROOM_BYTES
        if (health.freeStorageBytes > 0L && health.freeStorageBytes < safeNeed) {
            val needGb = safeNeed / (1024.0 * 1024.0 * 1024.0)
            return SafetyVerdict(
                false,
                String.format(
                    "Need %.1f GB free storage (model + 1.5 GB OS safety buffer), only %.1f GB available. Free up space or delete unused models.",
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
