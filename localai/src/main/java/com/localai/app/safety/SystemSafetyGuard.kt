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

    // Emergency runtime RAM floor: only trips when OS is genuinely starved (< 256 MiB)
    const val RUNTIME_KILL_MIN_AVAIL_RAM_BYTES: Long = 256L * 1024L * 1024L // 256 MiB

    // Pre-flight minimum available RAM before starting llama-server
    const val PREFLIGHT_MIN_AVAIL_RAM_GB: Double = 0.50

    // Storage safety buffer kept free beyond any downloaded model file (1.5 GiB)
    const val MIN_STORAGE_HEADROOM_BYTES: Long = 1_536L * 1024L * 1024L // 1.5 GiB

    // Only block/unload on critically low unplugged battery
    const val MIN_UNPLUGGED_BATTERY_LOAD: Int = 5
    const val MIN_UNPLUGGED_BATTERY_RUNTIME_KILL: Int = 4

    // Grace period after llama-server launch while Linux reclaims cached background apps
    const val STARTUP_GRACE_PERIOD_MS: Long = 30_000L

    // Consecutive 2-second watchdog samples required before triggering an auto-kill (10s debounce)
    const val WATCHDOG_CONSECUTIVE_TRIPS_REQUIRED: Int = 5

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

        val procMemAvailBytes = readProcMemAvailableBytes()
        val effectiveAvailBytes = maxOf(mi.availMem, procMemAvailBytes)

        return DeviceHealthSnapshot(
            totalRamBytes = mi.totalMem,
            availRamBytes = effectiveAvailBytes,
            isLowMemory = mi.lowMemory,
            thermalStatus = thermal,
            thermalLabel = thermalLabel,
            batteryPercent = pct,
            isCharging = charging,
            freeStorageBytes = freeBytes
        )
    }

    private fun readProcMemAvailableBytes(): Long {
        return runCatching {
            val file = File("/proc/meminfo")
            if (!file.exists()) return@runCatching 0L
            file.useLines { lines ->
                for (line in lines) {
                    if (line.startsWith("MemAvailable:")) {
                        val parts = line.split(Regex("\\s+"))
                        val kb = parts.getOrNull(1)?.toLongOrNull() ?: return@useLines 0L
                        return@useLines kb * 1024L
                    }
                }
                0L
            }
        }.getOrDefault(0L)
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
        if (health.isLowMemory && health.availRamBytes in 1L until (512L * 1024L * 1024L)) {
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

        // Hard total-RAM ceiling for heavier models
        if (modelGb >= 7.2 && health.totalRamGb < 11.0) {
            return SafetyVerdict(
                false,
                String.format(
                    "Fail-safe blocked load: %.1f GiB 14B model requires 12–16 GB total RAM (device has %.1f GB). Use a 3B/4B or 7B/8B model instead.",
                    modelGb, health.totalRamGb
                )
            )
        }
        if (modelGb >= 6.5 && health.totalRamGb < 10.5) {
            return SafetyVerdict(
                false,
                String.format(
                    "Fail-safe blocked load: %.1f GiB 12B model requires 11+ GB total RAM (device has %.1f GB). Use a 3B/4B or 7B/8B model instead.",
                    modelGb, health.totalRamGb
                )
            )
        }

        // Only block if system is nearly exhausted right now (< 0.50 GB avail)
        if (health.availRamBytes > 0L && health.availRamGb < PREFLIGHT_MIN_AVAIL_RAM_GB) {
            return SafetyVerdict(
                false,
                String.format(
                    "Fail-safe blocked load: Only %.2f GB RAM free right now (need at least %.2f GB). Close a few apps and retry.",
                    health.availRamGb, PREFLIGHT_MIN_AVAIL_RAM_GB
                )
            )
        }

        // Prevent accidental 16K context OOM on large models
        if (modelGb >= 6.5 && contextSize > 8192) {
            return SafetyVerdict(
                false,
                "Fail-safe blocked load: Context $contextSize is too large for a 12B/14B model. Set Context to 4096 or 3072 in the Engine tab."
            )
        }

        return SafetyVerdict(true, "Hardware check passed")
    }

    /**
     * Continuous runtime watchdog check called every 2 seconds while llama-server is running.
     * Caller debounces this over WATCHDOG_CONSECUTIVE_TRIPS_REQUIRED consecutive checks.
     */
    fun checkRuntimeTripReason(health: DeviceHealthSnapshot): String? {
        if (health.availRamBytes in 1L until RUNTIME_KILL_MIN_AVAIL_RAM_BYTES) {
            return String.format(
                "Available RAM stayed under 256 MB (%.2f GB) — unloaded model automatically.",
                health.availRamGb
            )
        }
        if (health.isLowMemory && health.availRamBytes in 1L until (512L * 1024L * 1024L)) {
            return "Android entered Low Memory state (< 512 MB avail) — unloaded model to protect your phone."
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
