package io.github.vibhor1102.macrion.core.processing.data.processor.sustained

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Real Android implementation of [SustainedPlatformHooks].
 *
 * API compatibility:
 * - [PowerManager.OnThermalStatusChangedListener]: API 29+ (Q), safe fallback to [ThermalLevel.NONE] on older APIs.
 * - [PowerManager.getThermalHeadroom]: API 30+ (R), returns [Float.NaN] on older APIs or when unsupported.
 * - [ComponentCallbacks2]: all supported Android API levels (`onTrimMemory` + `onLowMemory`).
 * - [ActivityManager.getMemoryInfo] & [BatteryManager]: all supported API levels, read defensively.
 *
 * Reports `isSimulated = false` — strictly real device telemetry, never fabricated savings.
 */
class AndroidSustainedPlatformHooks(
    context: Context,
) : SustainedPlatformHooks {

    private val appContext: Context = context.applicationContext
    private val powerManager: PowerManager? =
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val activityManager: ActivityManager? =
        appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
    private val batteryManager: BatteryManager? =
        appContext.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager

    private val registered = AtomicBoolean(false)
    private val listenerRef = AtomicReference<((AndroidPressureSnapshot) -> Unit)?>(null)
    private val lastThermalStatus = AtomicInteger(0)
    private val lastTrimLevel = AtomicInteger(0)

    private var thermalListener: Any? = null

    private val memoryCallbacks = object : ComponentCallbacks2 {
        override fun onConfigurationChanged(newConfig: Configuration) = Unit

        override fun onLowMemory() {
            lastTrimLevel.set(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
            emitSnapshot()
        }

        override fun onTrimMemory(level: Int) {
            lastTrimLevel.set(level)
            emitSnapshot()
        }
    }

    override fun registerListener(onChanged: (AndroidPressureSnapshot) -> Unit) {
        listenerRef.set(onChanged)
        if (!registered.compareAndSet(false, true)) return

        try {
            appContext.registerComponentCallbacks(memoryCallbacks)
        } catch (_: Throwable) {
            // Defensive: avoid crashing on restricted/test contexts.
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerManager != null) {
            try {
                lastThermalStatus.set(powerManager.currentThermalStatus)
                val listener = PowerManager.OnThermalStatusChangedListener { status ->
                    lastThermalStatus.set(status)
                    emitSnapshot()
                }
                thermalListener = listener
                powerManager.addThermalStatusListener(appContext.mainExecutor, listener)
            } catch (_: Throwable) {
                thermalListener = null
            }
        }
    }

    override fun unregisterListener() {
        listenerRef.set(null)
        if (!registered.compareAndSet(true, false)) return

        try {
            appContext.unregisterComponentCallbacks(memoryCallbacks)
        } catch (_: Throwable) {
            // Ignore double-unregister or restricted test contexts.
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerManager != null) {
            val listener = thermalListener as? PowerManager.OnThermalStatusChangedListener
            thermalListener = null
            if (listener != null) {
                try {
                    powerManager.removeThermalStatusListener(listener)
                } catch (_: Throwable) {
                    // Ignore.
                }
            }
        }
    }

    override fun currentPressureSnapshot(): AndroidPressureSnapshot {
        val rawThermal = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && powerManager != null) {
            try {
                powerManager.currentThermalStatus.also { lastThermalStatus.set(it) }
            } catch (_: Throwable) {
                lastThermalStatus.get()
            }
        } else {
            ThermalLevel.NONE.severity
        }

        val thermalHeadroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && powerManager != null) {
            try {
                powerManager.getThermalHeadroom(10)
            } catch (_: Throwable) {
                Float.NaN
            }
        } else {
            Float.NaN
        }

        val memInfo = ActivityManager.MemoryInfo()
        val availBytes = try {
            activityManager?.getMemoryInfo(memInfo)
            memInfo.availMem
        } catch (_: Throwable) {
            -1L
        }
        val memoryPressure = mapMemoryPressure(lastTrimLevel.get(), memInfo.lowMemory)

        val currentMicroAmps = try {
            batteryManager?.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
                ?: Long.MIN_VALUE
        } catch (_: Throwable) {
            Long.MIN_VALUE
        }

        val batteryTempTenthsC = try {
            val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        } catch (_: Throwable) {
            Int.MIN_VALUE
        }

        return AndroidPressureSnapshot(
            thermalLevel = mapThermalLevel(rawThermal),
            memoryPressure = memoryPressure,
            availableMemoryBytes = availBytes,
            batteryCurrentMicroAmps = currentMicroAmps,
            batteryTempTenthsC = batteryTempTenthsC,
            thermalHeadroom = thermalHeadroom,
            timestampMs = SystemClock.elapsedRealtime(),
            isSimulated = false,
        )
    }

    private fun emitSnapshot() {
        val cb = listenerRef.get() ?: return
        cb(currentPressureSnapshot())
    }

    companion object {
        internal fun mapThermalLevel(androidThermalStatus: Int): ThermalLevel = when (androidThermalStatus) {
            PowerManager.THERMAL_STATUS_NONE -> ThermalLevel.NONE
            PowerManager.THERMAL_STATUS_LIGHT -> ThermalLevel.LIGHT
            PowerManager.THERMAL_STATUS_MODERATE -> ThermalLevel.MODERATE
            PowerManager.THERMAL_STATUS_SEVERE -> ThermalLevel.SEVERE
            PowerManager.THERMAL_STATUS_CRITICAL,
            PowerManager.THERMAL_STATUS_EMERGENCY,
            PowerManager.THERMAL_STATUS_SHUTDOWN,
            -> ThermalLevel.CRITICAL
            else -> ThermalLevel.NONE
        }

        @Suppress("DEPRECATION")
        internal fun mapMemoryPressure(trimLevel: Int, isLowMemory: Boolean): MemoryPressureLevel {
            if (isLowMemory) return MemoryPressureLevel.CRITICAL
            return when {
                trimLevel >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE -> MemoryPressureLevel.CRITICAL
                trimLevel >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> MemoryPressureLevel.CRITICAL
                trimLevel >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> MemoryPressureLevel.LOW
                trimLevel >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> MemoryPressureLevel.LOW
                trimLevel >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> MemoryPressureLevel.MODERATE
                else -> MemoryPressureLevel.NORMAL
            }
        }
    }
}
