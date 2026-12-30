/*
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation; either version 3 of the License, or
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
package io.github.vibhor1102.macrion.core.processing.data.processor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.detection.NumberFormatType as DetectionNumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.action.Action
import io.github.vibhor1102.macrion.core.domain.model.action.Click
import io.github.vibhor1102.macrion.core.domain.model.action.Pause
import io.github.vibhor1102.macrion.core.domain.model.action.SplitAction
import io.github.vibhor1102.macrion.core.domain.model.condition.NumberFormatType as DomainNumberFormatType
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.condition.TriggerCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.ComparisonOperation
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.domain.model.event.TriggerEvent
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class DemandDrivenArchitectureTests {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scenarioId = Identifier(databaseId = 1L)

    private class RecordingDetector(
        var colorResult: DetectionResult = DetectionResult(isDetected = true, position = Point(10, 20), size = Point(40, 40), confidenceRate = 0.99),
        var imageResult: DetectionResult = DetectionResult(isDetected = true, position = Point(50, 60), size = Point(32, 32), confidenceRate = 0.95),
        var numberResult: DetectionResult = DetectionResult(isDetected = true, position = Point(80, 90), size = Point(50, 20), confidenceRate = 0.92, numberDetected = 42.0),
    ) : ImageDetector {
        var colorCalls = 0
        var imageCalls = 0
        var numberCalls = 0
        var ohpcModeSet = -1
        var roiTrackingEnabled = false
        var batchCalls = 0
        val lastBatchDecisionOnlyFlags = mutableListOf<Boolean>()
        var forceBatchCacheMiss = false
        var nextBatchStatus = 1.0 // BATCH_STATUS_EVALUATED

        override fun init() {}
        override fun close() {}
        override fun loadTextDetectionModels(detectionModelPath: String, recognitionModels: Map<String, String>): Boolean = true
        override fun setScreenBitmap(screenBitmap: Bitmap, metadata: String) {}
        override fun releaseScreenBitmap(screenBitmap: Bitmap) {}
        override fun setOhpcSearchMode(mode: Int) { ohpcModeSet = mode }
        override fun setSelectiveRoiTrackingEnabled(enabled: Boolean) { roiTrackingEnabled = enabled }
        override fun resetSelectiveRoiTracker() {}
        override fun clearPreparedTemplates() {}
        override fun supportsPreparedTemplateCache(): Boolean = true
        override fun registerTemplateKey(cacheKey: String, expectedWidth: Int, expectedHeight: Int): Int = 0
        override fun registerTextQuery(conditionText: String, recognitionModelId: String): Int = 0

        override fun evaluateConditionsBatch(op: Int, descriptors: IntArray, count: Int, outResults: DoubleArray): Int {
            batchCalls++
            lastBatchDecisionOnlyFlags.clear()
            for (i in 0 until count) {
                val base = i * 10
                val type = descriptors[base]
                val flags = descriptors[base + 8]
                lastBatchDecisionOnlyFlags.add((flags and (1 shl 1)) != 0)
                if (forceBatchCacheMiss) {
                    outResults[i * 8] = 2.0 // BATCH_STATUS_CACHE_MISS
                    return i + 1
                }
                val rBase = i * 8
                outResults[rBase] = nextBatchStatus
                when (type) {
                    2 -> {
                        colorCalls++
                        outResults[rBase + 1] = if (colorResult.isDetected) 1.0 else 0.0
                        outResults[rBase + 2] = colorResult.confidenceRate
                        outResults[rBase + 3] = colorResult.position.x.toDouble()
                        outResults[rBase + 4] = colorResult.position.y.toDouble()
                        outResults[rBase + 5] = colorResult.size.x.toDouble()
                        outResults[rBase + 6] = colorResult.size.y.toDouble()
                        outResults[rBase + 7] = Double.NaN
                    }
                    else -> {
                        imageCalls++
                        outResults[rBase + 1] = if (imageResult.isDetected) 1.0 else 0.0
                        outResults[rBase + 2] = imageResult.confidenceRate
                        outResults[rBase + 3] = imageResult.position.x.toDouble()
                        outResults[rBase + 4] = imageResult.position.y.toDouble()
                        outResults[rBase + 5] = imageResult.size.x.toDouble()
                        outResults[rBase + 6] = imageResult.size.y.toDouble()
                        outResults[rBase + 7] = Double.NaN
                    }
                }
            }
            return count
        }

        override fun detectImage(
            conditionBitmap: Bitmap,
            conditionWidth: Int,
            conditionHeight: Int,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult {
            imageCalls++
            return imageResult
        }

        override fun detectColor(conditionColor: Int, detectionArea: Rect, threshold: Int): DetectionResult {
            colorCalls++
            return colorResult
        }

        override fun detectText(
            conditionText: String,
            recognitionModelId: String,
            detectionArea: Rect,
            threshold: Int,
        ): DetectionResult = DetectionResult()

        override fun detectNumber(
            detectionArea: Rect,
            threshold: Int,
            numberFormatType: DetectionNumberFormatType,
        ): DetectionResult {
            numberCalls++
            return numberResult
        }
    }

    private fun makeScalingManager(): ScalingManager = mockk(relaxed = true) {
        every { scaleUpDetectionResult(any()) } answers { firstArg() }
        every { getScreenConditionScalingInfo(any<ScreenCondition.Color>()) } answers {
            val c = firstArg<ScreenCondition.Color>()
            ScreenConditionScalingInfo.Color(screenCondition = c, detectionArea = Rect(c.detectionArea))
        }
        every { getScreenConditionScalingInfo(any<ScreenCondition.Number>()) } answers {
            val n = firstArg<ScreenCondition.Number>()
            ScreenConditionScalingInfo.Number(screenCondition = n, detectionArea = Rect(n.detectionArea))
        }
    }

    private fun makeColorCondition(id: Long, eventId: Long, color: Int = 0xFF112233.toInt()): ScreenCondition.Color =
        ScreenCondition.Color(
            id = Identifier(databaseId = id),
            eventId = Identifier(databaseId = eventId),
            name = "c$id",
            detectionArea = Rect(0, 0, 100, 100),
            threshold = 10,
            shouldBeDetected = true,
            priority = 0,
            color = color,
        )

    private fun makeNumberCondition(id: Long, eventId: Long, counterName: String): ScreenCondition.Number =
        ScreenCondition.Number(
            id = Identifier(databaseId = id),
            eventId = Identifier(databaseId = eventId),
            name = "n$id",
            detectionArea = Rect(10, 10, 90, 50),
            threshold = 80,
            shouldBeDetected = true,
            priority = 0,
            numberFormatType = DomainNumberFormatType.AUTO,
            comparisonOperation = ComparisonOperation.EQUALS,
            counterValue = CounterOperationValue.Counter(counterName),
        )

    private fun makeEvent(
        id: Long,
        conditions: List<ScreenCondition>,
        actions: List<Action>,
        keepDetecting: Boolean = false,
        cooldownMs: Long = 0L,
    ): ScreenEvent = ScreenEvent(
        id = Identifier(databaseId = id),
        scenarioId = scenarioId,
        name = "e$id",
        conditionOperator = AND,
        priority = id.toInt(),
        conditions = conditions,
        actions = actions,
        enabledOnStart = true,
        keepDetecting = keepDetecting,
        cooldownMs = cooldownMs,
    )

    @Test
    fun contractCompiler_classifiesDecisionOnlyVsFullResultConservatively() {
        val guardCond = makeColorCondition(1L, 10L)
        val clickedCond = makeColorCondition(2L, 11L)
        val numCond = makeNumberCondition(3L, 12L, "score")
        val splitClickedCond = makeColorCondition(4L, 13L)

        val events = listOf(
            makeEvent(10L, listOf(guardCond), listOf(Pause(Identifier(databaseId = 1L), Identifier(databaseId = 10L), "p", 0, 10L))),
            makeEvent(
                11L,
                listOf(clickedCond),
                listOf(
                    Click(
                        id = Identifier(databaseId = 2L),
                        eventId = Identifier(databaseId = 11L),
                        name = "clk",
                        priority = 0,
                        positionType = Click.PositionType.ON_DETECTED_CONDITION,
                        clickOnConditionId = clickedCond.id,
                    ),
                ),
            ),
            makeEvent(12L, listOf(numCond), listOf(Pause(Identifier(databaseId = 3L), Identifier(databaseId = 12L), "p", 0, 10L))),
            makeEvent(
                13L,
                listOf(splitClickedCond),
                listOf(
                    SplitAction(
                        id = Identifier(databaseId = 4L),
                        eventId = Identifier(databaseId = 13L),
                        name = "split",
                        priority = 0,
                        subActions = listOf(
                            Click(
                                id = Identifier(databaseId = 5L),
                                eventId = Identifier(databaseId = 13L),
                                name = "nestedClk",
                                priority = 0,
                                positionType = Click.PositionType.ON_DETECTED_CONDITION,
                                clickOnConditionId = splitClickedCond.id,
                            ),
                        ),
                    ),
                ),
            ),
        )

        val contracts = DemandDrivenContractCompiler.compile(events, emptyList(), hasObservableListener = false)
        assertTrue(contracts.isDecisionOnly(guardCond.id))
        assertFalse(contracts.isDecisionOnly(clickedCond.id))
        assertFalse(contracts.isDecisionOnly(numCond.id))
        assertFalse(contracts.isDecisionOnly(splitClickedCond.id))
        assertEquals(1, contracts.decisionOnlyCount)
        assertEquals(3, contracts.fullResultCount)

        // When any listener can observe metadata, ALL conditions MUST be FULL_RESULT.
        val observed = DemandDrivenContractCompiler.compile(events, emptyList(), hasObservableListener = true)
        assertFalse(observed.isDecisionOnly(guardCond.id))
        assertEquals(0, observed.decisionOnlyCount)
    }

    @Test
    fun borrowedEvaluation_passesDecisionOnlyFlagAndFallsBackCleanlyOnCacheMiss() = runTest {
        val guardCond = makeColorCondition(1L, 10L)
        val event = makeEvent(10L, listOf(guardCond), listOf(Pause(Identifier(databaseId = 1L), Identifier(databaseId = 10L), "p", 0, 1L)))
        val detector = RecordingDetector()
        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = makeScalingManager(),
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockk<AndroidActionExecutor>(relaxed = true),
            onStopRequested = {},
            progressListener = null,
            demandDrivenMode = DemandDrivenMode.EXACT,
        )
        processor.onScenarioStart(context)
        assertEquals(DemandDrivenMode.EXACT.ohpcModeCode, detector.ohpcModeSet)
        assertTrue(detector.roiTrackingEnabled)
        assertTrue(processor.canAttemptBorrowedEvaluation())

        val eval = processor.evaluateBorrowedScreenEvents(frameGeneration = -1L)
        assertTrue(eval is ScenarioProcessor.BorrowedFrameEvaluation.Matched)
        assertEquals(listOf(true), detector.lastBatchDecisionOnlyFlags)

        // Cold cache miss must return NeedsFallback without crashing.
        detector.forceBatchCacheMiss = true
        val missEval = processor.evaluateBorrowedScreenEvents(frameGeneration = -2L)
        assertTrue(missEval is ScenarioProcessor.BorrowedFrameEvaluation.NeedsFallback)
    }

    @Test
    fun observationCache_deduplicatesIdenticalColorAndNumberQueries() = runTest {
        val c1 = makeColorCondition(1L, 10L)
        val c2 = makeColorCondition(2L, 11L)
        val n1 = makeNumberCondition(3L, 12L, "targetA")
        val n2 = makeNumberCondition(4L, 13L, "targetB")

        val events = listOf(
            makeEvent(10L, listOf(c1), emptyList(), keepDetecting = true),
            makeEvent(11L, listOf(c2), emptyList(), keepDetecting = true),
            makeEvent(12L, listOf(n1), emptyList(), keepDetecting = true),
            makeEvent(13L, listOf(n2), emptyList(), keepDetecting = true),
        )
        val counters = listOf(
            Counter(counterName = "targetA", defaultValue = 42.0, scenarioId = scenarioId),
            Counter(counterName = "targetB", defaultValue = 99.0, scenarioId = scenarioId),
        )
        val detector = RecordingDetector(
            colorResult = DetectionResult(isDetected = false),
            numberResult = DetectionResult(isDetected = true, numberDetected = 42.0),
        )
        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = makeScalingManager(),
            randomize = false,
            screenEvents = events,
            triggerEvents = emptyList(),
            counters = counters,
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockk<AndroidActionExecutor>(relaxed = true),
            onStopRequested = {},
            progressListener = null,
            demandDrivenMode = DemandDrivenMode.EXACT,
        )
        processor.onScenarioStart(context)
        val bmp = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        processor.process(bmp, frameGeneration = 1L)

        // Two identical Color conditions share ONE native call.
        assertEquals(1, detector.colorCalls)
        // Two Number conditions with different counter comparisons share ONE OCR call.
        assertEquals(1, detector.numberCalls)
    }

    @Test
    fun semanticParity_baselineAndExactProduceIdenticalConditionOutcomes() = runTest {
        val c1 = makeColorCondition(1L, 10L)
        val n1 = makeNumberCondition(2L, 11L, "target")
        val events = listOf(
            makeEvent(10L, listOf(c1), emptyList(), keepDetecting = true),
            makeEvent(11L, listOf(n1), emptyList(), keepDetecting = true),
        )
        val counters = listOf(Counter(counterName = "target", defaultValue = 42.0, scenarioId = scenarioId))

        val baseDetector = RecordingDetector(
            colorResult = DetectionResult(isDetected = true, position = Point(15, 25), size = Point(30, 30), confidenceRate = 0.97),
            numberResult = DetectionResult(isDetected = true, position = Point(40, 40), size = Point(20, 12), confidenceRate = 0.91, numberDetected = 42.0),
        )
        val exactDetector = RecordingDetector(
            colorResult = baseDetector.colorResult,
            numberResult = baseDetector.numberResult,
        )
        val baseProcessor = ScenarioProcessor(
            processingTag = "base",
            imageDetector = baseDetector,
            scalingManager = makeScalingManager(),
            randomize = false,
            screenEvents = events,
            triggerEvents = emptyList(),
            counters = counters,
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockk<AndroidActionExecutor>(relaxed = true),
            onStopRequested = {},
            progressListener = null,
            demandDrivenMode = DemandDrivenMode.BASELINE,
        )
        val exactProcessor = ScenarioProcessor(
            processingTag = "exact",
            imageDetector = exactDetector,
            scalingManager = makeScalingManager(),
            randomize = false,
            screenEvents = events,
            triggerEvents = emptyList(),
            counters = counters,
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockk<AndroidActionExecutor>(relaxed = true),
            onStopRequested = {},
            progressListener = null,
            demandDrivenMode = DemandDrivenMode.EXACT,
        )

        val bmp = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888)
        baseProcessor.onScenarioStart(context)
        exactProcessor.onScenarioStart(context)
        baseProcessor.process(bmp, frameGeneration = 1L)
        exactProcessor.process(bmp, frameGeneration = 1L)

        // Both evaluate each condition identically on the first frame.
        assertEquals(baseDetector.colorCalls, exactDetector.colorCalls)
        assertEquals(baseDetector.numberCalls, exactDetector.numberCalls)
        // Idle scenario with no timers/cooldowns sleeps indefinitely until external wakeup.
        assertEquals(Long.MAX_VALUE, exactProcessor.computeNextWakeupNs())
    }

    @Test
    fun skippedCleanRoi_preservesExactMetadataAndMixedTriggerDisablesBorrowing() = runTest {
        val clickedCond = makeColorCondition(1L, 10L)
        val clickAction = Click(
            id = Identifier(databaseId = 1L),
            eventId = Identifier(databaseId = 10L),
            name = "clk",
            priority = 0,
            positionType = Click.PositionType.ON_DETECTED_CONDITION,
            clickOnConditionId = clickedCond.id,
        )
        val event = makeEvent(10L, listOf(clickedCond), listOf(clickAction))
        val detector = RecordingDetector(
            colorResult = DetectionResult(isDetected = true, position = Point(77, 88), size = Point(24, 24), confidenceRate = 0.94),
        ).apply {
            nextBatchStatus = 3.0 // BATCH_STATUS_SKIPPED_CLEAN_ROI
        }

        val processor = ScenarioProcessor(
            processingTag = "test",
            imageDetector = detector,
            scalingManager = makeScalingManager(),
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = emptyList(),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockk<AndroidActionExecutor>(relaxed = true),
            onStopRequested = {},
            progressListener = null,
            demandDrivenMode = DemandDrivenMode.EXACT,
        )
        processor.onScenarioStart(context)
        val eval = processor.evaluateBorrowedScreenEvents(frameGeneration = -1L)
        assertTrue(eval is ScenarioProcessor.BorrowedFrameEvaluation.Matched)
        val matched = eval as ScenarioProcessor.BorrowedFrameEvaluation.Matched
        // Since clickedCond is consumed by Click(ON_DETECTED_CONDITION), decisionOnly MUST be false.
        assertEquals(listOf(false), detector.lastBatchDecisionOnlyFlags)
        val condResult = matched.results.getAllScreenConditionsResults().single()
        assertTrue(condResult.isFulfilled)
        assertEquals(0.94, condResult.confidenceRate, 1e-6)
        assertEquals(Point(77, 88), condResult.position)
        assertEquals(Point(24, 24), condResult.size)

        // When an enabled trigger event exists, borrowed evaluation conservatively declines (no silent claim).
        val triggerEvent = TriggerEvent(
            id = Identifier(databaseId = 99L),
            scenarioId = scenarioId,
            name = "timerTrigger",
            conditionOperator = AND,
            enabledOnStart = true,
            conditions = listOf(
                TriggerCondition.OnTimerReached(
                    id = Identifier(databaseId = 199L),
                    eventId = Identifier(databaseId = 99L),
                    name = "t1",
                    durationMs = 5000L,
                    restartWhenReached = false,
                ),
            ),
            actions = emptyList(),
        )
        val mixedProcessor = ScenarioProcessor(
            processingTag = "mixed",
            imageDetector = detector,
            scalingManager = makeScalingManager(),
            randomize = false,
            screenEvents = listOf(event),
            triggerEvents = listOf(triggerEvent),
            counters = emptyList(),
            bitmapSupplier = { _, _, _ -> null },
            androidExecutor = mockk<AndroidActionExecutor>(relaxed = true),
            onStopRequested = {},
            progressListener = null,
            demandDrivenMode = DemandDrivenMode.EXACT,
        )
        mixedProcessor.onScenarioStart(context)
        assertFalse(mixedProcessor.canAttemptBorrowedEvaluation())
    }
}
