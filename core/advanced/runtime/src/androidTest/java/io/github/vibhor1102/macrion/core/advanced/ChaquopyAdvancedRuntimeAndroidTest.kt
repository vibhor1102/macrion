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
package io.github.vibhor1102.macrion.core.advanced

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Point
import android.graphics.RectF
import android.os.Build
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.chaquo.python.Python
import io.github.vibhor1102.macrion.core.advanced.engine.AdvancedCapabilityBridgeImpl
import io.github.vibhor1102.macrion.core.advanced.engine.ScreenFrameSource
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedStopReason
import io.github.vibhor1102.macrion.core.advanced.model.AdvancedTemplateProvider
import io.github.vibhor1102.macrion.core.advanced.runtime.ChaquopyPythonRuntime
import io.github.vibhor1102.macrion.core.advanced.runtime.PythonRunOutcome
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.common.actions.model.ActionNotificationRequest
import io.github.vibhor1102.macrion.core.common.actions.model.ScreenshotCaptureResult
import io.github.vibhor1102.macrion.core.detection.NativeDetector
import io.github.vibhor1102.macrion.core.display.config.DisplayConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.PrintWriter
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.abs

/**
 * Focused Android instrumentation test verifying real Chaquopy Python 3.11 + NativeDetector +
 * AdvancedCapabilityBridge execution, stop/interrupt handling, and cold-start/memory metrics.
 */
@RunWith(AndroidJUnit4::class)
class ChaquopyAdvancedRuntimeAndroidTest {

    @Test
    fun chaquopyRunsCaptureMatchTapExampleAgainstNativeDetectorAndLogsMetrics() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runtime = ChaquopyPythonRuntime(context)

        val screenBitmap = createScreenWithDistinctTarget(width = 400, height = 600, targetLeft = 140, targetTop = 260)
        val templateBitmap = Bitmap.createBitmap(screenBitmap, 140, 260, 80, 60)

        val detector = NativeDetector.newInstance()
        assertNotNull("NativeDetector library must load on Android", detector)
        detector!!.init()

        val tapCoords = mutableListOf<Point>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stopped = AtomicBoolean(false)

        val bridge = AdvancedCapabilityBridgeImpl(
            sessionScope = scope,
            detectorDispatcher = Dispatchers.IO.limitedParallelism(1),
            screenSource = FakeScreenFrameSource(screenBitmap),
            actionExecutor = RecordingActionExecutor(onGesture = { gesture ->
                val bounds = RectF()
                gesture.getStroke(0).path.computeBounds(bounds, true)
                tapCoords.add(Point(bounds.centerX().toInt(), bounds.centerY().toInt()))
            }),
            imageDetector = detector,
            templateProvider = AdvancedTemplateProvider { name ->
                if (name == "target_button") templateBitmap else null
            },
            isStopped = stopped,
            stopReasonProvider = { null },
        )

        try {
            val nativeHeapBefore = Debug.getNativeHeapAllocatedSize()
            val startMs = SystemClock.elapsedRealtime()

            val exampleSource = """
                import platform, struct
                from macrion.examples import CAPTURE_MATCH_TAP_EXAMPLE
                macro.log(f"abi_probe:bits={struct.calcsize('P') * 8},machine={platform.machine()}")
                exec(compile(CAPTURE_MATCH_TAP_EXAMPLE, "capture_match_tap.py", "exec"), globals())
            """.trimIndent()

            var abiProbeLog: String? = null
            val outcome = runtime.runScript(
                runId = "android-example-1",
                scriptName = "capture_match_tap.py",
                source = exampleSource,
                bridge = bridge,
                onLog = { line ->
                    if (line.startsWith("abi_probe:")) {
                        abiProbeLog = line
                    }
                },
            )

            val coldTotalMs = SystemClock.elapsedRealtime() - startMs
            val nativeHeapDeltaKb = (Debug.getNativeHeapAllocatedSize() - nativeHeapBefore) / 1024L

            val expectedBits = if (Process.is64Bit()) 64 else 32
            assertNotNull("Expected ABI probe log from Chaquopy", abiProbeLog)
            assertTrue(
                "Expected Python pointer size $expectedBits-bit, got $abiProbeLog",
                abiProbeLog!!.contains("bits=$expectedBits,"),
            )
            assertEquals("completed", outcome.status)
            assertEquals(1, tapCoords.size)
            assertTrue("Expected tap X near 180, got ${tapCoords[0].x}", abs(tapCoords[0].x - 180) <= 2)
            assertTrue("Expected tap Y near 290, got ${tapCoords[0].y}", abs(tapCoords[0].y - 290) <= 2)

            val loopStartMs = SystemClock.elapsedRealtime()
            val loopOutcome = runtime.runScript(
                runId = "android-loop-20",
                scriptName = "loop.py",
                source = """
                    for _ in range(20):
                        with macro.screen.capture() as frame:
                            m = frame.find("target_button", similarity=0.85)
                            assert m is not None
                """.trimIndent(),
                bridge = bridge,
            )
            val loopMs = SystemClock.elapsedRealtime() - loopStartMs
            assertEquals("completed", loopOutcome.status)
            assertEquals(1, bridge.peakRetainedFrames)

            Log.i(
                TAG,
                "METRICS processIs64Bit=${Process.is64Bit()} supportedAbis=${Build.SUPPORTED_ABIS.joinToString(",")} " +
                    "$abiProbeLog coldPlusFirstCaptureMatchTapMs=$coldTotalMs nativeHeapDeltaKb=$nativeHeapDeltaKb " +
                    "warm20CaptureMatchMs=$loopMs totalCaptures=${bridge.totalCaptures()}",
            )
        } finally {
            bridge.releaseAllResources()
            detector.close()
            scope.cancel()
            screenBitmap.recycle()
            templateBitmap.recycle()
        }
    }

    @Test
    fun chaquopyExplicitStopInterruptsSleepAndPreventsSubsequentActions() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val runtime = ChaquopyPythonRuntime(context)
        val screenBitmap = createScreenWithDistinctTarget(200, 200, 40, 40)
        val detector = NativeDetector.newInstance()!!
        detector.init()

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stopped = AtomicBoolean(false)
        val tapCoords = mutableListOf<Point>()
        val bridge = AdvancedCapabilityBridgeImpl(
            sessionScope = scope,
            detectorDispatcher = Dispatchers.IO.limitedParallelism(1),
            screenSource = FakeScreenFrameSource(screenBitmap),
            actionExecutor = RecordingActionExecutor(onGesture = { tapCoords.add(Point(1, 1)) }),
            imageDetector = detector,
            templateProvider = AdvancedTemplateProvider { null },
            isStopped = stopped,
            stopReasonProvider = { AdvancedStopReason.USER_STOP },
        )

        val enteredSleep = CountDownLatch(1)
        val outcomeRef = AtomicReference<PythonRunOutcome>()
        val done = CountDownLatch(1)
        try {
            thread(start = true) {
                outcomeRef.set(
                    runtime.runScript(
                        runId = "android-stop-1",
                        scriptName = "stop_test.py",
                        source = """
                            macro.log("sleeping")
                            try:
                                macro.sleep(30.0)
                            except Exception:
                                macro.touch.tap(10, 10)
                            macro.touch.tap(20, 20)
                        """.trimIndent(),
                        bridge = bridge,
                        onLog = { if (it == "sleeping") enteredSleep.countDown() },
                    ),
                )
                done.countDown()
            }

            assertTrue("Script did not enter sleep within 20s (cold runtime init)", enteredSleep.await(20, TimeUnit.SECONDS))
            stopped.set(true)
            runtime.stopScript("android-stop-1", AdvancedStopReason.USER_STOP.wireName, interrupt = true)
            assertTrue("Python did not unwind promptly after Stop", done.await(2, TimeUnit.SECONDS))
            assertEquals("stopped", outcomeRef.get().status)
            assertTrue("No tap may execute after Stop", tapCoords.isEmpty())
            assertTrue(Python.isStarted())
        } finally {
            bridge.releaseAllResources()
            detector.close()
            scope.cancel()
            screenBitmap.recycle()
        }
    }

    private fun createScreenWithDistinctTarget(
        width: Int,
        height: Int,
        targetLeft: Int,
        targetTop: Int,
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(24, 30, 44))
        val paint = Paint().apply { isAntiAlias = true }
        paint.color = Color.rgb(230, 90, 40)
        canvas.drawRect(targetLeft.toFloat(), targetTop.toFloat(), (targetLeft + 80).toFloat(), (targetTop + 60).toFloat(), paint)
        paint.color = Color.WHITE
        canvas.drawCircle((targetLeft + 40).toFloat(), (targetTop + 30).toFloat(), 16f, paint)
        paint.color = Color.rgb(20, 140, 220)
        canvas.drawRect((targetLeft + 12).toFloat(), (targetTop + 12).toFloat(), (targetLeft + 26).toFloat(), (targetTop + 48).toFloat(), paint)
        return bitmap
    }

    private class FakeScreenFrameSource(private val screenBitmap: Bitmap) : ScreenFrameSource {
        override val displayConfig = DisplayConfig(
            sizePx = Point(screenBitmap.width, screenBitmap.height),
            orientation = 1,
            safeInsetTopPx = 0,
            roundedCorners = emptyMap(),
        )
        override fun isDisplayRotationCurrent() = true
        override fun isCaptureAreaIncompatible() = false
        override fun isCaptureGeometryReady() = true
        override fun addDisplayGeometryListener(listener: (Context) -> Unit) = Unit
        override fun removeDisplayGeometryListener(listener: (Context) -> Unit) = Unit
        override suspend fun startProjection(
            resultCode: Int,
            data: Intent,
            stoppedListener: () -> Unit,
            onContentResize: () -> Unit,
            onContentVisibleAgain: () -> Unit,
        ) = Unit
        override suspend fun startScreenRecord(sourceDisplay: DisplayConfig) = true
        override suspend fun validateScreenCapture() = true
        override suspend fun resizeDisplay(sourceDisplay: DisplayConfig) = Unit
        override suspend fun acquireLatestBitmap(): Bitmap = screenBitmap
        override suspend fun takeScreenshot(): Bitmap = screenBitmap.copy(Bitmap.Config.ARGB_8888, false)
        override suspend fun stopProjection() = Unit
    }

    private class RecordingActionExecutor(
        private val onGesture: (GestureDescription) -> Unit,
    ) : AndroidActionExecutor {
        override fun init(service: AccessibilityService, onGestureFailure: (AccessibilityService) -> Unit) = Unit
        override fun resetState() = Unit
        override fun clear() = Unit
        override suspend fun dispatchGesture(gestureDescription: GestureDescription) = onGesture(gestureDescription)
        override suspend fun dispatchGesture(gestureDescription: GestureDescription, canDispatch: suspend () -> Boolean): Boolean {
            if (!canDispatch()) return false
            onGesture(gestureDescription)
            return true
        }
        override fun performGlobalAction(globalAction: Int) = true
        override fun writeTextOnFocusedItem(text: String, validate: Boolean) = true
        override fun startActivity(intent: Intent) = Unit
        override fun sendBroadcast(intent: Intent) = Unit
        override fun postNotification(notificationRequest: ActionNotificationRequest) = Unit
        override fun fireExternalAction(externalActionName: String) = Unit
        override suspend fun playSound(soundUri: String) = Unit
        override suspend fun captureScreenshot(folderUri: String?, folderName: String?): ScreenshotCaptureResult =
            ScreenshotCaptureResult.SAVED
        override fun dump(writer: PrintWriter, prefix: CharSequence) = Unit
    }

    private companion object {
        const val TAG = "ChaquopyAndroidTest"
    }
}
