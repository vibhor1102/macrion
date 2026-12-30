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
package io.github.vibhor1102.macrion.core.processing.data.processor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Point
import android.graphics.Rect
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.vibhor1102.macrion.core.base.identifier.Identifier
import io.github.vibhor1102.macrion.core.common.actions.AndroidActionExecutor
import io.github.vibhor1102.macrion.core.detection.DetectionResult
import io.github.vibhor1102.macrion.core.detection.ImageDetector
import io.github.vibhor1102.macrion.core.domain.model.AND
import io.github.vibhor1102.macrion.core.domain.model.WHOLE_SCREEN
import io.github.vibhor1102.macrion.core.domain.model.action.ChangeCounter
import io.github.vibhor1102.macrion.core.domain.model.condition.OCRAlphabet
import io.github.vibhor1102.macrion.core.domain.model.condition.ScreenCondition
import io.github.vibhor1102.macrion.core.domain.model.counter.Counter
import io.github.vibhor1102.macrion.core.domain.model.counter.CounterOperationValue
import io.github.vibhor1102.macrion.core.domain.model.event.ScreenEvent
import io.github.vibhor1102.macrion.core.processing.data.processor.state.ProcessingState
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScalingManager
import io.github.vibhor1102.macrion.core.processing.data.scaling.ScreenConditionScalingInfo
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import java.util.concurrent.atomic.AtomicInteger

/**
 * Adversarial & heterogeneous integration tests challenging the grand unified pipeline
 * (#111 + #112 + #113):
 * 1. Shared ROI with different targets/thresholds must NEVER conflate CSE slots.
 * 2. Negation (shouldBeDetected=false) sharing a canonical query slot with a positive condition.
 * 3. Cost-ordering preserves original condition order for getFirstScreenConditionDetectedResult().
 */
@RunWith(AndroidJUnit4::class)
@Config(sdk = [Build.VERSION_CODES.Q])
class GrandUnifiedAdversarialTest {

    private val scenarioId = Identifier(databaseId = 1L)
    private val roiFull = Rect(0, 0, 1080, 2400)
    private val condBmp = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
    private val screenBmp = Bitmap.createBitmap(1080, 2400, Bitmap.Config.ARGB_8888)

    private fun newScaling(): ScalingManager = mockk<ScalingManager>(relaxed = true).also {
        every { it.scaleUpDetectionResult(any()) } answers { firstArg() }
        every { it.scaleUpDetectionArea(any()) } answers { firstArg() }
    }

    @Test
    fun sharedRoiDifferentThreshold_neverConflatesCseSlots() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val imgCalls = AtomicInteger(0)
        val ev1 = Identifier(databaseId = 1L)
        val ev2 = Identifier(databaseId = 2L)
        val cStrict = ScreenCondition.Image(
            id = Identifier(databaseId = 10L), eventId = ev1, name = "strict",
            path = "icon.png", area = Rect(0, 0, 40, 40), threshold = 5,
            detectionType = WHOLE_SCREEN, detectionArea = roiFull,
            shouldBeDetected = true, priority = 0,
        )
        val cLoose = ScreenCondition.Image(
            id = Identifier(databaseId = 11L), eventId = ev2, name = "loose",
            path = "icon.png", area = Rect(0, 0, 40, 40), threshold = 25,
            detectionType = WHOLE_SCREEN, detectionArea = roiFull,
            shouldBeDetected = true, priority = 0,
        )
        val scaling = newScaling().apply {
            every { getScreenConditionScalingInfo(cStrict) } returns
                ScreenConditionScalingInfo.Image(cStrict, roiFull, Rect(0, 0, 40, 40))
            every { getScreenConditionScalingInfo(cLoose) } returns
                ScreenConditionScalingInfo.Image(cLoose, roiFull, Rect(0, 0, 40, 40))
        }
        val detector = mockk<ImageDetector>(relaxed = true).apply {
            every { supportsPreparedTemplateCache() } returns false
            every { detectImage(any(), any(), any(), any(), any()) } answers {
                imgCalls.incrementAndGet()
                val threshold = arg<Int>(4)
                if (threshold >= 20) DetectionResult(true, 85.0, Point(50, 50), Point(40, 40))
                else DetectionResult(false)
            }
        }
        val event1 = ScreenEvent(
            id = ev1, scenarioId = scenarioId, name = "strict",
            conditionOperator = AND, conditions = listOf(cStrict),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 20L), eventId = ev1, name = "c1", priority = 0,
                    counterName = "strictHits", operation = ChangeCounter.OperationType.ADD,
                    operationValue = CounterOperationValue.Number(1.0),
                )
            ),
            enabledOnStart = true, keepDetecting = true, priority = 0, cooldownMs = 0L,
        )
        val event2 = ScreenEvent(
            id = ev2, scenarioId = scenarioId, name = "loose",
            conditionOperator = AND, conditions = listOf(cLoose),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 21L), eventId = ev2, name = "c2", priority = 0,
                    counterName = "looseHits", operation = ChangeCounter.OperationType.ADD,
                    operationValue = CounterOperationValue.Number(1.0),
                )
            ),
            enabledOnStart = true, keepDetecting = true, priority = 1, cooldownMs = 0L,
        )

        val plan = CompiledScenarioPlan.compile(listOf(event1, event2), scaling, supportsPreparedCache = false)
        assertEquals(2, plan.queryCount)

        val processor = ScenarioProcessor(
            processingTag = "adv", imageDetector = detector, scalingManager = scaling,
            randomize = false, screenEvents = listOf(event1, event2),
            triggerEvents = emptyList(),
            counters = listOf(
                Counter(counterName = "strictHits", defaultValue = 0.0, scenarioId = scenarioId),
                Counter(counterName = "looseHits", defaultValue = 0.0, scenarioId = scenarioId),
            ),
            bitmapSupplier = { _, _, _ -> condBmp },
            androidExecutor = mockk<AndroidActionExecutor>(relaxed = true),
            onStopRequested = {}, progressListener = null,
        )
        processor.onScenarioStart(context)
        processor.process(screenBmp, frameGeneration = 1L)
        processor.onScenarioEnd()

        assertEquals(2, imgCalls.get())
        assertEquals(0.0, processor.processingState.getCounterValue("strictHits") ?: 0.0, 0.001)
        assertEquals(1.0, processor.processingState.getCounterValue("looseHits") ?: 0.0, 0.001)
    }

    @Test
    fun costOrdering_preservesOriginalFirstScreenConditionDetectedOrder() = runBlocking {
        val evId = Identifier(databaseId = 1L)
        val cImg = ScreenCondition.Image(
            id = Identifier(databaseId = 10L), eventId = evId, name = "imgA",
            path = "a.png", area = Rect(0, 0, 40, 40), threshold = 10,
            detectionType = WHOLE_SCREEN, detectionArea = roiFull,
            shouldBeDetected = true, priority = 0,
        )
        val cCol = ScreenCondition.Color(
            id = Identifier(databaseId = 11L), eventId = evId, name = "colB",
            color = Color.GREEN, threshold = 5, detectionArea = roiFull,
            shouldBeDetected = true, priority = 1,
        )
        val scaling = newScaling().apply {
            every { getScreenConditionScalingInfo(cImg) } returns
                ScreenConditionScalingInfo.Image(cImg, roiFull, Rect(0, 0, 40, 40))
            every { getScreenConditionScalingInfo(cCol) } returns
                ScreenConditionScalingInfo.Color(cCol, roiFull)
        }
        val evalSequence = mutableListOf<String>()
        val detector = mockk<ImageDetector>(relaxed = true).apply {
            every { supportsPreparedTemplateCache() } returns false
            every { detectColor(any(), any(), any()) } answers {
                evalSequence += "color"
                DetectionResult(true, 100.0, Point(900, 900), Point(10, 10))
            }
            every { detectImage(any(), any(), any(), any(), any()) } answers {
                evalSequence += "image"
                DetectionResult(true, 99.0, Point(100, 200), Point(40, 40))
            }
        }
        val event = ScreenEvent(
            id = evId, scenarioId = scenarioId, name = "orderTest",
            conditionOperator = AND, conditions = listOf(cImg, cCol),
            actions = emptyList(), enabledOnStart = true, keepDetecting = false,
            priority = 0, cooldownMs = 0L,
        )
        val plan = CompiledScenarioPlan.compile(listOf(event), scaling, supportsPreparedCache = false)
        val verifier = ConditionsVerifier(
            state = ProcessingState(listOf(event), emptyList(), emptyList(), null),
            imageDetector = detector,
            scalingManager = scaling,
            bitmapSupplier = { _, _, _ -> condBmp },
        ).apply {
            experimentalCompiledDataflowEnabled = true
            attachCompiledPlan(plan)
            setFrameGeneration(1L)
        }
        val res = verifier.verifyConditions(AND, event.conditions, plan.eventPlan(evId))
        assertEquals(listOf("color", "image"), evalSequence)
        val first = res.getFirstScreenConditionDetectedResult()
        assertNotNull(first)
        assertEquals(cImg.id, first!!.condition.id)
        assertEquals(Point(100, 200), first.position)
    }

    @Test
    fun negationSharingCanonicalSlot_runsDetectorOnceAndFlipsTruthValue() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val textCalls = AtomicInteger(0)
        val evPos = Identifier(databaseId = 1L)
        val evNeg = Identifier(databaseId = 2L)
        val cPos = ScreenCondition.Text(
            id = Identifier(databaseId = 10L), eventId = evPos, name = "pos",
            shouldBeDetected = true, priority = 0, detectionArea = roiFull,
            threshold = 80, text = "PLAY", alphabet = OCRAlphabet.LATIN,
        )
        val cNeg = ScreenCondition.Text(
            id = Identifier(databaseId = 11L), eventId = evNeg, name = "neg",
            shouldBeDetected = false, priority = 0, detectionArea = roiFull,
            threshold = 80, text = "PLAY", alphabet = OCRAlphabet.LATIN,
        )
        val scaling = newScaling().apply {
            every { getScreenConditionScalingInfo(cPos) } returns ScreenConditionScalingInfo.Text(cPos, roiFull)
            every { getScreenConditionScalingInfo(cNeg) } returns ScreenConditionScalingInfo.Text(cNeg, roiFull)
        }
        val detector = mockk<ImageDetector>(relaxed = true).apply {
            every { supportsPreparedTemplateCache() } returns false
            every { detectText(any(), any(), any(), any()) } answers {
                textCalls.incrementAndGet()
                DetectionResult(true, 95.0, Point(10, 10), Point(80, 30), recognizedText = "PLAY")
            }
        }
        // Evaluate negated event first (does not fire -> keeps canonical CSE slot hot),
        // then positive event (reuses the same raw DetectionResult and fires!).
        val eventNeg = ScreenEvent(
            id = evNeg, scenarioId = scenarioId, name = "negEv",
            conditionOperator = AND, conditions = listOf(cNeg),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 21L), eventId = evNeg, name = "n", priority = 0,
                    counterName = "negHits", operation = ChangeCounter.OperationType.ADD,
                    operationValue = CounterOperationValue.Number(1.0),
                )
            ),
            enabledOnStart = true, keepDetecting = true, priority = 0, cooldownMs = 0L,
        )
        val eventPos = ScreenEvent(
            id = evPos, scenarioId = scenarioId, name = "posEv",
            conditionOperator = AND, conditions = listOf(cPos),
            actions = listOf(
                ChangeCounter(
                    id = Identifier(databaseId = 20L), eventId = evPos, name = "p", priority = 0,
                    counterName = "posHits", operation = ChangeCounter.OperationType.ADD,
                    operationValue = CounterOperationValue.Number(1.0),
                )
            ),
            enabledOnStart = true, keepDetecting = true, priority = 1, cooldownMs = 0L,
        )
        val processor = ScenarioProcessor(
            processingTag = "neg", imageDetector = detector, scalingManager = scaling,
            randomize = false, screenEvents = listOf(eventNeg, eventPos),
            triggerEvents = emptyList(),
            counters = listOf(
                Counter(counterName = "posHits", defaultValue = 0.0, scenarioId = scenarioId),
                Counter(counterName = "negHits", defaultValue = 0.0, scenarioId = scenarioId),
            ),
            bitmapSupplier = { _, _, _ -> condBmp },
            androidExecutor = mockk<AndroidActionExecutor>(relaxed = true),
            onStopRequested = {}, progressListener = null,
        )
        processor.onScenarioStart(context)
        processor.process(screenBmp, frameGeneration = 1L)
        processor.onScenarioEnd()

        assertEquals(1, textCalls.get())
        assertEquals(1.0, processor.processingState.getCounterValue("posHits") ?: 0.0, 0.001)
        assertEquals(0.0, processor.processingState.getCounterValue("negHits") ?: 0.0, 0.001)
    }
}
