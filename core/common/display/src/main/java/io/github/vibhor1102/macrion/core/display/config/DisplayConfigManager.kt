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
import android.view.WindowManager

import io.github.vibhor1102.macrion.core.base.Dumpable
import io.github.vibhor1102.macrion.core.base.SafeBroadcastReceiver
import io.github.vibhor1102.macrion.core.base.addDumpTabulationLvl

import dagger.hilt.android.qualifiers.ApplicationContext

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

    @Volatile var displayConfig: DisplayConfig = lastRawDisplayConfig
        private set

    /** Rotation can change before its new display configuration reaches our listeners. */
    fun isDisplayRotationCurrent(): Boolean = display.rotation == displayConfig.rotation

    /** Start the monitoring of the screen metrics. */
    fun startMonitoring(context: Context) {
        onAndroidConfigurationChanged(context)

        configChangedReceiver.register(context)
        displayManager?.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
    }

    /** Stop the monitoring of the screen metrics. All listeners will be unregistered. */
    fun stopMonitoring() {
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
        return DisplayConfig(
            sizePx = readCurrentDisplaySize(),
            orientation = rotation.toOrientation(),
            safeInsetTopPx = getCurrentDisplaySafeInsetTop(),
            roundedCorners = buildMap {
                put(Corner.TOP_LEFT, getCurrentDisplayRoundedCorner(Corner.TOP_LEFT))
                put(Corner.TOP_RIGHT, getCurrentDisplayRoundedCorner(Corner.TOP_RIGHT))
                put(Corner.BOTTOM_LEFT, getCurrentDisplayRoundedCorner(Corner.BOTTOM_LEFT))
                put(Corner.BOTTOM_RIGHT, getCurrentDisplayRoundedCorner(Corner.BOTTOM_RIGHT))
            },
            rotation = rotation,
        )
    }

    /**  @return the orientation of the screen. */
    private fun Int.toOrientation(): Int = when (this) {
        Surface.ROTATION_0, Surface.ROTATION_180 -> Configuration.ORIENTATION_PORTRAIT
        Surface.ROTATION_90, Surface.ROTATION_270 -> Configuration.ORIENTATION_LANDSCAPE
        else -> Configuration.ORIENTATION_UNDEFINED
    }

    /** Read the display size from Android even when no scenario is monitoring it. */
    fun readCurrentDisplaySize(): Point =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            windowManager.currentWindowMetrics.bounds.let { windowBound ->
                Point(windowBound.width(), windowBound.height())
            }
        } else {
            val realSize = Point()
            display.getRealSize(realSize)
            realSize
        }

    private fun getCurrentDisplaySafeInsetTop(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) display.cutout?.safeInsetTop ?: 0 else 0

    /** @return the rounded corner of the given position. Returns null if there is none. */
    private fun getCurrentDisplayRoundedCorner(corner: Corner): DisplayRoundedCorner? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            windowManager.currentWindowMetrics.windowInsets
                .getRoundedCorner(corner.toAndroidApiValue())?.let { cornerInfo ->
                    DisplayRoundedCorner(centerPx = cornerInfo.center, radiusPx = cornerInfo.radius)
                }
        } else null

    private fun resolveDisplayConfig(current: DisplayConfig, raw: DisplayConfig, previousRawSize: Point): DisplayConfig {
        val size = when {
            // Window metrics can still have the old dimensions when Android reports the rotation.
            current.orientation != raw.orientation && current.sizePx == raw.sizePx ->
                Point(raw.sizePx.y, raw.sizePx.x)
            // Later callbacks may update insets before the window reports a new size.
            current.orientation == raw.orientation && previousRawSize == raw.sizePx -> current.sizePx
            else -> raw.sizePx
        }
        return raw.copy(sizePx = size)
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
