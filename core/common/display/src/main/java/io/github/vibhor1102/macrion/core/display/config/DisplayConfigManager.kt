/*
 * Copyright (C) 2024 Kevin Buzeau
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
@file:Suppress("DEPRECATION")
package io.github.vibhor1102.macrion.core.display.config

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.WindowInsets
import android.view.WindowManager

import io.github.vibhor1102.macrion.core.base.Dumpable
import io.github.vibhor1102.macrion.core.base.SafeBroadcastReceiver
import io.github.vibhor1102.macrion.core.base.addDumpTabulationLvl
import io.github.vibhor1102.macrion.core.base.extensions.size

import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

import java.io.PrintWriter
import java.util.concurrent.CopyOnWriteArraySet
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Provides metrics for the screen such as orientation or display size.
 * In order for the metrics to be updated upon screen rotation, you must call [startMonitoring] first. Once the metrics
 * are no longer needed, call [stopMonitoring] to release all resources.
 */
@Singleton
class DisplayConfigManager @Inject constructor(
    @ApplicationContext private val context: Context,
): Dumpable {

    /** The Android window manager. */
    private val windowManager = context.getSystemService(WindowManager::class.java)
    /** The Android display manager. */
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    /** The display to get the value from. It will always be the first one available. */
    private val display = displayManager.getDisplay(0)

    /** The listeners for display size and orientation changes. */
    private val geometryListeners = CopyOnWriteArraySet<(Context) -> Unit>()

    /** Listen to display changes directly from DisplayManager for near-instant orientation detection. */
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) = Unit
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == display.displayId) {
                onAndroidConfigurationChanged(context)
            }
        }
    }

    /** Listen to the configuration changes and calls [geometryListeners] when needed. */
    private val configChangedReceiver = object : SafeBroadcastReceiver(IntentFilter(Intent.ACTION_CONFIGURATION_CHANGED)) {
        override fun onReceive(context: Context, intent: Intent) {
            onAndroidConfigurationChanged(context)
        }
    }

    private var lastRawDisplayConfig = getCurrentDisplayConfig()
    @Volatile private var monitoring = false
    @Volatile private var cachedRotation = lastRawDisplayConfig.rotation
    private val _displayConfigFlow = MutableStateFlow(lastRawDisplayConfig)
    val displayConfigFlow: StateFlow<DisplayConfig> = _displayConfigFlow

    @Volatile var displayConfig: DisplayConfig = lastRawDisplayConfig
        private set

    /** Rotation can change before its new display configuration reaches our listeners. */
    fun isDisplayRotationCurrent(): Boolean {
        val observed = if (monitoring) cachedRotation else display.rotation
        return observed == displayConfig.rotation
    }

    /** Start the monitoring of the screen metrics. */
    fun startMonitoring(context: Context) {
        monitoring = true
        onAndroidConfigurationChanged(context)

        configChangedReceiver.register(context)
        displayManager?.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
    }

    /** Stop the monitoring of the screen metrics. All listeners will be unregistered. */
    fun stopMonitoring() {
        monitoring = false
        try {
            configChangedReceiver.unregister()
        } finally {
            try {
                displayManager.unregisterDisplayListener(displayListener)
            } finally {
                geometryListeners.clear()
            }
        }
    }

    /**
     * Register a new display geometry listener.
     *
     * @param listener the listener to be registered.
     */
    fun addDisplayGeometryListener(listener: (Context) -> Unit) {
        geometryListeners.add(listener)
    }

    /** Unregister a previously registered display geometry listener. */
    fun removeDisplayGeometryListener(listener: (Context) -> Unit) {
        geometryListeners.remove(listener)
    }

    private fun onAndroidConfigurationChanged(context: Context) {
        Log.i(TAG, "onAndroidConfigurationChanged")

        val rawConfig = getCurrentDisplayConfig()
        cachedRotation = rawConfig.rotation
        // Some devices send more than one event before their window metrics reflect a rotation.
        val previousRawConfig = lastRawDisplayConfig
        if (rawConfig == previousRawConfig) return
        val current = displayConfig
        val updated = resolveDisplayConfig(current, rawConfig, previousRawConfig.sizePx)
        lastRawDisplayConfig = rawConfig

        if (updated == current) {
            Log.i(TAG, "Same DisplayConfig, skip update")
            return
        }

        Log.i(TAG, "New DisplayConfig: $updated")
        val geometryChanged = current.rotation != updated.rotation ||
            current.sizePx != updated.sizePx
        displayConfig = updated
        _displayConfigFlow.value = updated

        if (geometryChanged) {
            geometryListeners.forEach { listener ->
                if (listener !in geometryListeners) return@forEach
                try {
                    listener(context)
                } catch (error: RuntimeException) {
                    Log.e(TAG, "Display geometry listener failed", error)
                }
            }
        }
    }

    private fun getCurrentDisplayConfig(): DisplayConfig {
        val rotation = display.rotation
        val size: Point
        val insets: WindowInsets?
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = windowManager.currentWindowMetrics
            size = metrics.bounds.size()
            insets = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) metrics.windowInsets else null
        } else {
            size = readLegacyDisplaySize()
            insets = null
        }

        return DisplayConfig(
            sizePx = size,
            orientation = size.toLayoutOrientation(rotation),
            safeInsetTopPx = getCurrentDisplaySafeInsetTop(),
            roundedCorners = Corner.entries.associateWith { corner -> readRoundedCorner(insets, corner) },
            rotation = rotation,
        )
    }

    private fun Point.toLayoutOrientation(rotation: Int): Int = when {
        x > y -> Configuration.ORIENTATION_LANDSCAPE
        x < y -> Configuration.ORIENTATION_PORTRAIT
        rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270 -> Configuration.ORIENTATION_LANDSCAPE
        else -> Configuration.ORIENTATION_PORTRAIT
    }

    /** Read the display size from Android even when no scenario is monitoring it. */
    fun readCurrentDisplaySize(): Point =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) windowManager.currentWindowMetrics.bounds.size()
        else readLegacyDisplaySize()

    private fun readLegacyDisplaySize(): Point = Point().also(display::getRealSize)

    private fun getCurrentDisplaySafeInsetTop(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) display.cutout?.safeInsetTop ?: 0 else 0

    private fun readRoundedCorner(insets: WindowInsets?, corner: Corner): DisplayRoundedCorner? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            insets?.getRoundedCorner(corner.toAndroidApiValue())?.let { cornerInfo ->
                DisplayRoundedCorner(centerPx = cornerInfo.center, radiusPx = cornerInfo.radius)
            }
        } else null

    private fun resolveDisplayConfig(current: DisplayConfig, raw: DisplayConfig, previousRawSize: Point): DisplayConfig {
        // Surface rotations are quarter-turn increments. Odd differences swap the display axes.
        val axesChanged = (current.rotation - raw.rotation) % 2 != 0
        val size = when {
            // Window metrics can still have the old dimensions when Android reports the rotation.
            axesChanged && current.sizePx == raw.sizePx -> Point(raw.sizePx.y, raw.sizePx.x)
            // Later callbacks may update insets before the window reports a new size.
            !axesChanged && previousRawSize == raw.sizePx -> current.sizePx
            else -> raw.sizePx
        }
        return raw.copy(sizePx = size, orientation = size.toLayoutOrientation(raw.rotation))
    }

    override fun dump(writer: PrintWriter, prefix: CharSequence) {
        val contentPrefix = prefix.addDumpTabulationLvl()

        writer.apply {
            append(prefix).println("* DisplayMetrics:")
            append(contentPrefix, displayConfig)
            append(contentPrefix, display)
            append(contentPrefix).append("DisplaySize: ${readCurrentDisplaySize()}").println()
        }
    }
}

/** Tag for logs */
private const val TAG = "DisplayMetrics"
