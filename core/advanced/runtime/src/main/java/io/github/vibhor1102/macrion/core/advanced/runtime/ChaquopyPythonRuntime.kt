/*
 * Copyright (C) 2026 Vibhor Goel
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
package io.github.vibhor1102.macrion.core.advanced.runtime

import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.annotation.Keep
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Keep
internal class PythonLogReceiver(private val onLog: (String) -> Unit) {
    @Keep
    fun onLine(line: String) = onLog(line)
}

@Singleton
internal class ChaquopyPythonRuntime @Inject constructor(
    @param:ApplicationContext private val context: Context,
) : PythonRuntime {

    private val initLock = Any()
    private val pendingStopsLock = Any()
    private val pendingStops = LinkedHashMap<String, String>()

    override fun isInitialized(): Boolean = Python.isStarted()

    private fun ensureStarted(): Python {
        if (!Python.isStarted()) {
            synchronized(initLock) {
                if (!Python.isStarted()) {
                    val heapBefore = Debug.getNativeHeapAllocatedSize()
                    val startMs = SystemClock.elapsedRealtime()
                    val platform = AndroidPlatform(context)
                    alignPlatformAbiToProcess(context, platform)
                    Python.start(platform)
                    val coldPythonStartMs = SystemClock.elapsedRealtime() - startMs
                    val nativeHeapDeltaKb = (Debug.getNativeHeapAllocatedSize() - heapBefore) / 1024L
                    Log.i(
                        TAG,
                        "Cold Python init complete: coldPythonStartMs=$coldPythonStartMs " +
                            "nativeHeapDeltaKb=$nativeHeapDeltaKb abi=${AndroidPlatform.ABI} " +
                            "is64Bit=${Process.is64Bit()}",
                    )
                }
            }
        }
        return Python.getInstance()
    }

    /**
     * When a 32-bit APK runs on a 64-bit device and shares assets with other ABIs,
     * [AndroidPlatform] picks the first entry of [Build.SUPPORTED_ABIS] (which is 64-bit).
     * Re-align [AndroidPlatform.ABI] to match the running process bitness before [Python.start].
     */
    private fun alignPlatformAbiToProcess(context: Context, platform: AndroidPlatform) {
        val currentAbi = AndroidPlatform.ABI ?: return
        val isProcess64 = Process.is64Bit()
        val isCurrent64 = currentAbi == "arm64-v8a" || currentAbi == "x86_64"
        if (isProcess64 == isCurrent64) return

        val candidates = if (isProcess64) Build.SUPPORTED_64_BIT_ABIS else Build.SUPPORTED_32_BIT_ABIS
        val matched = candidates.firstOrNull { abi ->
            try {
                context.assets.open("chaquopy/stdlib-$abi.imy").use { true }
            } catch (_: IOException) {
                false
            }
        }
        if (matched != null) {
            AndroidPlatform.ABI = matched
        }
    }

    override fun runScript(
        runId: String,
        scriptName: String,
        source: String,
        bridge: AdvancedCapabilityBridge,
        settingsJson: String?,
        dataDirPath: String?,
        logDirPath: String?,
        projectDirPath: String?,
        onLog: (String) -> Unit,
    ): PythonRunOutcome {
        val preStoppedReason = synchronized(pendingStopsLock) { pendingStops.remove(runId) }
        if (preStoppedReason != null) {
            return PythonRunOutcome(status = "stopped", reason = preStoppedReason)
        }

        val python = ensureStarted()

        val postInitStopReason = synchronized(pendingStopsLock) { pendingStops.remove(runId) }
        if (postInitStopReason != null) {
            return PythonRunOutcome(status = "stopped", reason = postInitStopReason)
        }

        val module = python.getModule(PROGRAM_MODULE)
        val logReceiver = PythonLogReceiver(onLog)
        val logCallback = PyObject.fromJava(logReceiver).get("onLine")
        val kwargs = buildList<com.chaquo.python.Kwarg> {
            add(com.chaquo.python.Kwarg("run_id", runId))
            add(com.chaquo.python.Kwarg("script_name", scriptName))
            if (settingsJson != null) add(com.chaquo.python.Kwarg("settings_json", settingsJson))
            if (dataDirPath != null) add(com.chaquo.python.Kwarg("data_dir", dataDirPath))
            if (logDirPath != null) add(com.chaquo.python.Kwarg("log_dir", logDirPath))
            if (projectDirPath != null) add(com.chaquo.python.Kwarg("project_dir", projectDirPath))
            if (logCallback != null) add(com.chaquo.python.Kwarg("on_log", logCallback))
        }.toTypedArray()

        val rawResult = module.callAttr("run_source", source, bridge, *kwargs).toString()
        return PythonRunOutcome.fromJson(rawResult)
    }

    override fun stopScript(runId: String, reason: String, interrupt: Boolean) {
        synchronized(pendingStopsLock) {
            if (!Python.isStarted()) {
                if (pendingStops.size >= MAX_PENDING_STOPS) {
                    val oldestKey = pendingStops.keys.firstOrNull()
                    if (oldestKey != null) pendingStops.remove(oldestKey)
                }
                pendingStops[runId] = reason
                return
            }
        }
        val module = Python.getInstance().getModule(PROGRAM_MODULE)
        module.callAttr("stop_run", runId, reason, interrupt)
    }

    private companion object {
        const val TAG = "ChaquopyPythonRuntime"
        const val PROGRAM_MODULE = "macrion.program"
        const val MAX_PENDING_STOPS = 128
    }
}
